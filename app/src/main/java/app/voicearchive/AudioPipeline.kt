package app.voicearchive

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

const val ASR_RATE = 16_000

data class PcmWindow(val startMs: Long, val endMs: Long, val audio: ShortArray)

class WavWriter(file: File, private val sampleRate: Int = ASR_RATE) : Closeable {
    private val out = RandomAccessFile(file, "rw")
    private var closed = false

    init {
        out.setLength(0)
        writeHeader(out, sampleRate, 0)
    }

    @Synchronized fun append(samples: ShortArray, count: Int) {
        check(!closed)
        check(out.length() + count * 2L <= 0xFFFFFFFFL) { "녹음 파일 용량 한도에 도달했습니다." }
        val bytes = ByteArray(count * 2)
        for (index in 0 until count) {
            val sample = samples[index].toInt()
            bytes[index * 2] = sample.toByte()
            bytes[index * 2 + 1] = (sample shr 8).toByte()
        }
        out.write(bytes)
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        try {
            writeHeader(out, sampleRate, out.length() - 44)
            out.fd.sync()
        } finally {
            out.close()
        }
    }

    companion object {
        fun repair(file: File): Long {
            require(file.isFile && file.length() >= 44)
            return RandomAccessFile(file, "rw").use { output ->
                val bytes = ((output.length() - 44) / 2) * 2
                output.setLength(44 + bytes)
                writeHeader(output, ASR_RATE, bytes)
                bytes * 1_000 / (2 * ASR_RATE)
            }
        }

        private fun writeHeader(file: RandomAccessFile, rate: Int, size: Long) {
            file.seek(0)
            file.writeBytes("RIFF")
            file.writeInt(Integer.reverseBytes((size + 36).toInt()))
            file.writeBytes("WAVEfmt ")
            file.writeInt(Integer.reverseBytes(16))
            file.write(byteArrayOf(1, 0, 1, 0))
            file.writeInt(Integer.reverseBytes(rate))
            file.writeInt(Integer.reverseBytes(rate * 2))
            file.write(byteArrayOf(2, 0, 16, 0))
            file.writeBytes("data")
            file.writeInt(Integer.reverseBytes(size.toInt()))
        }
    }
}

class PcmNormalizer(private val sourceRate: Int, private val channels: Int) {
    private var samplesRead = 0L
    private var nextOutput = 0L
    private var previous = 0

    fun convert(input: ShortArray): ShortArray {
        require(channels > 0 && sourceRate > 0 && input.size % channels == 0)
        val frames = input.size / channels
        val output = ShortArray(((frames.toLong() * ASR_RATE + sourceRate - 1) / sourceRate + 2).toInt())
        var written = 0
        for (frame in 0 until frames) {
            var sum = 0
            for (channel in 0 until channels) sum += input[frame * channels + channel].toInt()
            val current = sum / channels
            val position = samplesRead * ASR_RATE
            while (nextOutput <= position) {
                val fraction = 1.0 - (position - nextOutput).toDouble() / ASR_RATE
                output[written++] = if (samplesRead == 0L) current.toShort()
                else (previous + (current - previous) * fraction).roundToInt().toShort()
                nextOutput += sourceRate
            }
            previous = current
            samplesRead++
        }
        return output.copyOf(written)
    }
}

class MediaDecoder(private val context: Context) {
    suspend fun decode(
        uri: Uri,
        afterMs: Long,
        windowMs: Int = 16_000,
        onDuration: (Long) -> Unit,
        onWindow: suspend (PcmWindow) -> Unit,
    ): Long {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            val asset = context.contentResolver.openAssetFileDescriptor(uri, "r")
                ?: throw IllegalArgumentException("원본 파일을 열 수 없습니다. 원본을 다시 선택하세요.")
            asset.use {
                if (it.declaredLength < 0) extractor.setDataSource(it.fileDescriptor)
                else extractor.setDataSource(it.fileDescriptor, it.startOffset, it.declaredLength)
            }
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IllegalArgumentException("파일에 읽을 수 있는 음성 트랙이 없습니다.")
            extractor.selectTrack(track)
            val inputFormat = extractor.getTrackFormat(track)
            val mime = requireNotNull(inputFormat.getString(MediaFormat.KEY_MIME))
            val declaredMs = if (inputFormat.containsKey(MediaFormat.KEY_DURATION)) {
                inputFormat.getLong(MediaFormat.KEY_DURATION) / 1_000
            } else 0L
            onDuration(declaredMs)
            val originUs = extractor.sampleTime.coerceAtLeast(0)
            if (afterMs > 0) extractor.seekTo(originUs + afterMs * 1_000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val duration = if (mime == MediaFormat.MIMETYPE_AUDIO_RAW) {
                consumeRaw(extractor, inputFormat, originUs, afterMs, windowMs, onWindow)
            } else {
                val decoder = MediaCodec.createDecoderByType(mime)
                codec = decoder
                inputFormat.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                decoder.configure(inputFormat, null, null, 0)
                decoder.start()
                consumeCodec(extractor, decoder, originUs, afterMs, windowMs, onWindow)
            }
            return maxOf(duration, declaredMs)
        } finally {
            codec?.let { runCatching { it.release() } }
            extractor.release()
        }
    }

    private suspend fun consumeRaw(
        extractor: MediaExtractor,
        format: MediaFormat,
        originUs: Long,
        afterMs: Long,
        windowMs: Int,
        onWindow: suspend (PcmWindow) -> Unit,
    ): Long {
        val feeder = DecoderWindows(originUs, afterMs, windowMs, onWindow)
        val buffer = java.nio.ByteBuffer.allocate(512 * 1024).order(ByteOrder.LITTLE_ENDIAN)
        while (true) {
            currentCoroutineContext().ensureActive()
            if (extractor.sampleTime >= 0 && extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED != 0) {
                throw IllegalArgumentException("보호된 음성 트랙은 변환할 수 없습니다.")
            }
            if (extractor.sampleSize > buffer.capacity()) error("PCM 프레임 크기가 지원 한도를 넘었습니다.")
            buffer.clear()
            val count = extractor.readSampleData(buffer, 0)
            if (count < 0) break
            buffer.position(0)
            buffer.limit(count)
            feeder.consume(buffer, format, extractor.sampleTime)
            extractor.advance()
        }
        return feeder.finish()
    }

    private suspend fun consumeCodec(
        extractor: MediaExtractor,
        codec: MediaCodec,
        originUs: Long,
        afterMs: Long,
        windowMs: Int,
        onWindow: suspend (PcmWindow) -> Unit,
    ): Long {
        val output = DecoderWindows(originUs, afterMs, windowMs, onWindow)
        val info = MediaCodec.BufferInfo()
        var inputEnded = false
        var awaiting = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            if (!inputEnded) {
                val index = codec.dequeueInputBuffer(5_000)
                if (index >= 0) {
                    val buffer = requireNotNull(codec.getInputBuffer(index))
                    buffer.clear()
                    if (extractor.sampleTime >= 0 && extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED != 0) {
                        throw IllegalArgumentException("보호된 음성 트랙은 변환할 수 없습니다.")
                    }
                    val size = extractor.readSampleData(buffer, 0)
                    if (size < 0) {
                        codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputEnded = true
                    } else {
                        codec.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            val index = codec.dequeueOutputBuffer(info, 10_000)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) awaiting = 0
            if (index < 0) {
                if (++awaiting > 1_100) error("음성 디코더 응답 시간이 초과되었습니다.")
                continue
            }
            awaiting = 0
            try {
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    val buffer = requireNotNull(codec.getOutputBuffer(index)).duplicate().order(ByteOrder.LITTLE_ENDIAN)
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    output.consume(buffer, codec.getOutputFormat(index), info.presentationTimeUs)
                }
            } finally {
                codec.releaseOutputBuffer(index, false)
            }
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return output.finish()
        }
    }
}

internal class DecoderWindows(
    private val originUs: Long,
    private val afterMs: Long,
    windowMs: Int,
    private val onWindow: suspend (PcmWindow) -> Unit,
) {
    private val window = ShortArray(windowMs * ASR_RATE / 1_000)
    private var count = 0
    private var cursor = afterMs * (ASR_RATE / 1_000)
    private var normalizer: PcmNormalizer? = null
    private var rate = 0
    private var channels = 0

    suspend fun consume(buffer: java.nio.ByteBuffer, format: MediaFormat, ptsUs: Long) {
        val newRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val newChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        require(newRate in 8_000..384_000 && newChannels in 1..32) { "지원하지 않는 PCM 형식입니다." }
        val encoding = format.getInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
        val samples = when (encoding) {
            AudioFormat.ENCODING_PCM_16BIT -> ShortArray(buffer.remaining() / 2).also { buffer.asShortBuffer().get(it) }
            AudioFormat.ENCODING_PCM_FLOAT -> ShortArray(buffer.remaining() / 4) {
                (buffer.float.coerceIn(-1f, 1f) * Short.MAX_VALUE).roundToInt().toShort()
            }
            AudioFormat.ENCODING_PCM_8BIT -> ShortArray(buffer.remaining()) {
                (((buffer.get().toInt() and 255) - 128) shl 8).toShort()
            }
            else -> error("지원하지 않는 PCM 인코딩입니다.")
        }
        if (newRate != rate || newChannels != channels) {
            normalizer = PcmNormalizer(newRate, newChannels)
            rate = newRate
            channels = newChannels
        }
        val converted = requireNotNull(normalizer).convert(samples)
        val relativeUs = if (ptsUs < originUs) 0 else ptsUs - originUs
        require(relativeUs <= 28L * 24 * 60 * 60 * 1_000_000) { "음성 트랙의 시간 정보가 지원 한도를 넘었습니다." }
        val absolute = relativeUs * ASR_RATE / 1_000_000
        consumePcm(converted, absolute)
    }

    suspend fun consumePcm(converted: ShortArray, absolute: Long) {
        // Decoders can round PTS. Keep a continuous clock inside a small tolerance.
        if (absolute - cursor > ASR_RATE / 10) {
            flush()
            cursor = absolute
        }
        var offset = if (cursor - absolute > ASR_RATE / 10 || absolute < afterMs * (ASR_RATE / 1_000)) {
            (cursor - absolute).coerceIn(0, converted.size.toLong()).toInt()
        } else 0
        while (offset < converted.size) {
            val copied = minOf(converted.size - offset, window.size - count)
            converted.copyInto(window, count, offset, offset + copied)
            count += copied
            offset += copied
            cursor += copied
            if (count == window.size) flush(window.quietBoundary())
        }
    }

    private suspend fun flush(length: Int = count) {
        if (length == 0) return
        val start = cursor - count
        onWindow(PcmWindow(start * 1_000 / ASR_RATE, (start + length) * 1_000 / ASR_RATE, window.copyOf(length)))
        window.copyInto(window, endIndex = count, startIndex = length)
        count -= length
    }

    suspend fun finish(): Long {
        flush()
        return cursor * 1_000 / ASR_RATE
    }
}

internal fun ShortArray.quietBoundary(): Int {
    val step = ASR_RATE / 25
    val searchStart = size * 3 / 4
    if (size - searchStart < step) return size
    var boundary = size
    var lowestEnergy = Long.MAX_VALUE
    for (end in size downTo searchStart + step step step) {
        var energy = 0L
        for (index in end - step until end) {
            val sample = this[index].toInt()
            energy += sample.toLong() * sample
        }
        if (energy < lowestEnergy) {
            lowestEnergy = energy
            boundary = end - step / 2
        }
    }
    return boundary
}

internal fun PcmWindow.withFileSpeechGain(): PcmWindow {
    var peak = 0
    var energy = 0L
    var activeSamples = 0
    for (sample in audio) {
        val level = abs(sample.toInt())
        peak = maxOf(peak, level)
        if (level < 120) continue
        energy += level.toLong() * level
        activeSamples++
    }
    if (activeSamples == 0 || peak >= 28_000) return this
    val gain = minOf(3.0, 28_000.0 / peak, 2_400.0 / sqrt(energy.toDouble() / activeSamples))
    if (gain <= 1.05) return this
    return copy(audio = ShortArray(audio.size) { (audio[it] * gain).roundToInt().toShort() })
}

fun PcmWindow.hasSignal(): Boolean = audio.any { abs(it.toInt()) >= 120 }

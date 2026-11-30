package app.voicearchive

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

data class CaptureState(
    val id: String? = null,
    val source: Source = Source.MIC,
    val elapsedMs: Long = 0,
    val levels: List<Float> = emptyList(),
    val partial: String = "",
    val latest: String = "",
    val route: String = "",
    val paused: Boolean = false,
    val stopping: Boolean = false,
    val problem: String = "",
)

class CaptureService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val app get() = application as ArchiveApplication
    private var active: Job? = null
    @Volatile private var stopRequested = false
    @Volatile private var elapsed = 0L
    @Volatile private var pauseRequested = false
    @Volatile private var projectionEnded = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            STOP -> stopRequested = true
            PAUSE -> {
                pauseRequested = !pauseRequested
                app.capture.update { it.copy(paused = pauseRequested) }
            }
            MARK -> app.capture.value.id?.let { id ->
                scope.launch { runCatching { app.store.mark(id, elapsed) } }
            }
            MIC, PLAYBACK -> if (active == null) start(requireNotNull(intent))
            else -> if (active == null) stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun start(intent: Intent) {
        val source = if (intent.action == PLAYBACK) Source.PLAYBACK else Source.MIC
        val language = intent.getStringExtra(LANGUAGE) ?: "ko-KR"
        val keepAudio = intent.getBooleanExtra(KEEP_AUDIO, false)
        val useAsr = intent.getBooleanExtra(ASR, false)
        stopRequested = false
        pauseRequested = false
        projectionEnded = false
        elapsed = 0L
        val id = ArchiveStore.id()
        try {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "음성 수집", NotificationManager.IMPORTANCE_LOW))
            val type = when {
                source == Source.PLAYBACK -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                Build.VERSION.SDK_INT >= 30 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                else -> 0
            }
            startForeground(NOTIFICATION, notification(source), type)
        } catch (_: Exception) {
            app.capture.value = CaptureState(problem = "녹음 알림 서비스를 시작할 수 없습니다.")
            stopSelf()
            return
        }
        app.capture.value = CaptureState(id = id, source = source)
        active = scope.launch {
            try {
                app.ready.await()
                record(id, source, language, keepAudio, useAsr, intent)
            } finally {
                withContext(NonCancellable + Dispatchers.Main) {
                    app.capture.update { it.copy(id = null, stopping = false, paused = false, partial = "") }
                    app.jobs.kick()
                    active = null
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun record(id: String, source: Source, language: String, keep: Boolean, asr: Boolean, intent: Intent) {
        var projection: MediaProjection? = null
        var recorder: AudioRecord? = null
        var wav: WavWriter? = null
        var persisted = false
        var error = ""
        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                projectionEnded = true
                stopRequested = true
            }
        }
        val captureCallback = object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: List<android.media.AudioRecordingConfiguration>) {
                if (configs.any { it.isClientSilenced }) app.capture.update {
                    it.copy(problem = "Android에서 이 입력을 음소거했습니다. 다른 녹음이나 통화 상태를 확인하세요.")
                }
            }
        }
        try {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                throw SecurityException("마이크 권한이 필요합니다.")
            }
            if (source == Source.PLAYBACK) {
                val consent = projectionConsent(intent) ?: error("시스템 재생 캡처 승인이 필요합니다.")
                projection = getSystemService(MediaProjectionManager::class.java)
                    .getMediaProjection(intent.getIntExtra(RESULT, 0), consent)
                    ?: error("재생 캡처 승인이 만료되었습니다.")
                projection.registerCallback(callback, Handler(Looper.getMainLooper()))
            }
            val input = createRecorder(projection)
            recorder = input
            input.registerAudioRecordingCallback(mainExecutor, captureCallback)
            val media = if (keep) "internal:$id.wav" else null
            app.store.create(Entry(id = id, title = if (source == Source.PLAYBACK) "재생 음성" else "마이크 녹음",
                source = source, language = language, media = media, status = Status.CAPTURING,
                engine = if (asr) app.speech.name else "원음 녹음"))
            persisted = true
            if (media != null) {
                app.store.originalDirectory.mkdirs()
                wav = WavWriter(File(app.store.originalDirectory, "$id.wav"))
            }
            input.startRecording()
            if (input.recordingState != AudioRecord.RECORDSTATE_RECORDING) error("Android에서 음성 입력을 시작하지 못했습니다.")
            capture(id, input, wav, language, asr)
            if (projectionEnded) error = "Android가 재생 캡처를 종료했습니다."
            val issue = app.capture.value.problem
            if (error.isEmpty() && issue.isNotBlank()) error = issue
        } catch (cancelled: CancellationException) {
            error = "녹음이 중단되었습니다."
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message?.takeIf { failure is IllegalStateException || failure is SecurityException }
                ?: "음성 입력을 이어갈 수 없습니다."
        } finally {
            recorder?.let {
                runCatching { it.unregisterAudioRecordingCallback(captureCallback) }
                runCatching { it.stop() }
                it.release()
            }
            projection?.let {
                it.unregisterCallback(callback)
                it.stop()
            }
            if (runCatching { wav?.close() }.isFailure) error = "저장 공간에 녹음 파일을 마무리하지 못했습니다."
            if (persisted) {
                app.store.state(id, if (error.isBlank()) Status.DONE else Status.PARTIAL, error, elapsed)
            }
            if (error.isNotBlank()) app.capture.update { it.copy(problem = error) }
        }
    }

    @SuppressLint("MissingPermission")
    private fun createRecorder(projection: MediaProjection?): AudioRecord {
        for (rate in listOf(ASR_RATE, 48_000, 44_100)) {
            val stereo = projection != null
            val mask = if (stereo) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
            val bytes = AudioRecord.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
            if (bytes <= 0) continue
            val format = AudioFormat.Builder().setSampleRate(rate).setChannelMask(mask)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()
            val builder = AudioRecord.Builder().setAudioFormat(format).setBufferSizeInBytes(maxOf(bytes * 2, 8192))
            if (projection == null) builder.setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            else builder.setAudioPlaybackCaptureConfig(AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .build())
            val audio = try { builder.build() } catch (_: UnsupportedOperationException) { continue }
            if (audio.state == AudioRecord.STATE_INITIALIZED) return audio
            audio.release()
        }
        error("지원하는 음성 캡처 형식을 열 수 없습니다.")
    }

    private suspend fun capture(id: String, audio: AudioRecord, wav: WavWriter?, language: String, useAsr: Boolean) =
        coroutineScope {
            val windows = Channel<PcmWindow>(4)
            val transcriber = if (useAsr) launch {
                var failed = false
                for (block in windows) {
                    if (failed) continue
                    try {
                        val text = app.speech.transcribe(block, language) { partial ->
                            app.capture.update { it.copy(partial = partial) }
                        }
                        app.store.checkpoint(id, block.endMs, text?.let { Cue(startMs = block.startMs, endMs = block.endMs, text = it) })
                        app.capture.update { it.copy(partial = "", latest = text ?: it.latest) }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        failed = true
                        app.capture.update {
                            it.copy(partial = "", problem = error.message ?: "녹음 중 전사를 중단했습니다.")
                        }
                        if (wav == null) stopRequested = true
                    }
                }
            } else null
            val normalizer = PcmNormalizer(audio.sampleRate, audio.channelCount)
            val input = ShortArray(audio.sampleRate * audio.channelCount / 25)
            val buffer = ShortArray(4 * ASR_RATE)
            var filled = 0
            var samples = 0L
            var silent = 0
            var sounded = false
            var lastUi = 0L
            var lastCheckpoint = 0L
            var lastRoute: String? = null
            var routeChanged = false

            fun flush() {
                if (useAsr && sounded && filled >= ASR_RATE / 5) {
                    val block = PcmWindow((samples - filled) * 1_000 / ASR_RATE, elapsed, buffer.copyOf(filled))
                    if (windows.trySend(block).isFailure) {
                        app.capture.update { it.copy(problem = "인식 처리 지연으로 일부 자막이 빠졌습니다.") }
                        app.store.markGap(id, block.startMs, block.endMs)
                    }
                }
                filled = 0
                sounded = false
                silent = 0
            }

            try {
                while (!stopRequested) {
                    if (pauseRequested) {
                        flush()
                        audio.stop()
                        while (pauseRequested && !stopRequested) delay(80)
                        if (stopRequested) break
                        audio.startRecording()
                        if (audio.recordingState != AudioRecord.RECORDSTATE_RECORDING) error("음성 입력을 재개할 수 없습니다.")
                    }
                    val count = audio.read(input, 0, input.size, AudioRecord.READ_BLOCKING)
                    if (count < 0) error("음성 입력 장치가 중지되었습니다.")
                    if (count == 0) continue
                    if (pauseRequested || stopRequested) continue
                    val mono = normalizer.convert(input.copyOf(count - count % audio.channelCount))
                    if (mono.isEmpty()) continue
                    wav?.append(mono, mono.size)
                    val level = sqrt(mono.sumOf { it.toDouble() * it } / mono.size) / 32768.0
                    val isVoice = level >= 0.008 || mono.any { abs(it.toInt()) > 700 }
                    var offset = 0
                    while (offset < mono.size) {
                        val span = minOf(mono.size - offset, buffer.size - filled)
                        mono.copyInto(buffer, filled, offset, offset + span)
                        filled += span
                        samples += span
                        elapsed = samples * 1_000 / ASR_RATE
                        if (isVoice) {
                            sounded = true
                            silent = 0
                        } else silent += span
                        offset += span
                        if (filled == buffer.size || (sounded && silent >= ASR_RATE * 6 / 10)) flush()
                    }
                    if (elapsed - lastUi >= 80) {
                        lastUi = elapsed
                        val route = audio.routedDevice?.productName?.toString().orEmpty()
                        if (lastRoute != null && lastRoute != route) routeChanged = true
                        lastRoute = route
                        app.capture.update {
                            val noSignal = sourceIsPlayback(it.source) && elapsed > 6_000 && !sounded &&
                                it.latest.isBlank() && it.levels.none { v -> v > 0.025f }
                            it.copy(elapsedMs = elapsed, levels = (it.levels + (level * 4).toFloat().coerceIn(0f, 1f)).takeLast(36),
                                route = route, problem = when {
                                    routeChanged -> "입력 장치가 변경되었습니다."
                                    noSignal -> "재생 음성을 받지 못하고 있습니다. 상대 앱의 캡처 설정을 확인하세요."
                                    it.problem.startsWith("재생 음성을") && isVoice -> ""
                                    else -> it.problem
                                })
                        }
                        routeChanged = false
                    }
                    if (elapsed - lastCheckpoint >= 5_000) {
                        lastCheckpoint = elapsed
                        app.store.checkpoint(id, elapsed, null)
                    }
                }
                flush()
                app.capture.update { it.copy(stopping = true) }
            } finally {
                windows.close()
            }
            if (transcriber != null && withTimeoutOrNull(30_000) { transcriber.join(); true } != true) {
                transcriber.cancel()
                app.capture.update { it.copy(problem = "종료 시간 안에 일부 자막을 확정하지 못했습니다.") }
            }
        }

    private fun sourceIsPlayback(source: Source) = source == Source.PLAYBACK

    private fun projectionConsent(intent: Intent): Intent? =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(CONSENT, Intent::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra(CONSENT)

    private fun notification(source: Source): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 1, Intent(this, CaptureService::class.java).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.archive_icon)
            .setContentTitle(if (source == Source.PLAYBACK) "재생 음성을 수집 중" else "마이크 녹음 중")
            .setContentText("소리책 · 기기에서 처리합니다")
            .setVisibility(Notification.VISIBILITY_PRIVATE).setContentIntent(open).setOngoing(true)
            .addAction(Notification.Action.Builder(null, "종료", stop).build()).build()
    }

    override fun onDestroy() {
        stopRequested = true
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val MIC = "app.voicearchive.MIC"
        const val PLAYBACK = "app.voicearchive.PLAYBACK"
        const val STOP = "app.voicearchive.STOP"
        const val PAUSE = "app.voicearchive.PAUSE"
        const val MARK = "app.voicearchive.MARK"
        const val LANGUAGE = "language"
        const val KEEP_AUDIO = "keep_audio"
        const val ASR = "asr"
        const val RESULT = "projection_result"
        const val CONSENT = "projection_consent"
        private const val CHANNEL = "voice-capture"
        private const val NOTIFICATION = 40
    }
}

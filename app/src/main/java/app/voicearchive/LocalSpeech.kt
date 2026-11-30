package app.voicearchive

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.ModelDownloadListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.annotation.RequiresApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

interface LocalSpeech {
    val name: String
    suspend fun check(language: String): ModelState
    suspend fun install(language: String)
    suspend fun transcribe(window: PcmWindow, language: String, partial: (String) -> Unit = {}): String?
}

enum class ModelState { READY, DOWNLOAD, PENDING, UNAVAILABLE, UNVERIFIED }

class AndroidLocalSpeech(private val context: Context) : LocalSpeech {
    override val name = "Android 온디바이스"
    private val recognizerLock = Mutex()

    override suspend fun check(language: String): ModelState {
        if (!available()) return ModelState.UNAVAILABLE
        return recognizerLock.withLock {
            withTimeoutOrNull(5_000) {
                if (Build.VERSION.SDK_INT >= 33) checkPlatform(language) else ModelState.UNAVAILABLE
            } ?: ModelState.UNVERIFIED
        }
    }

    private fun available() = Build.VERSION.SDK_INT >= 33 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

    @RequiresApi(33)
    private suspend fun checkPlatform(language: String): ModelState = withContext(Dispatchers.Main.immediate) {
        val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        try {
            suspendCancellableCoroutine { continuation ->
                recognizer.checkRecognitionSupport(intent(language), context.mainExecutor, object : RecognitionSupportCallback {
                    override fun onSupportResult(support: RecognitionSupport) {
                        val result = when {
                            support.installedOnDeviceLanguages.any { matchesLanguage(it, language) } -> ModelState.READY
                            support.pendingOnDeviceLanguages.any { matchesLanguage(it, language) } -> ModelState.PENDING
                            support.supportedOnDeviceLanguages.any { matchesLanguage(it, language) } -> ModelState.DOWNLOAD
                            else -> ModelState.UNAVAILABLE
                        }
                        if (continuation.isActive) continuation.resume(result)
                    }

                    override fun onError(error: Int) {
                        if (continuation.isActive) continuation.resume(ModelState.UNVERIFIED)
                    }
                })
            }
        } finally {
            recognizer.destroy()
        }
    }

    override suspend fun install(language: String) {
        check(available()) { "이 기기에서 Android 음성 모델을 설치할 수 없습니다." }
        if (Build.VERSION.SDK_INT < 33) return
        recognizerLock.withLock {
            withContext(Dispatchers.Main.immediate) {
                val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                try {
                    if (Build.VERSION.SDK_INT >= 34) {
                        withTimeoutOrNull(30_000) {
                            suspendCancellableCoroutine<Unit> { continuation ->
                                recognizer.triggerModelDownload(intent(language), context.mainExecutor,
                                    object : ModelDownloadListener {
                                        override fun onProgress(completedPercent: Int) = Unit
                                        override fun onSuccess() { if (continuation.isActive) continuation.resume(Unit) }
                                        override fun onScheduled() { if (continuation.isActive) continuation.resume(Unit) }
                                        override fun onError(error: Int) {
                                            if (continuation.isActive) continuation.resumeWithException(SpeechFailure(message(error)))
                                        }
                                    })
                            }
                        }
                    } else {
                        recognizer.triggerModelDownload(intent(language))
                        delay(1_500)
                    }
                } finally {
                    recognizer.destroy()
                }
            }
        }
    }

    override suspend fun transcribe(window: PcmWindow, language: String, partial: (String) -> Unit): String? =
        transcribePcm(window, language, formatForReading = false, partial)

    suspend fun transcribeFile(window: PcmWindow, language: String): String? =
        transcribePcm(window.withFileSpeechGain(), language, formatForReading = true) {}

    private suspend fun transcribePcm(
        window: PcmWindow,
        language: String,
        formatForReading: Boolean,
        partial: (String) -> Unit,
    ): String? {
        check(Build.VERSION.SDK_INT >= 33 && available()) { "Android 13 이상의 온디바이스 음성 서비스가 필요합니다." }
        if (!window.hasSignal()) return null
        return recognizerLock.withLock {
            withContext(Dispatchers.IO) {
                val source = File.createTempFile("speech-", ".pcm", context.cacheDir)
                try {
                    val pcm = ByteBuffer.allocate(window.audio.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                    pcm.asShortBuffer().put(window.audio)
                    source.writeBytes(pcm.array())
                    ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY).use { input ->
                        withTimeoutOrNull(maxOf(24_000, window.endMs - window.startMs + 14_000)) {
                            if (Build.VERSION.SDK_INT < 33) throw SpeechFailure("이 입력에는 Android 13 이상이 필요합니다.")
                            recognize(input, language, formatForReading, partial)
                        }
                            ?: throw SpeechFailure("온디바이스 엔진의 응답 시간이 초과되었습니다.")
                    }.text
                } finally {
                    source.delete()
                }
            }
        }
    }

    private data class Answer(val text: String?)

    @RequiresApi(33)
    private suspend fun recognize(
        input: ParcelFileDescriptor,
        language: String,
        formatForReading: Boolean,
        partial: (String) -> Unit
    ): Answer = withContext(Dispatchers.Main.immediate) {
        val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        try {
            suspendCancellableCoroutine { continuation ->
                val results = mutableListOf<String>()
                fun finish() = continuation.resume(Answer(results.joinToString(" ").ifBlank { null }))
                recognizer.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) = Unit
                    override fun onBeginningOfSpeech() = Unit
                    override fun onRmsChanged(rmsdB: Float) = Unit
                    override fun onBufferReceived(buffer: ByteArray?) = Unit
                    override fun onEndOfSpeech() = Unit
                    override fun onEvent(eventType: Int, params: Bundle?) = Unit
                    override fun onPartialResults(bundle: Bundle?) {
                        if (continuation.isActive) best(bundle)?.let(partial)
                    }

                    override fun onSegmentResults(bundle: Bundle) {
                        if (continuation.isActive) best(bundle)?.let { results += it }
                    }

                    override fun onEndOfSegmentedSession() {
                        if (continuation.isActive) finish()
                    }

                    override fun onResults(bundle: Bundle?) {
                        if (!continuation.isActive) return
                        if (results.isNotEmpty()) finish()
                        else continuation.resumeWithException(
                            SpeechFailure("이 기기의 음성 엔진이 파일 입력 전사를 지원하지 않습니다.")
                        )
                    }

                    override fun onError(error: Int) {
                        if (!continuation.isActive) return
                        if (error == SpeechRecognizer.ERROR_NO_MATCH ||
                            (error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT && results.isNotEmpty())
                        ) finish()
                        else continuation.resumeWithException(SpeechFailure(message(error)))
                    }
                })
                recognizer.startListening(intent(language).apply {
                    if (formatForReading) {
                        putExtra(RecognizerIntent.EXTRA_ENABLE_FORMATTING, RecognizerIntent.FORMATTING_OPTIMIZE_QUALITY)
                        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                    }
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, input)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, ASR_RATE)
                    putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
                })
            }
        } finally {
            recognizer.cancel()
            recognizer.destroy()
        }
    }

    private fun intent(language: String) = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
    }

    private fun best(bundle: Bundle?): String? =
        bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()?.takeIf(String::isNotBlank)

    private fun message(code: Int) = when (code) {
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "기기의 음성 엔진에서 이 언어를 지원하지 않습니다."
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "음성 모델이 설치되지 않았습니다. 설정에서 언어팩을 확인하세요."
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Android 음성 엔진에 필요한 마이크 권한이 없습니다."
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "기기 음성 엔진이 사용 중입니다."
        SpeechRecognizer.ERROR_AUDIO -> "기기 음성 엔진이 PCM 입력을 읽지 못했습니다."
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "기기 음성 엔진이 음성 입력을 받지 못했습니다."
        else -> "온디바이스 전사가 중단되었습니다. 오류 $code"
    }
}

class SpeechFailure(message: String) : IllegalStateException(message)

private fun matchesLanguage(installed: String, requested: String): Boolean {
    val found = Locale.forLanguageTag(installed.replace('_', '-'))
    val target = Locale.forLanguageTag(requested)
    return found.language == target.language && (found.country.isEmpty() || target.country.isEmpty() || found.country == target.country)
}

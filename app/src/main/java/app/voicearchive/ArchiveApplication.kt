package app.voicearchive

import android.app.Application
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.Locale

class ArchiveApplication : Application() {
    val githubUpdatesEnabled: Boolean get() = resources.getBoolean(R.bool.github_updates)
    val githubUpdates by lazy { GitHubUpdates(this) }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val store by lazy { ArchiveStore(this) }
    val speech by lazy { AndroidLocalSpeech(this) }
    val capture = MutableStateFlow(CaptureState())
    val jobs by lazy { TranscriptionQueue(this) }
    val preferences by lazy { getSharedPreferences("settings", Context.MODE_PRIVATE) }
    fun hasSpeechPermission() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    val ready by lazy {
        scope.async {
            store.recoverAfterExit()
            store.removeOrphanedOriginals()
            cacheDir.listFiles()?.filter { it.name.startsWith("speech-") && it.extension == "pcm" }?.forEach(File::delete)
        }
    }
}

class TranscriptionQueue(private val app: ArchiveApplication) {
    private val coordinator = Mutex()
    private val decoder = MediaDecoder(app)
    private var worker: Job? = null
    private var activeId: String? = null
    private var activeWork: Job? = null
    val visible = MutableStateFlow(false)
    val evaluating = MutableStateFlow<String?>(null)

    fun kick() {
        app.scope.launch {
            app.ready.await()
            coordinator.withLock {
                if (worker?.isActive == true) return@withLock
                worker = app.scope.launch {
                    try {
                        while (canProcess()) {
                            val entry = app.store.queued() ?: break
                            val work = app.scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) { transcribe(entry) }
                            coordinator.withLock {
                                activeId = entry.id
                                activeWork = work
                            }
                            work.start()
                            work.join()
                        }
                    } finally {
                        coordinator.withLock {
                            activeId = null
                            activeWork = null
                            worker = null
                        }
                        if (canProcess() && app.store.queued() != null) kick()
                    }
                }
            }
        }
    }

    private fun canProcess() = visible.value && app.capture.value.id == null && app.hasSpeechPermission()

    suspend fun pause(id: String) {
        withContext(Dispatchers.IO) { app.store.pause(id) }
        coordinator.withLock { if (activeId == id) activeWork?.cancel() }
    }

    fun yieldForCapture() {
        app.scope.launch {
            coordinator.withLock {
                val id = activeId
                if (id != null) {
                    app.store.pause(id)
                    activeWork?.cancel()
                }
            }
        }
    }

    fun onActivityHidden() {
        visible.value = false
        app.scope.launch {
            coordinator.withLock {
                val id = activeId
                if (id != null && !visible.value) {
                    app.store.pause(id)
                    activeWork?.cancel()
                }
            }
        }
    }

    private suspend fun transcribe(entry: Entry) {
        if (!app.store.begin(entry.id, app.speech.name)) return
        var duration: Long? = null
        try {
            requireFileSpeech(entry.language)
            val uri = app.store.mediaUri(entry) ?: throw SpeechFailure("연결된 원본 파일이 없습니다.")
            val fingerprint = sourceFingerprint(uri)
            if (!app.store.confirmFingerprint(entry.id, fingerprint)) {
                if (app.store.load(entry.id)?.status != Status.RUNNING) throw CancellationException()
                throw SpeechFailure("원본 파일이 변경되었습니다. 일치하는 원본 파일을 다시 연결하세요.")
            }
            duration = decoder.decode(uri, entry.processedMs, onDuration = { declared ->
                duration = declared
                app.store.updateDeclaredDuration(entry.id, declared)
            }) { window ->
                ensureActiveJob()
                val result = app.speech.transcribeFile(window, entry.language)
                val cue = result?.let { Cue(startMs = window.startMs, endMs = window.endMs, text = it) }
                if (!app.store.checkpoint(entry.id, window.endMs, cue)) throw CancellationException()
            }
            val textFound = app.store.cues(entry.id).any { !it.bookmark }
            app.store.finishJob(entry.id, Status.DONE, if (textFound) "" else "텍스트로 확정된 발화가 없습니다.", duration)
        } catch (cancelled: CancellationException) {
            app.store.finishJob(entry.id, Status.PAUSED, "", duration)
            throw cancelled
        } catch (failure: Exception) {
            val message = when (failure) {
                is SpeechFailure, is IllegalArgumentException -> failure.message ?: "입력 파일을 확인하세요."
                is SecurityException -> "원본 읽기 권한이 만료되었습니다. 원본 다시 선택에서 같은 파일을 선택하세요."
                else -> "음성 트랙을 디코딩하지 못했습니다. 지원 포맷 또는 원본 접근 상태를 확인하세요."
            }
            app.store.finishJob(entry.id, Status.FAILED, message, duration)
        }
    }

    suspend fun propose(entry: Entry) = withContext(Dispatchers.IO) {
        if (!evaluating.compareAndSet(null, entry.id)) throw SpeechFailure("재인식이 이미 진행 중입니다.")
        try {
            if (app.capture.value.id != null) throw SpeechFailure("녹음을 마친 뒤 재인식하세요.")
            requireFileSpeech(entry.language)
            val uri = app.store.mediaUri(entry) ?: throw SpeechFailure("재인식할 원본 파일이 없습니다.")
            val proposal = mutableListOf<Cue>()
            decoder.decode(uri, 0, onDuration = {}) { window ->
                ensureActiveJob()
                app.speech.transcribeFile(window, entry.language)?.let {
                    proposal += Cue(startMs = window.startMs, endMs = window.endMs, text = it)
                }
            }
            app.store.publishProposal(entry.id, proposal)
        } finally {
            evaluating.value = null
        }
    }

    private suspend fun requireFileSpeech(language: String) {
        if (!app.hasSpeechPermission()) throw SpeechFailure("전사를 시작하려면 기기 음성 엔진 권한을 허용하세요.")
        when (app.speech.check(language)) {
            ModelState.READY, ModelState.UNVERIFIED -> Unit
            ModelState.DOWNLOAD, ModelState.PENDING ->
                throw SpeechFailure("설정에서 해당 언어팩 설치를 완료한 뒤 전사를 다시 시도하세요.")
            ModelState.UNAVAILABLE ->
                throw SpeechFailure("이 언어의 파일 전사를 지원하는 Android 13 이상의 온디바이스 음성 서비스가 필요합니다.")
        }
    }

    private suspend fun ensureActiveJob() = currentCoroutineContext().ensureActive()

    private fun sourceFingerprint(uri: Uri): String {
        val descriptor = app.contentResolver.openAssetFileDescriptor(uri, "r")
            ?: throw SpeechFailure("원본을 읽을 수 없습니다. 파일을 다시 연결하세요.")
        return descriptor.use { asset ->
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(asset.length.toString().toByteArray(Charsets.UTF_8))
            val overlap = 65_536
            asset.createInputStream().use { stream ->
                val sample = ByteArray(overlap)
                fun updateBytes() {
                    var position = 0
                    while (position < sample.size) {
                        val count = stream.read(sample, position, sample.size - position)
                        if (count <= 0) break
                        position += count
                    }
                    digest.update(sample, 0, position)
                }
                updateBytes()
                if (asset.length > 2 * overlap && asset.startOffset == 0L) {
                    val skipped = stream.channel.run { runCatching { position(asset.length - overlap) }.isSuccess }
                    if (skipped) updateBytes()
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}

data class ImportedFile(val id: String, val needsSpeech: Boolean)

class Inputs(private val app: ArchiveApplication) {
    suspend fun import(
        uri: Uri,
        language: String,
        kind: Source = Source.FILE,
        attachedTo: String? = null,
    ): ImportedFile = withContext(Dispatchers.IO) {
        app.ready.await()
        require(uri.scheme == "content") { "Android에서 제공한 파일을 선택하세요." }
        val title = displayName(uri)
        val mime = app.contentResolver.getType(uri).orEmpty()
        val subtitle = attachedTo != null || mime in setOf("text/plain", "text/vtt", "application/x-subrip") ||
            title.substringAfterLast('.', "").lowercase(Locale.ROOT) in setOf("txt", "srt", "vtt")
        val id = ArchiveStore.id()
        if (subtitle) {
            val text = open(uri).use { it.readBounded(5 * 1024 * 1024) }
            val parseName = if (mime == "text/plain" && !title.contains('.')) "$title.txt" else title
            val captions = Documents.parse(parseName, text)
            if (attachedTo == null) app.store.create(Entry(id, title, Source.CAPTION, language,
                durationMs = captions.maxOfOrNull { it.endMs ?: 0 } ?: 0), captions)
            else app.store.attachCaptions(attachedTo, captions)
            return@withContext ImportedFile(attachedTo ?: id, needsSpeech = false)
        }
        val ref = keepSource(uri, id)
        try {
            app.store.create(Entry(id, title, kind, language, media = ref, status = Status.QUEUED))
        } catch (failure: Exception) {
            if (ref.startsWith("internal:")) app.store.internalFile(ref)?.delete()
            throw failure
        }
        app.jobs.kick()
        ImportedFile(id, needsSpeech = true)
    }

    suspend fun reconnect(id: String, uri: Uri) = withContext(Dispatchers.IO) {
        require(uri.scheme == "content")
        val ref = keepSource(uri, ArchiveStore.id())
        try {
            require(app.store.replaceSource(id, ref)) { "이 작업에서는 원본을 바꿀 수 없습니다." }
        } catch (failure: Exception) {
            app.store.internalFile(ref)?.delete()
            throw failure
        }
        app.jobs.kick()
    }

    private suspend fun keepSource(uri: Uri, id: String): String {
        val seekable = app.contentResolver.openAssetFileDescriptor(uri, "r")?.use { asset ->
            try {
                Os.lseek(asset.fileDescriptor, 0, OsConstants.SEEK_CUR)
                true
            } catch (_: ErrnoException) {
                false
            }
        } ?: throw IllegalArgumentException("원본을 읽을 수 없습니다. 파일 앱에서 다시 선택하세요.")
        if (seekable) {
            runCatching {
                app.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (app.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }) return uri.toString()
        }
        app.store.originalDirectory.mkdirs()
        val file = File(app.store.originalDirectory, "$id.media")
        try {
            open(uri).use { source ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(128 * 1024)
                    var total = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = source.read(buffer)
                        if (count < 0) break
                        total += count
                        require(total <= 8L * 1024 * 1024 * 1024 && file.usableSpace > 32 * 1024 * 1024) {
                            "파일 크기 또는 남은 저장 공간을 확인하세요."
                        }
                        output.write(buffer, 0, count)
                    }
                }
            }
        } catch (error: Exception) {
            file.delete()
            throw error
        }
        return "internal:$id.media"
    }

    private fun open(uri: Uri): InputStream =
        app.contentResolver.openInputStream(uri) ?: throw IllegalArgumentException("파일을 읽을 수 없습니다.")

    private fun displayName(uri: Uri): String =
        app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0)?.trim()?.take(180) else null
        }?.takeIf(String::isNotBlank) ?: "가져온 파일"
}

private fun InputStream.readBounded(limit: Int): String {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        require(output.size() + count <= limit) { "스크립트 파일 크기가 지원 한도를 넘었습니다." }
        output.write(buffer, 0, count)
    }
    return Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(output.toByteArray())).toString()
}

data class SourceLink(val original: String, val saved: String, val platform: String)

fun parseLink(input: String): SourceLink {
    val uri = URI(input.trim())
    val origin = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: error("올바른 웹 주소를 입력하세요.")
    require(uri.scheme.equals("https", true) && uri.userInfo == null && (uri.port == -1 || uri.port == 443)) {
        "HTTPS 공개 링크를 입력하세요."
    }
    val platform = when {
        origin == "youtu.be" || origin == "youtube.com" || origin.endsWith(".youtube.com") -> "YouTube"
        origin == "instagram.com" || origin.endsWith(".instagram.com") -> "Instagram"
        else -> origin
    }
    val query = if (platform == "YouTube") uri.rawQuery?.split('&')?.firstOrNull {
        it.matches(Regex("v=[a-zA-Z0-9_-]{11}"))
    } else null
    val path = uri.rawPath.orEmpty()
    val saved = "https://$origin$path" + (query?.let { "?$it" } ?: "")
    return SourceLink(uri.toASCIIString(), saved, platform)
}

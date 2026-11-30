package app.voicearchive

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

private const val REPO = "LibraLightLuda/VoiceArchive"
private const val API = "https://api.github.com/repos/$REPO/releases/latest"
private const val ASSETS = "https://github.com/$REPO/releases/download"
private const val MAX_APK_BYTES = 256L * 1024 * 1024
private const val CHECK_INTERVAL = 6L * 60 * 60 * 1000
private const val APK_MIME_TYPE = "application/vnd.android.package-archive"

data class GitHubRelease(val version: String, val url: String, val size: Long, val sha256: String, val notes: String)

enum class UpdatePhase { IDLE, CHECKING, CURRENT, AVAILABLE, DOWNLOADING, READY }

data class UpdateState(
    val phase: UpdatePhase = UpdatePhase.IDLE,
    val release: GitHubRelease? = null,
    val downloaded: Long = 0,
    val error: String? = null,
)

class UpdateFileProvider : FileProvider(R.xml.github_update_paths)

internal fun readRelease(json: String, installed: String): GitHubRelease? {
    val release = JSONObject(json)
    if (release.optBoolean("draft") || release.optBoolean("prerelease")) return null
    val tag = release.optString("tag_name")
    val version = tag.removePrefix("v")
    val newest = if (tag.startsWith("v")) stableVersion(version) else null
    val local = stableVersion(installed) ?: throw UpdateFailure("설치된 앱 버전을 확인할 수 없습니다.")
    if (newest == null || newest <= local) return null

    val name = "VoiceArchive-$version.apk"
    val expectedUrl = "$ASSETS/$tag/$name"
    val assets = release.optJSONArray("assets")
    val asset = (0 until (assets?.length() ?: 0)).mapNotNull { assets?.optJSONObject(it) }.singleOrNull {
        it.optString("name") == name && it.optString("state") == "uploaded"
    } ?: throw UpdateFailure("새 릴리스의 APK가 아직 준비되지 않았습니다.")
    val digest = asset.optString("digest").lowercase(Locale.ROOT)
    val size = asset.optLong("size")
    if (asset.optString("browser_download_url") != expectedUrl || size !in 1..MAX_APK_BYTES ||
        !Regex("sha256:[0-9a-f]{64}").matches(digest)) {
        throw UpdateFailure("릴리스에 검증 가능한 APK 정보가 없습니다.")
    }
    return GitHubRelease(version, expectedUrl, size, digest.removePrefix("sha256:"), release.optString("body").take(1500))
}

private data class StableVersion(val major: Int, val minor: Int, val patch: Int) : Comparable<StableVersion> {
    override fun compareTo(other: StableVersion): Int = compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch })
}

private val versionPattern = Regex("(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})")

private fun stableVersion(text: String): StableVersion? = versionPattern.matchEntire(text)?.destructured?.let {
    val (major, minor, patch) = it
    StableVersion(major.toInt(), minor.toInt(), patch.toInt())
}

internal fun allowedAssetRedirect(url: HttpUrl): Boolean =
    url.isHttps && url.port == 443 && url.username.isEmpty() && url.password.isEmpty() &&
        url.host in setOf("github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com")

internal class UpdateFailure(message: String) : IOException(message)

class GitHubUpdates(private val context: Context) {
    private val prefs = context.getSharedPreferences("github_release_check", Context.MODE_PRIVATE)
    private val mutex = Mutex()
    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.MINUTES)
        .build()
    private val stateFlow = MutableStateFlow(UpdateState())
    val state = stateFlow.asStateFlow()
    private val directory = File(context.cacheDir, "updates")
    private val apk = File(directory, "VoiceArchive-update.apk")
    @Suppress("DEPRECATION")
    val installedVersion: String by lazy {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
    }

    suspend fun check(automatic: Boolean) = withContext(Dispatchers.IO) {
        if (!context.resources.getBoolean(R.bool.github_updates) || !mutex.tryLock()) return@withContext
        try {
            val now = System.currentTimeMillis()
            if (automatic && now - prefs.getLong("last_attempt", 0L) in 0 until CHECK_INTERVAL) return@withContext
            prefs.edit().putLong("last_attempt", now).apply()
            val previous = stateFlow.value
            stateFlow.value = previous.copy(phase = UpdatePhase.CHECKING, error = null)
            try {
                val request = request(API.toHttpUrl())
                    .header("Accept", "application/vnd.github+json")
                    .header("X-GitHub-Api-Version", "2022-11-28")
                    .build()
                val release = client.newCall(request).execute().use { response ->
                    when (response.code) {
                        404 -> throw UpdateFailure("GitHub에서 배포 정보를 찾지 못했습니다.")
                        403, 429 -> throw UpdateFailure("GitHub 요청 한도에 도달했습니다. 잠시 후 다시 확인하세요.")
                    }
                    val body = response.body
                    if (!response.isSuccessful || body == null) throw UpdateFailure("최신 릴리스 정보를 가져오지 못했습니다.")
                    readRelease(releaseText(body), installedVersion)
                }
                stateFlow.value = if (release == null) {
                    apk.delete()
                    UpdateState(UpdatePhase.CURRENT)
                } else {
                    val ready = apk.isFile && matchesDigest(apk, release) && runCatching { validatePackage(apk, release) }.isSuccess
                    if (!ready) apk.delete()
                    UpdateState(if (ready) UpdatePhase.READY else UpdatePhase.AVAILABLE, release)
                }
            } catch (cancelled: CancellationException) {
                stateFlow.value = previous
                throw cancelled
            } catch (failure: Exception) {
                stateFlow.value = previous.copy(error = userError(failure, "릴리스 확인에 실패했습니다. 네트워크를 확인하세요."))
            }
        } finally {
            mutex.unlock()
        }
    }

    suspend fun download() = withContext(Dispatchers.IO) {
        if (!context.resources.getBoolean(R.bool.github_updates) || !mutex.tryLock()) return@withContext
        try {
            val release = stateFlow.value.release ?: return@withContext
            stateFlow.value = UpdateState(UpdatePhase.DOWNLOADING, release)
            val temporary = File(directory, "VoiceArchive-update.part.apk")
            try {
                if ((!directory.isDirectory && !directory.mkdirs()) || directory.usableSpace < release.size) {
                    throw UpdateFailure("업데이트 파일을 저장할 공간이 부족합니다.")
                }
                downloadAsset(release, temporary)
                validatePackage(temporary, release)
                Files.move(temporary.toPath(), apk.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                stateFlow.value = UpdateState(UpdatePhase.READY, release)
            } catch (cancelled: CancellationException) {
                stateFlow.value = UpdateState(UpdatePhase.AVAILABLE, release)
                throw cancelled
            } catch (failure: Exception) {
                stateFlow.value = UpdateState(UpdatePhase.AVAILABLE, release, error = userError(failure, "업데이트 다운로드에 실패했습니다."))
            } finally {
                temporary.delete()
            }
        } finally {
            mutex.unlock()
        }
    }

    fun installationIntent(): Intent {
        val release = stateFlow.value.release
        if (stateFlow.value.phase != UpdatePhase.READY || release == null || !apk.isFile) {
            if (release != null && stateFlow.value.phase == UpdatePhase.READY) {
                stateFlow.value = UpdateState(UpdatePhase.AVAILABLE, release)
            }
            throw UpdateFailure("설치할 업데이트 파일을 다시 내려받으세요.")
        }
        if (!context.packageManager.canRequestPackageInstalls()) {
            return Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
        }
        val content = FileProvider.getUriForFile(context, "${context.packageName}.updates", apk)
        return Intent(Intent.ACTION_VIEW).setDataAndType(content, APK_MIME_TYPE)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply {
                clipData = ClipData.newRawUri("VoiceArchive APK", content)
            }
    }

    private suspend fun downloadAsset(release: GitHubRelease, temporary: File) {
        var url = release.url.toHttpUrl()
        repeat(5) {
            currentCoroutineContext().ensureActive()
            if (!allowedAssetRedirect(url)) throw UpdateFailure("허용되지 않은 다운로드 주소입니다.")
            client.newCall(request(url).build()).execute().use { response ->
                if (response.isRedirect) {
                    url = response.header("Location")?.let(url::resolve)
                        ?: throw UpdateFailure("GitHub에서 올바른 다운로드 주소를 보내지 않았습니다.")
                } else {
                    val body = response.body
                    if (!response.isSuccessful || body == null) throw UpdateFailure("GitHub에서 APK를 받을 수 없습니다.")
                    writeApk(body, temporary, release)
                    return
                }
            }
        }
        throw UpdateFailure("다운로드 주소 이동 횟수를 초과했습니다.")
    }

    private suspend fun writeApk(body: ResponseBody, target: File, release: GitHubRelease) {
        val declared = body.contentLength()
        if (declared >= 0 && declared != release.size) throw UpdateFailure("릴리스와 다운로드 파일 크기가 다릅니다.")
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        var lastReport = 0L
        body.byteStream().use { input ->
            target.outputStream().buffered().use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > release.size) throw UpdateFailure("다운로드 파일이 릴리스에 게시된 크기보다 큽니다.")
                    digest.update(buffer, 0, count)
                    output.write(buffer, 0, count)
                    if (total - lastReport >= 256 * 1024) {
                        stateFlow.value = UpdateState(UpdatePhase.DOWNLOADING, release, total)
                        lastReport = total
                    }
                }
            }
        }
        if (total != release.size || digest.digest().hex() != release.sha256) {
            throw UpdateFailure("APK 무결성 검증에 실패했습니다.")
        }
    }

    private fun matchesDigest(file: File, release: GitHubRelease): Boolean {
        if (file.length() != release.size) return false
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().hex() == release.sha256
    }

    @Suppress("DEPRECATION")
    private fun validatePackage(file: File, release: GitHubRelease) {
        val manager = context.packageManager
        val installed = manager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        val candidate = manager.getPackageArchiveInfo(file.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
            ?: throw UpdateFailure("다운로드 파일에서 Android 패키지를 읽을 수 없습니다.")
        if (candidate.packageName != installed.packageName || candidate.versionName != release.version ||
            candidate.longVersionCode <= installed.longVersionCode) {
            throw UpdateFailure("이 앱에 설치할 수 있는 최신 APK가 아닙니다.")
        }
        val trusted = signerDigests(installed)
        if (trusted.isEmpty() || signerDigests(candidate) != trusted) {
            throw UpdateFailure("설치된 앱과 APK의 서명 인증서가 다릅니다.")
        }
    }

    private fun signerDigests(info: PackageInfo): Set<String> =
        info.signingInfo?.apkContentsSigners.orEmpty().map {
            MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).hex()
        }.toSet()

    private fun request(url: HttpUrl) = Request.Builder().url(url).header("User-Agent", "VoiceArchive/$installedVersion")

    private fun releaseText(body: ResponseBody): String {
        val limit = 512 * 1024L
        return body.source().use { source ->
            if (source.request(limit + 1)) throw UpdateFailure("GitHub 릴리스 정보가 너무 큽니다.")
            source.readUtf8()
        }
    }

    private fun userError(error: Exception, fallback: String) = (error as? UpdateFailure)?.message ?: fallback
    private fun ByteArray.hex() = joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }
}

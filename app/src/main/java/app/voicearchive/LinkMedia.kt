package app.voicearchive

import android.util.Xml
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

data class Episode(val title: String, val url: String)
sealed interface LinkImport {
    data class Downloaded(val id: String) : LinkImport
    data class Feed(val episodes: List<Episode>) : LinkImport
}

internal fun isPublicAddress(address: InetAddress): Boolean {
    if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
        address.isSiteLocalAddress || address.isMulticastAddress) return false
    val octets = address.address.map { it.toInt() and 255 }
    if (address is Inet4Address) {
        val (a, b, c) = octets
        return a in 1..223 && !(a == 100 && b in 64..127) && !(a == 192 && b == 0)
            && !(a == 192 && b == 88 && c == 99) && !(a == 198 && b in 18..19)
            && !(a == 198 && b == 51 && c == 100) && !(a == 203 && b == 0 && c == 113)
    }
    if (address !is Inet6Address || octets[0] !in 0x20..0x3f) return false
    if (octets[0] == 0x20 && octets[1] == 0x02) return false
    if (octets[0] == 0x20 && octets[1] == 0x01) {
        if (octets[2] < 2 || (octets[2] == 0x0d && octets[3] == 0xb8)) return false
    }
    return true
}

class LinkMedia(private val app: ArchiveApplication) {
    private val client = OkHttpClient.Builder()
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val addresses = Dns.SYSTEM.lookup(hostname)
                if (addresses.isEmpty() || addresses.any { !isPublicAddress(it) }) throw UnknownHostException("Public host required")
                return addresses
            }
        }).proxy(Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false)
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).callTimeout(15, TimeUnit.MINUTES).build()

    suspend fun import(link: SourceLink, language: String, title: String? = null, update: (Long, Long?) -> Unit): LinkImport =
        withContext(Dispatchers.IO) {
            app.ready.await()
            var next = link.original
            repeat(6) {
                currentCoroutineContext().ensureActive()
                val checked = parseLink(next)
                require(checked.platform !in setOf("YouTube", "Instagram")) { "이 플랫폼은 원본 앱 또는 파일 가져오기를 사용하세요." }
                val url = requireNotNull(checked.original.toHttpUrlOrNull()) { "지원하는 HTTPS 주소를 입력하세요." }
                try {
                    val numeric = url.host.contains(':') || url.host.matches(Regex("[0-9.]+"))
                    if (numeric) require(isPublicAddress(InetAddress.getByName(url.host))) { "공개 주소만 가져올 수 있습니다." }
                    client.newCall(Request.Builder().url(url).get()
                        .header("Accept", "audio/*, video/*, application/rss+xml, application/atom+xml, application/xml, application/octet-stream")
                        .build()).execute().use { response ->
                        if (response.isRedirect) {
                            val location = response.header("Location") ?: error("이동할 주소가 없습니다.")
                            next = url.resolve(location)?.toString() ?: error("이동할 주소를 확인할 수 없습니다.")
                        } else {
                            require(response.isSuccessful) { statusMessage(response.code) }
                            return@withContext consume(response, checked, language, title, update)
                        }
                    }
                } catch (_: UnknownHostException) {
                    throw IllegalArgumentException("공개 미디어 서버 주소를 확인할 수 없습니다.")
                }
            }
            error("웹 주소 이동 횟수가 한도를 넘었습니다.")
        }

    private suspend fun consume(
        response: Response, link: SourceLink, language: String, title: String?, update: (Long, Long?) -> Unit,
    ): LinkImport {
        val body = requireNotNull(response.body) { "응답 본문이 없습니다." }
        val type = body.contentType()
        val subtype = type?.subtype.orEmpty()
        if (subtype in setOf("rss+xml", "atom+xml", "xml")) {
            val episodes = body.byteStream().use(::feed)
            require(episodes.isNotEmpty()) { "공개 음성 파일이 연결된 팟캐스트 항목을 찾지 못했습니다." }
            return LinkImport.Feed(episodes)
        }
        require(type?.type in setOf("audio", "video") || subtype == "octet-stream") {
            "직접 오디오·영상 파일이나 팟캐스트 RSS 주소가 필요합니다."
        }
        val size = body.contentLength().takeIf { it >= 0 }
        require(size == null || size <= MAX_BYTES) { "다운로드 파일 크기가 한도를 넘었습니다." }
        app.store.originalDirectory.mkdirs()
        val id = ArchiveStore.id()
        val file = File(app.store.originalDirectory, "$id.media")
        try {
            val count = body.byteStream().use { input ->
                file.outputStream().use { output ->
                    var bytes = 0L
                    var reported = 0L
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        bytes += read
                        require(bytes <= MAX_BYTES && file.usableSpace >= 32 * 1024 * 1024) { "저장 공간 또는 크기 한도를 확인하세요." }
                        output.write(buffer, 0, read)
                        if (bytes - reported >= 512 * 1024) {
                            reported = bytes
                            update(bytes, size)
                        }
                    }
                    bytes
                }
            }
            require(count > 0 && (size == null || size == count)) { "파일 다운로드가 중간에 끊겼습니다." }
            val originalTitle = title?.takeIf(String::isNotBlank)
                ?: response.request.url.pathSegments.lastOrNull()?.takeIf(String::isNotBlank)
                ?: link.platform
            app.store.create(Entry(id, originalTitle.take(180), Source.FILE, language, media = "internal:$id.media",
                url = link.saved, status = Status.QUEUED))
            app.jobs.kick()
            return LinkImport.Downloaded(id)
        } catch (error: Exception) {
            file.delete()
            throw error
        }
    }

    private fun feed(stream: InputStream): List<Episode> {
        val data = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val n = stream.read(buffer)
            if (n < 0) break
            require(data.size() + n <= 2 * 1024 * 1024) { "팟캐스트 피드 크기가 한도를 넘었습니다." }
            data.write(buffer, 0, n)
        }
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        parser.setInput(data.toByteArray().inputStream(), null)
        val items = mutableListOf<Episode>()
        var partDepth = -1
        var titleDepth = -1
        var title = ""
        var link: String? = null
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT && items.size < 100) {
            val name = parser.name?.substringAfterLast(':')
            when (event) {
                XmlPullParser.DOCDECL -> error("외부 문서 선언이 포함된 피드는 가져올 수 없습니다.")
                XmlPullParser.START_TAG -> when {
                    name in setOf("item", "entry") -> { partDepth = parser.depth; title = ""; link = null }
                    partDepth >= 0 && name == "title" && parser.depth == partDepth + 1 -> titleDepth = parser.depth
                    partDepth >= 0 && name == "enclosure" -> link = parser.getAttributeValue(null, "url")
                    partDepth >= 0 && name == "link" && parser.getAttributeValue(null, "rel") == "enclosure" ->
                        link = parser.getAttributeValue(null, "href")
                }
                XmlPullParser.TEXT -> if (titleDepth >= 0 && title.length < 180) title += parser.text.take(180 - title.length)
                XmlPullParser.END_TAG -> {
                    if (parser.depth == titleDepth) titleDepth = -1
                    if (parser.depth == partDepth) {
                        link?.let { url ->
                            runCatching { parseLink(url) }.getOrNull()?.let { valid ->
                                if (valid.platform !in setOf("YouTube", "Instagram"))
                                    items += Episode(title.trim().ifBlank { "팟캐스트 항목" }, valid.original)
                            }
                        }
                        partDepth = -1
                    }
                }
            }
            event = parser.nextToken()
        }
        return items.distinctBy(Episode::url)
    }

    private fun statusMessage(code: Int) = when (code) {
        401, 403 -> "접근 권한이 필요하거나 링크가 만료되었습니다."
        404, 410 -> "서버에서 파일을 찾지 못했습니다."
        else -> "미디어 요청이 완료되지 않았습니다. 응답 코드 $code"
    }

    companion object { private const val MAX_BYTES = 8L * 1024 * 1024 * 1024 }
}

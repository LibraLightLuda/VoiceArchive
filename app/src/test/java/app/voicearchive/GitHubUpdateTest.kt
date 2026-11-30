package app.voicearchive

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GitHubUpdateTest {
    private val hash = "6a".repeat(32)
    private val repoUrl = "https://github.com/LibraLightLuda/VoiceArchive"

    @Test fun versionComparisonIsNumeric() {
        assertEquals("0.1.10", readRelease(release("0.1.10").toString(), "0.1.9")?.version)
        assertNull(readRelease(release("0.1.9").toString(), "0.1.10"))
        assertNull(readRelease(release("0.1.9").toString(), "0.1.9"))
    }

    @Test fun onlyStablePublishedVersionsAreUpdates() {
        assertNull(readRelease(release("0.2.0").put("draft", true).toString(), "0.1.1"))
        assertNull(readRelease(release("0.2.0").put("prerelease", true).toString(), "0.1.1"))
        assertNull(readRelease(release("0.2.0-rc.1").toString(), "0.1.1"))
        assertNull(readRelease(release("00.2.0").toString(), "0.1.1"))
    }

    @Test fun verifiedAssetMetadataIsRequired() {
        val valid = readRelease(release("0.2.0").toString(), "0.1.1")
        assertEquals(hash, valid?.sha256)
        assertEquals(30_000_000L, valid?.size)
        assertThrows(UpdateFailure::class.java) {
            readRelease(release("0.2.0", digest = "sha256:invalid").toString(), "0.1.1")
        }
        assertThrows(UpdateFailure::class.java) {
            readRelease(release("0.2.0", url = "$repoUrl.evil.example/update.apk").toString(), "0.1.1")
        }
        assertThrows(UpdateFailure::class.java) {
            readRelease(release("0.2.0", size = Long.MAX_VALUE).toString(), "0.1.1")
        }
        assertThrows(UpdateFailure::class.java) {
            readRelease(release("0.2.0").put("assets", JSONArray()).toString(), "0.1.1")
        }
    }

    @Test fun redirectsStayOnExpectedHttpsHosts() {
        assertTrue(allowedAssetRedirect("https://release-assets.githubusercontent.com/assets/file".toHttpUrl()))
        assertFalse(allowedAssetRedirect("http://release-assets.githubusercontent.com/assets/file".toHttpUrl()))
        assertFalse(allowedAssetRedirect("https://release-assets.githubusercontent.com.example.org/file".toHttpUrl()))
        assertFalse(allowedAssetRedirect("https://github.com:444/file".toHttpUrl()))
        assertFalse(allowedAssetRedirect("https://user@github.com/file".toHttpUrl()))
    }

    private fun release(
        version: String,
        digest: String = "sha256:$hash",
        url: String = "$repoUrl/releases/download/v$version/VoiceArchive-$version.apk",
        size: Long = 30_000_000,
    ) = JSONObject()
        .put("tag_name", "v$version")
        .put("body", "Update notes")
        .put("assets", JSONArray().put(JSONObject()
            .put("name", "VoiceArchive-$version.apk")
            .put("state", "uploaded")
            .put("browser_download_url", url)
            .put("size", size)
            .put("digest", digest)))
}

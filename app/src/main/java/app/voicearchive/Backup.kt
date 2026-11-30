package app.voicearchive

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.SecureRandom
import java.time.LocalDate
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class Backup(private val app: ArchiveApplication) {
    suspend fun export(uri: Uri, password: CharArray): Int = withContext(Dispatchers.IO) {
        require(password.size >= 8)
        app.ready.await()
        val rows = app.store.backupRows()
        val encoded = JSONArray()
        for ((record, cues) in rows) {
            encoded.put(JSONObject().put("title", record.title).put("lang", record.language)
                .put("created", record.createdAt).put("day", record.day).put("duration", record.durationMs)
                .put("favorite", record.favorite).put("tags", record.tags).put("memo", record.memo)
                .put("collection", record.collection).put("url", record.url ?: JSONObject.NULL)
                .put("engine", record.engine).put("source", record.source.name)
                .put("cues", JSONArray().apply {
                    cues.forEach { item -> put(JSONObject().put("start", item.startMs ?: JSONObject.NULL)
                        .put("end", item.endMs ?: JSONObject.NULL).put("text", item.text)
                        .put("speaker", item.speaker).put("bookmark", item.bookmark).put("edited", item.edited)) }
                }))
        }
        val plain = encoded.toString().toByteArray(Charsets.UTF_8)
        try {
            require(plain.size <= LIMIT) { "텍스트 백업 크기가 지원 한도를 넘었습니다." }
            val salt = ByteArray(16).also(SecureRandom()::nextBytes)
            val nonce = ByteArray(12).also(SecureRandom()::nextBytes)
            val header = MAGIC + salt + nonce
            val encrypted = cipher(Cipher.ENCRYPT_MODE, password, salt, nonce, header).doFinal(plain)
            requireNotNull(app.contentResolver.openOutputStream(uri, "wt")).use { output ->
                output.write(header)
                output.write(encrypted)
            }
            rows.size
        } finally {
            plain.fill(0)
        }
    }

    suspend fun restore(uri: Uri, password: CharArray): Int = withContext(Dispatchers.IO) {
        require(password.size >= 8)
        app.ready.await()
        val encrypted = requireNotNull(app.contentResolver.openInputStream(uri)).use { it.readBinary(LIMIT + 64) }
        val headSize = MAGIC.size + 16 + 12
        require(encrypted.size > headSize + 16 && encrypted.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) {
            "소리책 백업 파일 형식을 확인하세요."
        }
        val header = encrypted.copyOfRange(0, headSize)
        val salt = header.copyOfRange(MAGIC.size, MAGIC.size + 16)
        val nonce = header.copyOfRange(MAGIC.size + 16, headSize)
        val plain = try {
            cipher(Cipher.DECRYPT_MODE, password, salt, nonce, header).doFinal(encrypted, headSize, encrypted.size - headSize)
        } catch (_: AEADBadTagException) {
            throw IllegalArgumentException("비밀번호가 다르거나 백업 파일이 손상되었습니다.")
        }
        val rows = try {
            val array = JSONArray(plain.toString(Charsets.UTF_8))
            require(array.length() <= 10_000) { "복원할 기록 개수가 지원 한도를 넘었습니다." }
            var cueCount = 0
            List(array.length()) { index ->
                val json = array.getJSONObject(index)
                val title = json.getString("title").trim().take(180).ifBlank { "복원한 기록" }
                val date = LocalDate.parse(json.getString("day")).toString()
                val link = json.optString("url").takeIf { it.isNotBlank() && it != "null" }
                    ?.let { runCatching { parseLink(it).saved }.getOrNull() }
                val record = Entry(ArchiveStore.id(), title, Source.valueOf(json.getString("source")),
                    json.optString("lang", "ko-KR").take(35), url = link,
                    createdAt = json.getLong("created").coerceIn(0, 253402300799999),
                    day = date, durationMs = json.getLong("duration").coerceAtLeast(0),
                    favorite = json.optBoolean("favorite"), tags = json.optString("tags").take(500),
                    memo = json.optString("memo").take(10_000), collection = json.optString("collection").take(100),
                    engine = json.optString("engine").take(120))
                val captions = json.getJSONArray("cues")
                cueCount += captions.length()
                require(cueCount <= 100_000) { "복원할 자막 구간 수가 지원 한도를 넘었습니다." }
                record to List(captions.length()) { row ->
                    val item = captions.getJSONObject(row)
                    val start = if (item.isNull("start")) null else item.getLong("start")
                    val end = if (item.isNull("end")) null else item.getLong("end")
                    require((start == null && end == null) || (start != null && end != null && start >= 0 && end >= start))
                    Cue(startMs = start, endMs = end, text = item.getString("text").take(100_000),
                        speaker = item.optString("speaker").take(100),
                        bookmark = item.optBoolean("bookmark"), edited = item.optBoolean("edited"))
                }
            }
        } finally {
            plain.fill(0)
        }
        app.store.restoreBundle(rows)
        rows.size
    }

    private fun cipher(mode: Int, password: CharArray, salt: ByteArray, nonce: ByteArray, header: ByteArray): Cipher {
        val spec = PBEKeySpec(password, salt, 600_000, 256)
        val key = try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded }
        finally { spec.clearPassword() }
        return try {
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
                updateAAD(header)
            }
        } finally { key.fill(0) }
    }

    private fun InputStream.readBinary(limit: Int): ByteArray {
        val bytes = ByteArrayOutputStream()
        val chunk = ByteArray(64 * 1024)
        while (true) {
            val n = read(chunk)
            if (n < 0) return bytes.toByteArray()
            require(bytes.size() + n <= limit) { "백업 파일 크기가 지원 한도를 넘었습니다." }
            bytes.write(chunk, 0, n)
        }
    }

    companion object {
        private val MAGIC = byteArrayOf(0x56, 0x41, 0x31, 0)
        private const val LIMIT = 24 * 1024 * 1024
    }
}

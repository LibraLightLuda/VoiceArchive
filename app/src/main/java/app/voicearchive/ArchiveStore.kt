package app.voicearchive

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.time.LocalDate
import java.util.UUID

enum class Source { MIC, PLAYBACK, FILE, CALL_FILE, CAPTION, LINK, MERGED }
enum class Status { QUEUED, RUNNING, PAUSED, CAPTURING, DONE, PARTIAL, FAILED }

data class Entry(
    val id: String,
    val title: String,
    val source: Source,
    val language: String = "ko-KR",
    val media: String? = null,
    val url: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val day: String = LocalDate.now().toString(),
    val status: Status = Status.DONE,
    val durationMs: Long = 0,
    val processedMs: Long = 0,
    val favorite: Boolean = false,
    val tags: String = "",
    val memo: String = "",
    val collection: String = "",
    val deletedAt: Long? = null,
    val statusDetail: String = "",
    val engine: String = "",
    val updatedAt: Long = createdAt,
    val fingerprint: String? = null,
)

data class Cue(
    val key: Long = 0,
    val startMs: Long? = null,
    val endMs: Long? = null,
    val text: String,
    val speaker: String = "",
    val bookmark: Boolean = false,
    val edited: Boolean = false,
)

data class ArchiveItem(val entry: Entry, val excerpt: String)

class ArchiveStore(private val context: Context) : SQLiteOpenHelper(context, "voice-archive.db", null, 1) {
    private val revision = MutableStateFlow(0L)
    val changes = revision.asStateFlow()
    val originalDirectory = File(context.filesDir, "originals")

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE records (
                id TEXT PRIMARY KEY, title TEXT NOT NULL, source TEXT NOT NULL, language TEXT NOT NULL,
                media TEXT, url TEXT, created INTEGER NOT NULL, day TEXT NOT NULL, status TEXT NOT NULL,
                duration INTEGER NOT NULL, processed INTEGER NOT NULL, favorite INTEGER NOT NULL,
                tags TEXT NOT NULL, memo TEXT NOT NULL, collection TEXT NOT NULL, deleted INTEGER,
                detail TEXT NOT NULL, engine TEXT NOT NULL, updated INTEGER NOT NULL, fingerprint TEXT
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX records_feed ON records(deleted,day,created DESC)")
        db.execSQL("CREATE INDEX records_queue ON records(status,deleted,created)")
        db.execSQL("""
            CREATE TABLE cues (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                record TEXT NOT NULL REFERENCES records(id) ON DELETE CASCADE,
                lane INTEGER NOT NULL DEFAULT 0,
                start INTEGER, end INTEGER, text TEXT NOT NULL, speaker TEXT NOT NULL DEFAULT '',
                bookmark INTEGER NOT NULL DEFAULT 0, edited INTEGER NOT NULL DEFAULT 0,
                CHECK ((start IS NULL AND end IS NULL) OR (start >= 0 AND end >= start))
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX cues_timeline ON cues(record,lane,start,id)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        error("Missing migration $oldVersion → $newVersion")
    }

    fun create(entry: Entry, cues: List<Cue> = emptyList()) = transaction {
        insertOrThrow("records", null, entry.values())
        cues.forEach { insertOrThrow("cues", null, it.values(entry.id, 0)) }
    }

    fun backupRows(): List<Pair<Entry, List<Cue>>> {
        val db = readableDatabase
        db.beginTransactionNonExclusive()
        return try {
            val entries = db.rawQuery("SELECT * FROM records WHERE deleted IS NULL AND status NOT IN ('RUNNING','CAPTURING')",
                null).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.entry()) } }
            require(entries.size <= 10_000) { "백업할 기록 개수가 지원 한도를 넘었습니다." }
            val size = db.rawQuery("""
                SELECT COALESCE(SUM(length(CAST(c.text AS BLOB))),0) FROM cues c JOIN records r ON r.id=c.record
                WHERE c.lane=0 AND r.deleted IS NULL AND r.status NOT IN ('RUNNING','CAPTURING')
            """.trimIndent(), null).use { if (it.moveToFirst()) it.getLong(0) else 0 }
            require(size <= 20L * 1024 * 1024) { "백업할 기록의 텍스트 크기가 지원 한도를 넘었습니다." }
            entries.map { it to cues(it.id) }.also { db.setTransactionSuccessful() }
        } finally { db.endTransaction() }
    }

    fun restoreBundle(rows: List<Pair<Entry, List<Cue>>>) = transaction {
        rows.forEach { (entry, cues) ->
            insertOrThrow("records", null, entry.values())
            cues.forEach { insertOrThrow("cues", null, it.values(entry.id, 0)) }
        }
    }

    fun load(id: String): Entry? = readableDatabase.rawQuery("SELECT * FROM records WHERE id=?", arrayOf(id)).use {
        if (it.moveToFirst()) it.entry() else null
    }

    fun list(search: String, trash: Boolean, favorites: Boolean, day: String?, collection: String?): List<ArchiveItem> {
        val conditions = mutableListOf(if (trash) "r.deleted IS NOT NULL" else "r.deleted IS NULL")
        val parameters = mutableListOf<String>()
        if (favorites) conditions += "r.favorite=1"
        if (day != null) {
            conditions += "r.day=?"
            parameters += day
        }
        if (collection != null) {
            conditions += "r.collection=?"
            parameters += collection
        }
        if (search.isNotBlank()) {
            conditions += """
                (r.title LIKE ? ESCAPE '\' OR r.tags LIKE ? ESCAPE '\' OR r.memo LIKE ? ESCAPE '\'
                 OR EXISTS(SELECT 1 FROM cues c WHERE c.record=r.id AND c.lane=0 AND c.bookmark=0
                     AND (c.text LIKE ? ESCAPE '\' OR c.speaker LIKE ? ESCAPE '\')))
            """.trimIndent()
            val escaped = search.trim().take(200).replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
            repeat(5) { parameters += "%$escaped%" }
        }
        val sort = if (search.isNotBlank()) "(c.text LIKE ? ESCAPE '\') DESC, " else ""
        val query = """
            SELECT r.*, COALESCE((SELECT substr(c.text,1,180) FROM cues c
              WHERE c.record=r.id AND c.lane=0 AND c.bookmark=0 ORDER BY ${sort}c.start,c.id LIMIT 1),'') AS excerpt
            FROM records r WHERE ${conditions.joinToString(" AND ")} ORDER BY r.created DESC
        """.trimIndent()
        val bind = if (search.isNotBlank()) listOf(parameters.last()) + parameters else parameters
        return readableDatabase.rawQuery(query, bind.toTypedArray()).use { cursor ->
            buildList { while (cursor.moveToNext()) add(ArchiveItem(cursor.entry(), cursor.string("excerpt"))) }
        }
    }

    fun cues(id: String, lane: Int = 0): List<Cue> =
        readableDatabase.rawQuery(
            "SELECT c.* FROM cues c JOIN records r ON r.id=c.record WHERE c.record=? AND c.lane=? " +
                "ORDER BY CASE WHEN r.source='MERGED' THEN c.id ELSE c.start END,c.id", arrayOf(id, lane.toString())
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.cue()) } }

    fun queued(): Entry? = readableDatabase.rawQuery(
        "SELECT * FROM records WHERE status='QUEUED' AND deleted IS NULL ORDER BY created LIMIT 1", null
    ).use { if (it.moveToFirst()) it.entry() else null }

    fun state(id: String, status: Status, detail: String = "", duration: Long? = null, engine: String? = null) =
        transaction {
            update("records", ContentValues().apply {
                put("status", status.name)
                put("detail", detail)
                put("updated", System.currentTimeMillis())
                duration?.let { put("duration", it) }
                engine?.let { put("engine", it) }
            }, "id=? AND deleted IS NULL", arrayOf(id))
        }

    fun pause(id: String) = transaction {
        update("records", ContentValues().apply { put("status", Status.PAUSED.name) },
            "id=? AND deleted IS NULL AND status IN ('QUEUED','RUNNING')", arrayOf(id))
    }

    fun enqueue(id: String) = transaction {
        update("records", ContentValues().apply {
            put("status", Status.QUEUED.name)
            put("detail", "")
        }, "id=? AND deleted IS NULL AND status IN ('FAILED','PAUSED','PARTIAL')", arrayOf(id))
    }

    fun begin(id: String, engine: String): Boolean = transaction {
        update("records", ContentValues().apply {
            put("status", Status.RUNNING.name)
            put("detail", "")
            put("engine", engine)
        }, "id=? AND status='QUEUED' AND deleted IS NULL", arrayOf(id)) == 1
    }

    fun confirmFingerprint(id: String, fingerprint: String): Boolean = transaction {
        update("records", ContentValues().apply { put("fingerprint", fingerprint) },
            "id=? AND deleted IS NULL AND status='RUNNING' AND (fingerprint IS NULL OR fingerprint=?)",
            arrayOf(id, fingerprint)) == 1
    }

    fun updateDeclaredDuration(id: String, duration: Long) = transaction {
        update("records", ContentValues().apply { put("duration", duration) },
            "id=? AND status='RUNNING' AND deleted IS NULL", arrayOf(id))
    }

    fun finishJob(id: String, status: Status, detail: String, duration: Long?) = transaction {
        update("records", ContentValues().apply {
            put("status", status.name)
            put("detail", detail)
            duration?.let { put("duration", it) }
            put("updated", System.currentTimeMillis())
        }, "id=? AND deleted IS NULL AND status='RUNNING'", arrayOf(id))
    }

    fun recoverAfterExit() {
        transaction {
            execSQL("UPDATE records SET status='PAUSED', detail='앱 종료로 작업이 멈췄습니다.' WHERE status='RUNNING'")
        }
        val captures = readableDatabase.rawQuery("SELECT * FROM records WHERE status='CAPTURING'", null).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.entry()) }
        }
        captures.forEach { entry ->
            val duration = entry.media?.let(::internalFile)?.let { runCatching { WavWriter.repair(it) }.getOrNull() }
            state(entry.id, Status.PARTIAL, "녹음 중 앱이 종료되었습니다.", duration ?: entry.processedMs)
        }
    }

    fun checkpoint(id: String, cursorMs: Long, cue: Cue?, lane: Int = 0): Boolean = transaction {
        val status = rawQuery("SELECT status FROM records WHERE id=? AND deleted IS NULL", arrayOf(id)).use {
            if (it.moveToFirst()) it.getString(0) else null
        }
        if (status != Status.RUNNING.name && status != Status.CAPTURING.name) return@transaction false
        cue?.let {
            val duplicate = rawQuery("SELECT 1 FROM cues WHERE record=? AND lane=? AND start=? AND end=? AND bookmark=0",
                arrayOf(id, lane.toString(), it.startMs.toString(), it.endMs.toString())).use(Cursor::moveToFirst)
            if (!duplicate) insertOrThrow("cues", null, it.values(id, lane))
        }
        if (lane == 0) execSQL("UPDATE records SET processed=max(processed,?),updated=? WHERE id=?",
            arrayOf<Any>(cursorMs, System.currentTimeMillis(), id))
        true
    }

    fun mark(id: String, positionMs: Long) = transaction {
        insertOrThrow("cues", null, Cue(startMs = positionMs, endMs = positionMs, text = "북마크", bookmark = true).values(id, 0))
    }

    fun markGap(id: String, start: Long, end: Long) = transaction {
        insertOrThrow("cues", null, Cue(startMs = start, endMs = end, text = "전사 누락 구간", bookmark = true).values(id, 0))
    }

    fun editEntry(entry: Entry) = transaction {
        update("records", ContentValues().apply {
            put("title", entry.title.trim().take(180).ifBlank { "제목 없는 기록" })
            put("tags", entry.tags.trim().take(500))
            put("memo", entry.memo.take(10_000))
            put("collection", entry.collection.trim().take(100))
            put("favorite", entry.favorite)
            put("updated", System.currentTimeMillis())
        }, "id=?", arrayOf(entry.id))
    }

    fun editCue(id: String, cue: Cue) = transaction {
        update("cues", ContentValues().apply {
            put("text", cue.text.take(100_000))
            put("speaker", cue.speaker.trim().take(100))
            put("edited", cue.edited)
        }, "record=? AND id=? AND lane=0 AND bookmark=0", arrayOf(id, cue.key.toString()))
    }

    fun renameSpeaker(id: String, from: String, to: String) = transaction {
        if (from.isNotBlank() && to.isNotBlank()) {
            update("cues", ContentValues().apply { put("speaker", to.trim().take(100)); put("edited", 1) },
                "record=? AND lane=0 AND speaker=? AND bookmark=0", arrayOf(id, from))
        }
    }

    fun replaceText(id: String, from: String, to: String): List<Cue> {
        if (from.isBlank()) return emptyList()
        return transaction {
            val changed = cues(id).filter { !it.bookmark && from in it.text }
            changed.forEach { cue ->
                update("cues", ContentValues().apply {
                    put("text", cue.text.replace(from, to).take(100_000))
                    put("edited", 1)
                }, "id=? AND record=?", arrayOf(cue.key.toString(), id))
            }
            changed
        }
    }

    fun restoreCues(id: String, cues: List<Cue>) = transaction {
        cues.forEach { cue ->
            update("cues", ContentValues().apply {
                put("text", cue.text); put("speaker", cue.speaker); put("edited", cue.edited)
            }, "id=? AND record=? AND lane=0", arrayOf(cue.key.toString(), id))
        }
    }

    fun attachCaptions(id: String, cues: List<Cue>) = transaction {
        delete("cues", "record=? AND lane=2", arrayOf(id))
        cues.forEach { insertOrThrow("cues", null, it.values(id, 2)) }
    }

    fun publishProposal(id: String, proposal: List<Cue>) = transaction {
        delete("cues", "record=? AND lane=1", arrayOf(id))
        proposal.forEach { insertWithOnConflict("cues", null, it.values(id, 1), SQLiteDatabase.CONFLICT_IGNORE) }
    }

    fun applyProposal(id: String): Int = transaction {
        val current = cues(id).filterNot(Cue::bookmark)
        var applied = 0
        for (candidate in cues(id, 1)) {
            val match = current.singleOrNull { it.startMs == candidate.startMs && it.endMs == candidate.endMs }
            if (match != null) {
                applied += update("cues", ContentValues().apply { put("text", candidate.text) },
                    "id=? AND record=? AND lane=0 AND edited=0 AND speaker=''", arrayOf(match.key.toString(), id))
            } else if (current.none { existing -> overlaps(existing, candidate) }) {
                if (insertWithOnConflict("cues", null, candidate.values(id, 0), SQLiteDatabase.CONFLICT_IGNORE) != -1L) applied++
            }
        }
        applied
    }

    fun moveToTrash(id: String, trash: Boolean) = transaction {
        update("records", ContentValues().apply {
            if (trash) put("deleted", System.currentTimeMillis()) else putNull("deleted")
        }, "id=? AND status NOT IN ('RUNNING','CAPTURING')", arrayOf(id))
    }

    fun deletePermanently(id: String) {
        val media = transaction {
            val entry = load(id) ?: return@transaction null
            if (entry.deletedAt == null) return@transaction null
            delete("records", "id=?", arrayOf(id))
            entry.media?.takeIf { asset ->
                rawQuery("SELECT 1 FROM records WHERE media=? LIMIT 1", arrayOf(asset)).use { !it.moveToFirst() }
            }
        }
        media?.let { asset ->
            if (asset.startsWith("internal:")) internalFile(asset)?.delete()
            else runCatching {
                context.contentResolver.releasePersistableUriPermission(Uri.parse(asset), android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    }

    fun internalFile(ref: String): File? {
        val name = ref.takeIf { it.startsWith("internal:") }?.removePrefix("internal:") ?: return null
        return if (name.matches(Regex("[0-9a-f-]{36}\\.(wav|media)"))) File(originalDirectory, name) else null
    }

    fun mediaUri(entry: Entry): Uri? = entry.media?.let { asset ->
        if (asset.startsWith("internal:")) internalFile(asset)?.takeIf(File::isFile)?.let(Uri::fromFile)
        else Uri.parse(asset).takeIf { it.scheme == "content" }
    }

    fun replaceSource(id: String, uri: String) = transaction {
        update("records", ContentValues().apply {
            put("media", uri)
            put("status", Status.QUEUED.name)
            put("detail", "")
        }, "id=? AND deleted IS NULL AND status IN ('FAILED','PARTIAL','PAUSED')", arrayOf(id)) == 1
    }

    fun removeOrphanedOriginals() {
        val references = readableDatabase.rawQuery("SELECT media FROM records WHERE media LIKE 'internal:%'", null)
            .use { cursor -> buildSet { while (cursor.moveToNext()) add(cursor.getString(0).removePrefix("internal:")) } }
        originalDirectory.listFiles()?.forEach { asset ->
            if (asset.isFile && asset.name !in references && internalFile("internal:${asset.name}") != null) asset.delete()
        }
    }

    fun copyText(ids: List<String>, selected: Set<Long>? = null): String = transaction {
        val originals = ids.distinct().mapNotNull(::load).filter {
            it.deletedAt == null && it.status !in setOf(Status.RUNNING, Status.CAPTURING)
        }
        require(originals.isNotEmpty())
        val result = mutableListOf<Cue>()
        var offset = 0L
        originals.forEach { entry ->
            val items = cues(entry.id).filter { !it.bookmark && (selected == null || it.key in selected) }
            val initial = if (selected == null) 0 else items.mapNotNull(Cue::startMs).minOrNull() ?: 0
            items.forEach { cue ->
                result += cue.copy(key = 0, startMs = cue.startMs?.let { offset + it - initial },
                    endMs = cue.endMs?.let { offset + it - initial })
            }
            val end = items.mapNotNull(Cue::endMs).maxOrNull() ?: 0
            offset += (if (selected == null) maxOf(entry.durationMs, end) else end - initial).coerceAtLeast(0)
        }
        require(result.isNotEmpty()) { "새 기록에 저장할 텍스트 구간이 없습니다." }
        val newId = id()
        val title = if (originals.size > 1) "병합한 텍스트 · ${originals.size}개 기록"
            else "${originals.first().title} · 발췌"
        val languages = originals.map(Entry::language).distinct()
        insertOrThrow("records", null, Entry(newId, title.take(180), Source.MERGED, languages.singleOrNull().orEmpty(),
            durationMs = offset).values())
        result.forEach { insertOrThrow("cues", null, it.values(newId, 0)) }
        newId
    }

    private fun <T> transaction(block: SQLiteDatabase.() -> T): T {
        val db = writableDatabase
        db.beginTransaction()
        val value = try {
            db.block().also { db.setTransactionSuccessful() }
        } finally {
            db.endTransaction()
        }
        revision.update { it + 1 }
        return value
    }

    companion object {
        fun id(): String = UUID.randomUUID().toString()
    }
}

private fun overlaps(first: Cue, second: Cue): Boolean {
    val aStart = first.startMs ?: return false
    val aEnd = first.endMs ?: return false
    val bStart = second.startMs ?: return false
    val bEnd = second.endMs ?: return false
    return aStart < bEnd && bStart < aEnd
}

private fun Entry.values() = ContentValues().apply {
    put("id", id); put("title", title); put("source", source.name); put("language", language)
    put("media", media); put("url", url); put("created", createdAt); put("day", day); put("status", status.name)
    put("duration", durationMs); put("processed", processedMs); put("favorite", favorite)
    put("tags", tags); put("memo", memo); put("collection", collection); put("deleted", deletedAt)
    put("detail", statusDetail); put("engine", engine); put("updated", updatedAt); put("fingerprint", fingerprint)
}

private fun Cue.values(id: String, lane: Int) = ContentValues().also { values ->
    values.put("record", id); values.put("lane", lane); values.put("start", startMs); values.put("end", endMs)
    values.put("text", text); values.put("speaker", speaker); values.put("bookmark", bookmark); values.put("edited", edited)
}

private fun Cursor.string(column: String): String = getString(getColumnIndexOrThrow(column))
private fun Cursor.long(column: String): Long = getLong(getColumnIndexOrThrow(column))
private fun Cursor.nullLong(column: String): Long? = getColumnIndexOrThrow(column).let { if (isNull(it)) null else getLong(it) }
private fun Cursor.nullString(column: String): String? = getColumnIndexOrThrow(column).let { if (isNull(it)) null else getString(it) }

private fun Cursor.entry() = Entry(
    string("id"), string("title"), Source.valueOf(string("source")), string("language"), nullString("media"),
    nullString("url"), long("created"), string("day"), Status.valueOf(string("status")), long("duration"),
    long("processed"), long("favorite") != 0L, string("tags"), string("memo"), string("collection"),
    nullLong("deleted"), string("detail"), string("engine"), long("updated"), nullString("fingerprint")
)

private fun Cursor.cue() = Cue(
    long("id"), nullLong("start"), nullLong("end"), string("text"), string("speaker"),
    long("bookmark") != 0L, long("edited") != 0L
)

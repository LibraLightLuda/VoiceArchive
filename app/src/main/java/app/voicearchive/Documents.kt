package app.voicearchive

import java.text.Normalizer
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

private val timeLine = Regex("""(?m)^[ \t]*(\d{1,3}:\d{2}(?::\d{2})?[.,]\d{3})[ \t]+-->[ \t]+(\d{1,3}:\d{2}(?::\d{2})?[.,]\d{3})[^\r\n]*$""")
private val cueAnnotation = Regex("""</?(?:b|i|u|c(?:\.[^>\s]+)?|v(?:\s+[^>]*)?)>""", RegexOption.IGNORE_CASE)
private val voiceTag = Regex("""^<v\s+([^>]+)>""", RegexOption.IGNORE_CASE)

object Documents {
    fun parse(name: String, input: String): List<Cue> {
        val text = Normalizer.normalize(input.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n'),
            Normalizer.Form.NFC)
        if (name.endsWith(".txt", true) && !text.startsWith("WEBVTT") && !timeLine.containsMatchIn(text)) {
            return text.split(Regex("\n{2,}")).filter(String::isNotBlank).flatMap { paragraph ->
                paragraph.trim().chunked(40_000).map { Cue(text = it) }
            }.also { require(it.isNotEmpty()) { "기록할 스크립트가 비어 있습니다." } }
        }
        val parsed = text.split(Regex("\n[ \t]*\n")).mapNotNull { block ->
            if (block.trimStart().startsWith("NOTE") || block.trimStart().startsWith("STYLE") ||
                block.trimStart().startsWith("REGION")) return@mapNotNull null
            val match = timeLine.find(block) ?: return@mapNotNull null
            val start = parseTime(match.groupValues[1]) ?: return@mapNotNull null
            val end = parseTime(match.groupValues[2]) ?: return@mapNotNull null
            val content = block.substring(match.range.last + 1).trim()
            if (content.isBlank() || end <= start) return@mapNotNull null
            val speaker = voiceTag.find(content)?.groupValues?.get(1).orEmpty()
            Cue(startMs = start, endMs = end, text = content.replace(cueAnnotation, "")
                .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&").take(40_000),
                speaker = speaker.take(100))
        }
        require(parsed.isNotEmpty()) { "유효한 시간과 본문을 가진 자막을 찾지 못했습니다." }
        return parsed.sortedBy { it.startMs }
    }

    fun render(entry: Entry, cues: List<Cue>, format: ExportFormat, time: Boolean, speakers: Boolean): String {
        val content = transcriptCues(cues)
        return when (format) {
            ExportFormat.TXT -> content.joinToString("\n\n") { display(it, time, speakers) }
            ExportFormat.MD -> "# ${entry.title.replace('\n',' ')}\n\n" + content.joinToString("\n\n") { display(it, time, speakers) }
            ExportFormat.JSON -> JSONObject().put("schemaVersion", 1).put("title", entry.title)
                .put("source", entry.source.name).put("language", entry.language)
                .put("unit", "ms").put("cues", JSONArray().also { json ->
                    content.forEach { cue ->
                        json.put(JSONObject().put("text", cue.text).apply {
                            if (time) { put("start", cue.startMs ?: JSONObject.NULL); put("end", cue.endMs ?: JSONObject.NULL) }
                            if (speakers) put("speaker", cue.speaker)
                        })
                    }
                }).toString(2)
            ExportFormat.SRT, ExportFormat.VTT -> {
                require(content.isNotEmpty() && content.all { it.startMs != null && it.endMs != null }) {
                    "이 자막 형식에는 모든 구간의 시작·종료 시간이 필요합니다."
                }
                val srt = format == ExportFormat.SRT
                val delimiter = if (srt) ',' else '.'
                (if (srt) "" else "WEBVTT\n\n") + content.sortedBy { it.startMs }.mapIndexed { index, cue ->
                    val start = requireNotNull(cue.startMs)
                    val end = requireNotNull(cue.endMs).coerceAtLeast(start + 1)
                    val contentLines = display(cue, false, speakers).lineSequence().filter(String::isNotBlank).joinToString("\n")
                    val safe = contentLines.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                    "${if (srt) "${index + 1}\n" else ""}${timestamp(start, delimiter)} --> ${timestamp(end, delimiter)}\n$safe"
                }.joinToString("\n\n") + "\n"
            }
        }
    }

    fun transcriptText(cues: List<Cue>): String = buildString {
        var previous: Cue? = null
        for (cue in transcriptCues(cues)) {
            previous?.let { append(if (it.startMs != null && cue.startMs != null) " " else "\n\n") }
            append(cue.text.trim())
            previous = cue
        }
    }

    fun transcriptBySpeaker(cues: List<Cue>): Map<String, String> = transcriptCues(cues)
        .groupBy { it.speaker.trim() }
        .mapValues { (_, lines) -> transcriptText(lines) }

    private fun transcriptCues(cues: List<Cue>) = cues.filter { !it.bookmark && it.text.isNotBlank() }

    private fun display(cue: Cue, time: Boolean, speakers: Boolean) = buildString {
        if (time && cue.startMs != null) append("[${clock(cue.startMs)}] ")
        if (speakers && cue.speaker.isNotBlank()) append(cue.speaker.replace('\n', ' ')).append("  ")
        append(cue.text.trim())
    }

    private fun parseTime(value: String): Long? {
        val parts = value.replace(',', '.').split(':', '.').map { it.toLongOrNull() ?: return null }
        val seconds = parts[parts.size - 2]
        val minutes = parts[parts.size - 3]
        val hours = if (parts.size == 4) parts[0] else 0
        if (seconds >= 60 || minutes >= 60 && parts.size == 4) return null
        return ((hours * 60 + minutes) * 60 + seconds) * 1_000 + parts.last()
    }

    private fun timestamp(ms: Long, decimal: Char) =
        String.format(Locale.ROOT, "%02d:%02d:%02d%c%03d", ms / 3_600_000, ms / 60_000 % 60, ms / 1_000 % 60, decimal, ms % 1_000)
}

enum class ExportFormat(val extension: String, val mime: String) {
    TXT("txt", "text/plain"), SRT("srt", "application/x-subrip"), VTT("vtt", "text/vtt"),
    MD("md", "text/markdown"), JSON("json", "application/json"),
}

fun clock(ms: Long): String {
    val seconds = ms.coerceAtLeast(0L) / 1_000
    return if (seconds < 3600) String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60)
    else String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
}

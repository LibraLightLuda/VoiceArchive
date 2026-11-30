@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package app.voicearchive

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class Edit(val before: List<Cue>, val after: List<Cue>)
private data class RecordView(val entry: Entry?, val cues: List<Cue>, val proposal: List<Cue>, val attached: List<Cue>)
private enum class TranscriptMode(val label: String) {
    TIMELINE("타임라인"), FULL("전문"), SPEAKERS("발화자별"),
}

@Composable
internal fun RecordScreen(
    app: ArchiveApplication, id: String, changes: Long, back: () -> Unit,
    message: (String) -> Unit, attach: () -> Unit, reconnect: () -> Unit,
    speechAllowed: Boolean, authorizeSpeech: (() -> Unit) -> Unit, resumeTranscription: () -> Unit,
    extract: (Set<Long>) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val evaluating by app.jobs.evaluating.collectAsState()
    val history = remember(id) { mutableStateListOf<Edit>() }
    val redo = remember(id) { mutableStateListOf<Edit>() }
    var view by remember(id) { mutableStateOf<RecordView?>(null) }
    var menu by remember { mutableStateOf(false) }
    var modal by rememberSaveable(id) { mutableStateOf<String?>(null) }
    var editing by remember(id) { mutableStateOf<Cue?>(null) }
    var tab by rememberSaveable(id) { mutableIntStateOf(0) }
    var mode by rememberSaveable(id) { mutableStateOf(TranscriptMode.TIMELINE) }
    var selected by remember(id) { mutableStateOf(setOf<Long>()) }
    var selecting by rememberSaveable(id) { mutableStateOf(false) }
    LaunchedEffect(id, changes) {
        app.ready.await()
        view = withContext(Dispatchers.IO) {
            RecordView(app.store.load(id), app.store.cues(id), app.store.cues(id, 1), app.store.cues(id, 2))
        }
    }
    val loaded = view
    val entry = loaded?.entry
    if (loaded == null) {
        Heading("기록", back)
        LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    if (entry == null) {
        Heading("기록", back)
        Hint("이 기록을 열 수 없습니다.")
        return
    }
    val cues = when (tab) { 1 -> loaded.proposal; 2 -> loaded.attached; else -> loaded.cues }
    val fullText = remember(cues) { Documents.transcriptText(cues) }
    val canEdit = entry.deletedAt == null && entry.status !in listOf(Status.RUNNING, Status.CAPTURING)
    val media = remember(entry.media, entry.status) { app.store.mediaUri(entry).takeUnless { entry.status == Status.CAPTURING } }
    val playback = rememberPlayer(media)

    fun clearSelection() {
        selecting = false
        selected = emptySet()
    }

    fun showVersion(version: Int) {
        if (tab == version) return
        clearSelection()
        tab = version
    }

    fun change(edit: Edit) {
        scope.launch {
            withContext(Dispatchers.IO) { app.store.restoreCues(id, edit.after) }
            history.add(edit)
            redo.clear()
        }
    }
    fun undo(reverse: Boolean) {
        val from = if (reverse) redo else history
        val to = if (reverse) history else redo
        val operation = from.removeLastOrNull() ?: return
        scope.launch {
            withContext(Dispatchers.IO) { app.store.restoreCues(id, if (reverse) operation.after else operation.before) }
            to.add(operation)
        }
    }

    Heading(entry.title, back) {
        if (entry.deletedAt == null) IconButton({
            scope.launch { withContext(Dispatchers.IO) { app.store.editEntry(entry.copy(favorite = !entry.favorite)) } }
        }) { Icon(if (entry.favorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder, "즐겨찾기") }
        if (canEdit) Box {
            IconButton({ menu = true }) { Icon(Icons.Default.MoreVert, "기록 작업") }
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem({ Text("제목 · 태그 · 메모") }, { menu = false; modal = "meta" })
                DropdownMenuItem({ Text("구간 선택") }, {
                    menu = false
                    mode = TranscriptMode.TIMELINE
                    selecting = !selecting
                    selected = emptySet()
                })
                DropdownMenuItem({ Text("검색 및 바꾸기") }, { menu = false; modal = "replace" })
                DropdownMenuItem({ Text("발화자 이름 바꾸기") }, { menu = false; modal = "speaker" })
                DropdownMenuItem({ Text("자막 비교본 가져오기") }, { menu = false; attach() })
                if (media != null) DropdownMenuItem({ Text("원음 다시 전사") }, {
                    menu = false
                    authorizeSpeech {
                        scope.launch {
                            try {
                                app.jobs.propose(entry)
                                showVersion(1)
                                message("재전사 결과를 열었습니다.")
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                message(error.message?.takeIf { error is SpeechFailure } ?: "파일을 다시 전사할 수 없습니다.")
                            }
                        }
                    }
                })
                DropdownMenuItem({ Text("휴지통으로 이동") }, { menu = false; modal = "trash" },
                    leadingIcon = { Icon(Icons.Default.Delete, null) })
            }
        }
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 15.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Text("${sourceName(entry.source)} · ${languageLabel(entry.language)} · ${dateLabel(entry.day)}",
            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (entry.engine.isNotBlank()) Text(entry.engine, style = MaterialTheme.typography.labelSmall)
        if (entry.tags.isNotBlank() || entry.collection.isNotBlank())
            Text(listOf(entry.collection, entry.tags).filter(String::isNotBlank).joinToString(" · "), style = MaterialTheme.typography.labelLarge)
        if (entry.memo.isNotBlank()) Text(entry.memo, style = MaterialTheme.typography.bodySmall, maxLines = 4)
        if (entry.url != null) TextButton({
            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(entry.url))) }
                .onFailure { message("원본 링크를 열 수 없습니다.") }
        }) { Text("원본 링크 열기") }
        if (entry.status != Status.DONE || entry.statusDetail.isNotBlank()) {
            Text(listOf(statusName(entry.status), entry.statusDetail).filter(String::isNotBlank).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall)
            if (entry.status == Status.RUNNING) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (entry.source in listOf(Source.FILE, Source.CALL_FILE) && canEdit) {
                val needsPermission = !speechAllowed && entry.status == Status.QUEUED
                val retryable =
                    entry.status in listOf(Status.FAILED, Status.PAUSED, Status.PARTIAL)
                if (needsPermission || retryable) {
                    Row {
                        TextButton(resumeTranscription) { Text(if (speechAllowed) "전사 재개" else "권한 허용 후 전사") }
                        if (retryable) TextButton(reconnect) { Text("원본 다시 선택") }
                    }
                }
            }
        }
        if (evaluating == id) {
            Text("원음 재전사 중", style = MaterialTheme.typography.labelMedium)
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        if (playback != null) PlayerPanel(playback)
        if (loaded.proposal.isNotEmpty() || loaded.attached.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(tab == 0, { showVersion(0) }, { Text("편집본") })
                if (loaded.proposal.isNotEmpty()) FilterChip(tab == 1, { showVersion(1) }, { Text("재전사") })
                if (loaded.attached.isNotEmpty()) FilterChip(tab == 2, { showVersion(2) }, { Text("가져온 자막") })
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (choice in TranscriptMode.entries) {
                FilterChip(mode == choice, {
                    if (mode != choice) clearSelection()
                    mode = choice
                }, { Text(choice.label) })
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Button({ copyTranscript(context, fullText, message) }, enabled = fullText.isNotBlank()) { Text("전문 복사") }
            OutlinedButton({ modal = "export" }, enabled = cues.any { !it.bookmark }) {
                Text(if (selected.isNotEmpty()) "선택 구간 내보내기" else "내보내기")
            }
            if (tab == 1 && canEdit) TextButton({ modal = "proposal" }) { Text("적용") }
            if (tab == 0 && canEdit) {
                TextButton({ undo(false) }, enabled = history.isNotEmpty()) { Text("되돌리기") }
                if (redo.isNotEmpty()) TextButton({ undo(true) }) { Text("다시 적용") }
            }
        }
        if (selecting) Text("${selected.size}개 선택", style = MaterialTheme.typography.labelMedium)
        if (canEdit && tab == 0 && selecting && selected.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                TextButton({ modal = "assignSpeaker" }) { Text("발화자 지정") }
                TextButton({ extract(selected) }) { Text("새 기록에 복사") }
            }
        }
        val hasContent = if (mode == TranscriptMode.TIMELINE) cues.isNotEmpty() else fullText.isNotBlank()
        if (!hasContent) Hint(if (entry.status == Status.CAPTURING) "확정한 발화가 이곳에 표시됩니다." else "저장된 자막이 없습니다.")
        val speakers = remember(cues, mode) {
            if (mode == TranscriptMode.SPEAKERS) Documents.transcriptBySpeaker(cues).entries.toList() else emptyList()
        }
        key(tab, mode) {
            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when (mode) {
                    TranscriptMode.FULL -> if (hasContent) item {
                        SelectionContainer {
                            Text(fullText, Modifier.fillMaxWidth().padding(vertical = 6.dp),
                                style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                    TranscriptMode.SPEAKERS -> {
                        if (hasContent && tab == 0 && canEdit) item {
                            TextButton({
                                mode = TranscriptMode.TIMELINE
                                clearSelection()
                                selecting = true
                                message("구간을 선택한 뒤 발화자 지정을 누르세요.")
                            }) { Text("구간에 발화자 지정") }
                        }
                        items(speakers, key = { it.key }) { (speaker, text) ->
                            Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(speaker.ifBlank { "발화자 미지정" }, Modifier.weight(1f),
                                        style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    TextButton({ copyTranscript(context, text, message) }) { Text("복사") }
                                }
                                SelectionContainer { Text(text, style = MaterialTheme.typography.bodyLarge) }
                            }
                        }
                    }
                    TranscriptMode.TIMELINE -> items(cues, key = Cue::key) { cue ->
                        val isCurrent = playback != null && cue.startMs != null && cue.endMs != null &&
                            playback.position in cue.startMs until cue.endMs
                        Card(colors = CardDefaults.cardColors(containerColor =
                            if (isCurrent) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer)) {
                            Column(Modifier.fillMaxWidth().padding(12.dp, 7.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (selecting && !cue.bookmark) Checkbox(cue.key in selected, {
                                        selected = if (it) selected + cue.key else selected - cue.key
                                    })
                                    val start = cue.startMs
                                    if (start != null) TextButton({
                                        playback?.playFrom(start)
                                    }, enabled = playback != null) { Text(clock(start)) }
                                    if (cue.speaker.isNotBlank()) Text(cue.speaker,
                                        style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Spacer(Modifier.weight(1f))
                                    if (start != null && cue.endMs != null && cue.endMs > start && playback != null)
                                        TextButton({ playback.playFrom(start, cue.endMs) }) { Text("반복") }
                                    if (tab == 0 && canEdit && !cue.bookmark) IconButton({ editing = cue }) {
                                        Icon(Icons.Default.Edit, "구간 편집")
                                    }
                                }
                                Text(cue.text, Modifier.padding(bottom = 7.dp), style = MaterialTheme.typography.bodyLarge)
                            }
                        }
                    }
                }
            }
        }
    }

    editing?.let { cue ->
        var words by rememberSaveable(cue.key) { mutableStateOf(cue.text) }
        var speaker by rememberSaveable(cue.key) { mutableStateOf(cue.speaker) }
        AlertDialog(onDismissRequest = { editing = null }, title = { Text("구간 편집") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(speaker, { speaker = it.take(100) }, label = { Text("발화자 이름") }, singleLine = true)
                    OutlinedTextField(words, { words = it.take(100_000) }, label = { Text("텍스트") }, minLines = 3, maxLines = 8)
                }
            }, confirmButton = {
                TextButton({
                    change(Edit(listOf(cue), listOf(cue.copy(text = words, speaker = speaker.trim(), edited = true))))
                    editing = null
                }) { Text("저장") }
            }, dismissButton = { TextButton({ editing = null }) { Text("취소") } })
    }
    when (modal) {
        "meta" -> MetadataDialog(entry, { modal = null }) { metadata ->
            scope.launch { withContext(Dispatchers.IO) { app.store.editEntry(metadata) }; modal = null }
        }
        "replace", "speaker" -> ReplaceDialog(modal == "speaker", { modal = null }) { from, to ->
            val before = if (modal == "speaker") loaded.cues.filter { !it.bookmark && it.speaker == from }
            else loaded.cues.filter { !it.bookmark && from in it.text }
            val after = before.map {
                if (modal == "speaker") it.copy(speaker = to, edited = true)
                else it.copy(text = it.text.replace(from, to), edited = true)
            }
            if (before.isNotEmpty()) change(Edit(before, after))
            message("${before.size}개 구간을 수정했습니다.")
            modal = null
        }
        "assignSpeaker" -> {
            val before = loaded.cues.filter { !it.bookmark && it.key in selected }
            var name by rememberSaveable { mutableStateOf("") }
            AlertDialog(onDismissRequest = { modal = null }, title = { Text("발화자 지정") },
                text = {
                    OutlinedTextField(name, { name = it.take(100) }, label = { Text("발화자 이름") }, singleLine = true,
                        supportingText = { Text("이름을 비우면 발화자 미지정으로 표시됩니다.") })
                },
                confirmButton = {
                    TextButton({
                        change(Edit(before, before.map { it.copy(speaker = name.trim(), edited = true) }))
                        modal = null
                        clearSelection()
                        mode = TranscriptMode.SPEAKERS
                    }, enabled = before.isNotEmpty()) { Text("저장") }
                }, dismissButton = { TextButton({ modal = null }) { Text("취소") } })
        }
        "proposal" -> AlertDialog(onDismissRequest = { modal = null }, title = { Text("재전사 문장 적용") },
            text = { Text("시간 범위가 일치하고 편집하지 않은 문장과 새 구간을 적용합니다. 수정한 텍스트와 화자명은 보존됩니다.") },
            confirmButton = {
                TextButton({
                    scope.launch {
                        val count = withContext(Dispatchers.IO) { app.store.applyProposal(id) }
                        message("${count}개 구간을 적용했습니다.")
                        modal = null
                        showVersion(0)
                    }
                }) { Text("적용") }
            }, dismissButton = { TextButton({ modal = null }) { Text("취소") } })
        "trash" -> AlertDialog(onDismissRequest = { modal = null }, title = { Text("휴지통으로 이동할까요?") },
            text = { Text("휴지통에서 이 기록을 다시 복구할 수 있습니다.") },
            confirmButton = {
                TextButton({
                    scope.launch { withContext(Dispatchers.IO) { app.store.moveToTrash(id, true) }; back() }
                }) { Text("이동") }
            }, dismissButton = { TextButton({ modal = null }) { Text("취소") } })
        "export" -> ExportDialog(entry, cues.filter { selected.isEmpty() || it.key in selected }, { modal = null }, message)
    }
}

private fun copyTranscript(context: Context, text: String, message: (String) -> Unit) {
    val copied = runCatching {
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("소리책", text))
    }.isSuccess
    message(if (copied) "텍스트를 복사했습니다." else "클립보드에 복사할 수 없습니다. 내보내기에서 TXT로 저장하세요.")
}

@Composable
private fun MetadataDialog(entry: Entry, close: () -> Unit, save: (Entry) -> Unit) {
    var name by rememberSaveable(entry.id) { mutableStateOf(entry.title) }
    var tags by rememberSaveable(entry.id) { mutableStateOf(entry.tags) }
    var memo by rememberSaveable(entry.id) { mutableStateOf(entry.memo) }
    var collection by rememberSaveable(entry.id) { mutableStateOf(entry.collection) }
    AlertDialog(onDismissRequest = close, title = { Text("기록 정보") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(name, { name = it.take(180) }, label = { Text("제목") }, singleLine = true)
            OutlinedTextField(tags, { tags = it.take(500) }, label = { Text("태그 · 쉼표로 구분") })
            OutlinedTextField(collection, { collection = it.take(100) }, label = { Text("컬렉션") }, singleLine = true)
            OutlinedTextField(memo, { memo = it.take(10_000) }, label = { Text("메모") }, maxLines = 5)
        }
    }, dismissButton = { TextButton(close) { Text("취소") } }, confirmButton = {
        TextButton({ save(entry.copy(title = name, tags = tags, collection = collection, memo = memo)) }) { Text("저장") }
    })
}

@Composable
private fun ReplaceDialog(speaker: Boolean, close: () -> Unit, apply: (String, String) -> Unit) {
    var old by rememberSaveable { mutableStateOf("") }
    var new by rememberSaveable { mutableStateOf("") }
    AlertDialog(onDismissRequest = close, title = { Text(if (speaker) "화자 이름 변경" else "검색 및 바꾸기") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(old, { old = it.take(500) }, label = { Text(if (speaker) "기존 이름" else "검색할 내용") })
                OutlinedTextField(new, { new = it.take(500) }, label = { Text(if (speaker) "새 이름" else "바꿀 내용") })
            }
        }, dismissButton = { TextButton(close) { Text("취소") } },
        confirmButton = { TextButton({ apply(old, new) }, enabled = old.isNotBlank() && (!speaker || new.isNotBlank())) { Text("바꾸기") } })
}

private class Playing(val player: ExoPlayer) {
    var position by mutableLongStateOf(0)
    var maximum by mutableLongStateOf(0)
    var playing by mutableStateOf(false)
    var error by mutableStateOf(false)
    private var loopStart = 0L
    private var loopEnd: Long? = null

    fun playFrom(start: Long, end: Long? = null) {
        loopStart = start
        loopEnd = end
        player.seekTo(start)
        position = start
        player.play()
    }

    fun tick() {
        maximum = player.duration.coerceAtLeast(0)
        position = player.currentPosition
        val end = loopEnd
        if (end != null && player.playWhenReady && position >= end) {
            player.seekTo(loopStart)
            position = loopStart
        }
    }

    fun toggle() {
        if (player.isPlaying) { loopEnd = null; player.pause() }
        else player.play()
    }
}

@Composable
private fun rememberPlayer(uri: Uri?): Playing? {
    val context = LocalContext.current
    var playback by remember(uri) { mutableStateOf<Playing?>(null) }
    if (uri != null) {
        DisposableEffect(uri) {
            val backend = ExoPlayer.Builder(context).build()
            val state = Playing(backend)
            backend.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) { state.playing = isPlaying }
                override fun onPlaybackStateChanged(playbackState: Int) { state.tick() }
                override fun onPlayerError(error: PlaybackException) { state.error = true }
            })
            backend.setMediaItem(MediaItem.fromUri(uri))
            backend.prepare()
            playback = state
            onDispose { backend.release(); playback = null }
        }
        LaunchedEffect(playback) {
            val current = playback ?: return@LaunchedEffect
            while (true) {
                delay(if (current.playing) 130 else 350)
                current.tick()
            }
        }
    }
    return playback
}

@Composable
private fun PlayerPanel(playback: Playing) {
    if (playback.error) {
        Hint("원본 파일을 재생할 수 없습니다. 파일의 접근 권한과 형식을 확인하세요.")
        return
    }
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button({ playback.toggle() }) { Text(if (playback.playing) "일시정지" else "재생") }
            Spacer(Modifier.width(10.dp))
            Text("${clock(playback.position)} / ${clock(playback.maximum)}", style = MaterialTheme.typography.labelLarge)
        }
        if (playback.maximum > 0) {
            var position by remember { mutableStateOf<Float?>(null) }
            Slider((position ?: playback.position.toFloat()).coerceIn(0f, playback.maximum.toFloat()),
                { position = it }, valueRange = 0f..playback.maximum.toFloat(), onValueChangeFinished = {
                    position?.let { playback.player.seekTo(it.toLong()) }
                    position = null
                })
        }
    }
}

private val promptTemplates = listOf("없음", "요약", "번역", "회의록", "팩트체크", "핵심 발언")

@Composable
private fun ExportDialog(entry: Entry, cues: List<Cue>, close: () -> Unit, message: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var format by rememberSaveable { mutableStateOf(ExportFormat.TXT) }
    var time by rememberSaveable { mutableStateOf(true) }
    var speaker by rememberSaveable { mutableStateOf(true) }
    var prompt by rememberSaveable { mutableStateOf("없음") }
    var templateMenu by remember { mutableStateOf(false) }
    val canTimed = cues.filterNot(Cue::bookmark).all { it.startMs != null && it.endMs != null }
    val output = remember(entry, cues, format, time, speaker) {
        runCatching { Documents.render(entry, cues, format, time, speaker) }.getOrDefault("")
    }
    val chooser = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uri = result.data?.data
        if (result.resultCode == android.app.Activity.RESULT_OK && uri != null) {
            scope.launch {
                val written = withContext(Dispatchers.IO) {
                    runCatching { requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).bufferedWriter().use { it.write(output) } }.isSuccess
                }
                message(if (written) "파일을 저장했습니다." else "파일을 저장하지 못했습니다.")
            }
        }
    }
    fun shareText(): String {
        val text = Documents.render(entry, cues, ExportFormat.TXT, time, speaker)
        val instruction = when (prompt) {
            "요약" -> "아래 발언을 요약하고 핵심 내용을 정리해줘."
            "번역" -> "아래 전사 텍스트를 영어로 번역하고 시간과 화자 표기를 유지해줘."
            "회의록" -> "아래 기록에서 회의록, 결정 사항, 후속 작업을 정리해줘."
            "팩트체크" -> "검증할 수 있는 주장과 발언 시간을 추출하고 확인이 필요한 내용을 구분해줘."
            "핵심 발언" -> "핵심 발언을 원문에서 찾아 발언 시간과 함께 정리해줘."
            else -> ""
        }
        return if (instruction.isEmpty()) text else "$instruction\n\n$text"
    }
    AlertDialog(onDismissRequest = close, title = { Text("텍스트 내보내기") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                for (kind in ExportFormat.entries.take(3)) {
                    val enabled = kind == ExportFormat.TXT || canTimed
                    FilterChip(format == kind, { format = kind }, { Text(kind.name) }, enabled = enabled)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                for (kind in ExportFormat.entries.drop(3)) FilterChip(format == kind, { format = kind }, { Text(kind.name) })
            }
            if (!canTimed) Text("시간이 없는 구간은 TXT, Markdown, JSON으로 저장할 수 있습니다.")
            Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(time, { time = it }); Text("텍스트에 시간 포함") }
            Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(speaker, { speaker = it }); Text("화자 이름 포함") }
            Text(output.take(420), style = MaterialTheme.typography.bodySmall)
            Box {
                TextButton({ templateMenu = true }) { Text("AI 공유 템플릿 · $prompt") }
                DropdownMenu(templateMenu, { templateMenu = false }) {
                    promptTemplates.forEach { option ->
                        DropdownMenuItem({ Text(option) }, { prompt = option; templateMenu = false })
                    }
                }
            }
            if (prompt != "없음") Text(shareText().take(300), style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton({
                    val text = shareText()
                    if (text.toByteArray().size > 220_000) message("텍스트가 깁니다. 파일로 저장하세요.")
                    else copyTranscript(context, text, message)
                }) { Text("복사") }
                TextButton({
                    val text = shareText()
                    if (text.toByteArray().size > 220_000) message("텍스트가 깁니다. 파일로 저장하세요.")
                    else context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                        .putExtra(Intent.EXTRA_TEXT, text), "텍스트 공유"))
                }) { Text("다른 앱에 공유") }
            }
        }
    }, confirmButton = {
        TextButton({
            val name = entry.title.replace(Regex("[/\\\\\\p{Cntrl}]"), "_").take(120)
            chooser.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).setType(format.mime)
                .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_TITLE, "$name.${format.extension}"))
        }, enabled = output.isNotBlank()) { Text("파일 저장") }
    }, dismissButton = { TextButton(close) { Text("닫기") } })
}

@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package app.voicearchive

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneOffset

@Composable
internal fun RecordList(
    records: List<ArchiveItem>, query: String, search: (String) -> Unit,
    favorites: Boolean, toggleFavorites: () -> Unit, day: String?, setDay: (String?) -> Unit,
    collection: String?, setCollection: (String?) -> Unit, trash: () -> Unit, open: (String) -> Unit,
    merge: (List<String>) -> Unit,
) {
    var showCalendar by rememberSaveable { mutableStateOf(false) }
    var showCollections by rememberSaveable { mutableStateOf(false) }
    var collectionName by rememberSaveable { mutableStateOf("") }
    var selecting by rememberSaveable { mutableStateOf(false) }
    var selected by remember { mutableStateOf(setOf<String>()) }
    var confirmMerge by remember { mutableStateOf(false) }
    Heading("기록", actions = {
        TextButton({ selecting = !selecting; selected = emptySet() }) { Text(if (selecting) "선택 종료" else "선택") }
        TextButton(trash) { Text("휴지통") }
    })
    Column(Modifier.fillMaxSize().padding(horizontal = 18.dp)) {
        OutlinedTextField(query, search, Modifier.fillMaxWidth(), label = { Text("제목, 본문, 태그 검색") }, singleLine = true)
        Row(horizontalArrangement = Arrangement.spacedBy(7.dp), modifier = Modifier.padding(vertical = 5.dp)) {
            FilterChip(favorites, toggleFavorites, { Text("즐겨찾기") })
            FilterChip(day != null, { showCalendar = true }, { Text(if (day == null) "날짜" else dateLabel(day)) })
            FilterChip(collection != null, { showCollections = true }, { Text(collection ?: "컬렉션", maxLines = 1) })
        }
        if (records.isEmpty()) Hint(if (query.isBlank() && !favorites && day == null && collection == null)
            "녹음하거나 파일을 가져오면 이곳에 날짜별로 표시됩니다." else "조건과 일치하는 기록이 없습니다.")
        if (selecting) TextButton({ confirmMerge = true }, enabled = selected.size >= 2) {
            Text("선택한 기록의 텍스트 병합 (${selected.size})")
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 20.dp)) {
            for ((date, group) in records.groupBy { it.entry.day }) {
                item("date-$date") {
                    Text(dateLabel(date), Modifier.padding(top = 8.dp), style = MaterialTheme.typography.titleMedium)
                }
                items(group, key = { it.entry.id }) { record ->
                    val id = record.entry.id
                    fun toggle() { selected = if (id in selected) selected - id else selected + id }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (selecting) Checkbox(id in selected, { toggle() },
                            enabled = record.entry.status !in setOf(Status.RUNNING, Status.CAPTURING))
                        Box(Modifier.weight(1f)) { EntryCard(record) {
                            if (selecting) {
                                if (record.entry.status !in setOf(Status.RUNNING, Status.CAPTURING)) toggle()
                            } else open(id)
                        } }
                    }
                }
            }
        }
    }
    if (confirmMerge) AlertDialog(onDismissRequest = { confirmMerge = false }, title = { Text("텍스트를 새 기록으로 병합") },
        text = { Text("선택 순서대로 전사 텍스트를 복사합니다. 원음 재생은 각각의 원본 기록에서 할 수 있습니다.") },
        confirmButton = { TextButton({
            merge(selected.toList()); confirmMerge = false; selecting = false; selected = emptySet()
        }) { Text("병합") } },
        dismissButton = { TextButton({ confirmMerge = false }) { Text("취소") } })
    if (showCalendar) {
        val state = rememberDatePickerState()
        DatePickerDialog(onDismissRequest = { showCalendar = false }, confirmButton = {
            TextButton({
                setDay(state.selectedDateMillis?.let { Instant.ofEpochMilli(it).atOffset(ZoneOffset.UTC).toLocalDate().toString() })
                showCalendar = false
            }) { Text("적용") }
        }, dismissButton = {
            TextButton({ setDay(null); showCalendar = false }) { Text("전체 날짜") }
        }) { DatePicker(state, showModeToggle = true) }
    }
    if (showCollections) AlertDialog(onDismissRequest = { showCollections = false }, title = { Text("컬렉션 검색") },
        text = {
            OutlinedTextField(collectionName, { collectionName = it.take(100) }, singleLine = true,
                label = { Text("컬렉션 이름") })
        }, confirmButton = {
            TextButton({ setCollection(collectionName.trim().ifBlank { null }); showCollections = false }) { Text("적용") }
        }, dismissButton = {
            TextButton({ setCollection(null); showCollections = false }) { Text("모두 보기") }
        })
}

@Composable
internal fun QueueScreen(records: List<ArchiveItem>, speechAllowed: Boolean, back: () -> Unit, open: (String) -> Unit, action: (String, Boolean) -> Unit) {
    Heading("작업 대기열", back)
    val queue = records.filter {
        it.entry.source in listOf(Source.FILE, Source.CALL_FILE) && it.entry.status != Status.DONE
    }
    LazyColumn(contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Hint("앱을 사용하는 동안 파일을 처리합니다. 마지막으로 확정한 구간에서 다시 시작할 수 있습니다.") }
        if (queue.isEmpty()) item { Hint("진행 중인 파일이 없습니다.") }
        items(queue, key = { it.entry.id }) { row ->
            val entry = row.entry
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
                Column(Modifier.fillMaxWidth().padding(15.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(entry.title, style = MaterialTheme.typography.titleMedium)
                    Text(statusName(entry.status), style = MaterialTheme.typography.labelLarge)
                    if (entry.durationMs > 0) {
                        LinearProgressIndicator(progress = { (entry.processedMs.toFloat() / entry.durationMs).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth())
                        Text("${clock(entry.processedMs)} / ${clock(entry.durationMs)}", style = MaterialTheme.typography.labelMedium)
                    } else if (entry.status == Status.RUNNING) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (entry.statusDetail.isNotBlank()) Text(entry.statusDetail)
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        TextButton({ open(entry.id) }) { Text("상세") }
                        val needsPermission = !speechAllowed && entry.status != Status.RUNNING
                        val resume = needsPermission || entry.status in listOf(Status.PAUSED, Status.FAILED, Status.PARTIAL)
                        TextButton({ action(entry.id, resume) }) {
                            Text(if (needsPermission) "권한 허용 후 전사" else if (resume) "다시 시도" else "일시정지")
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ImportScreen(
    language: String, selectLanguage: (String) -> Unit,
    text: String, update: (String) -> Unit, back: () -> Unit, open: (SourceLink) -> Unit, save: (SourceLink) -> Unit,
    files: () -> Unit, gallery: () -> Unit, call: () -> Unit, download: (SourceLink) -> Unit,
    downloadProgress: Pair<Long, Long?>?, cancel: () -> Unit,
) {
    val parsed = remember(text) { runCatching { parseLink(text) }.getOrNull() }
    Heading("가져오기", back)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("전사 언어", style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            languageOptions().forEach { (tag, name) -> FilterChip(language == tag, { selectLanguage(tag) }, { Text(name) }) }
        }
        Text("기기에서 가져오기", style = MaterialTheme.typography.titleLarge)
        Button(files, Modifier.fillMaxWidth()) { Text("다운로드 · 파일 선택") }
        OutlinedButton(gallery, Modifier.fillMaxWidth()) { Text("갤러리 동영상 선택") }
        OutlinedButton(call, Modifier.fillMaxWidth()) { Text("통화 녹음 파일 선택") }
        Hint("영상과 음성은 재생 없이 전사합니다. 계속 읽을 수 없는 원본은 앱에 복사합니다.")
        HorizontalDivider()
        Text("링크에서 가져오기", style = MaterialTheme.typography.titleLarge)
        OutlinedTextField(text, { update(it.take(4_096)) }, Modifier.fillMaxWidth(), label = { Text("HTTPS 주소 붙여넣기") },
            minLines = 2, maxLines = 4, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            isError = text.isNotBlank() && parsed == null)
        if (text.isNotBlank() && parsed == null) Hint("공개 HTTPS 링크의 주소를 확인하세요.")
        if (parsed != null) {
            Text(parsed.platform, style = MaterialTheme.typography.titleLarge)
            Text(parsed.saved, style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button({ open(parsed) }) { Text("원본 열기") }
                OutlinedButton({ save(parsed) }) { Text("출처 저장") }
            }
            if (parsed.platform !in setOf("YouTube", "Instagram")) {
                OutlinedButton({ download(parsed) }, Modifier.fillMaxWidth(), enabled = downloadProgress == null) {
                    Text("직접 미디어·팟캐스트 가져오기")
                }
            }
        }
        if (downloadProgress != null) {
            val (bytes, total) = downloadProgress
            if (total != null && total > 0) LinearProgressIndicator(progress = { (bytes.toFloat() / total).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth())
            else LinearProgressIndicator(Modifier.fillMaxWidth())
            Text("받은 용량 · ${bytes / (1024 * 1024)} MB", style = MaterialTheme.typography.labelMedium)
            TextButton(cancel) { Text("다운로드 취소") }
        }
        if (parsed?.platform in setOf("YouTube", "Instagram")) {
            Hint("원본 열기와 출처 저장을 지원합니다. 전사할 수 있는 영상이 기기에 있으면 위에서 선택하세요.")
        }
    }
}

@Composable
internal fun TrashScreen(records: List<ArchiveItem>, back: () -> Unit, action: (String, Boolean) -> Unit, open: (String) -> Unit) {
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    Heading("휴지통", back)
    LazyColumn(contentPadding = PaddingValues(18.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
        if (records.isEmpty()) item { Hint("휴지통이 비어 있습니다.") }
        items(records, key = { it.entry.id }) { record ->
            EntryCard(record) { open(record.entry.id) }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TextButton({ action(record.entry.id, false) }) { Text("복구") }
                TextButton({ selected = record.entry.id }) { Text("앱에서 완전 삭제") }
            }
        }
    }
    selected?.let { id ->
        AlertDialog(onDismissRequest = { selected = null }, title = { Text("기록을 완전히 삭제할까요?") },
            text = { Text("이 앱의 기록과 참조되지 않는 앱 내부 원음이 삭제됩니다. 외부 원본과 내보낸 사본은 각 위치에서 관리하세요.") },
            confirmButton = { TextButton({ action(id, true); selected = null }) { Text("삭제") } },
            dismissButton = { TextButton({ selected = null }) { Text("취소") } })
    }
}

@Composable
internal fun SettingsScreen(
    lang: String, model: ModelState?, select: (String) -> Unit, check: () -> Unit, download: () -> Unit,
    trash: () -> Unit, app: ArchiveApplication, message: (String) -> Unit,
    grantSpeech: () -> Unit, deviceLock: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var backupMode by rememberSaveable { mutableStateOf<String?>(null) }
    var password by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    fun backup(uri: Uri, exporting: Boolean) {
        val secret = password.toCharArray()
        password = ""
        scope.launch {
            working = true
            try {
                val count = if (exporting) Backup(app).export(uri, secret) else Backup(app).restore(uri, secret)
                message(if (exporting) "${count}개 기록을 백업했습니다." else "${count}개 기록을 복원했습니다.")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (ex: Exception) {
                message(ex.message?.takeIf { ex is IllegalArgumentException } ?: "백업 파일을 처리할 수 없습니다.")
            } finally {
                secret.fill('\u0000')
                working = false
            }
        }
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) {
        if (it != null) backup(it, true) else password = ""
    }
    val restore = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        if (it != null) backup(it, false) else password = ""
    }
    Heading("설정")
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(15.dp)) {
        Text("음성 인식", style = MaterialTheme.typography.titleLarge)
        Text("Android 온디바이스 엔진을 사용합니다. 설치된 언어와 PCM 입력 지원은 기기별로 달라질 수 있습니다.")
        Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            languageOptions().forEach { (tag, name) -> FilterChip(lang == tag, { select(tag) }, { Text(name) }) }
        }
        Text(when (model) {
            ModelState.READY -> "${languageLabel(lang)} 언어팩 설치됨"
            ModelState.DOWNLOAD -> "${languageLabel(lang)} 언어팩 설치 가능"
            ModelState.PENDING -> "Android에서 언어팩 설치 대기 중"
            ModelState.UNVERIFIED -> "언어팩 지원 상태를 확인하지 못했습니다."
            ModelState.UNAVAILABLE -> "이 기기에서 이 언어의 전사 기능을 사용할 수 없습니다."
            null -> "모델 지원 확인 중"
        }, style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(check) { Text("다시 확인") }
            if (model == ModelState.DOWNLOAD || model == ModelState.UNVERIFIED) Button(download) { Text("언어팩 설치 요청") }
        }
        OutlinedButton(grantSpeech, Modifier.fillMaxWidth()) { Text("기기 음성 엔진 권한 허용") }
        HorizontalDivider()
        Text("기록과 개인정보", style = MaterialTheme.typography.titleLarge)
        Text("기록은 기기에 저장됩니다. 원음 보관은 녹음 시작 시 선택하고, 외부 서비스로 보낼 내용은 내보내기에서 확인할 수 있습니다.")
        OutlinedButton(trash, Modifier.fillMaxWidth()) { Text("휴지통") }
        OutlinedButton(deviceLock, Modifier.fillMaxWidth()) { Text("앱 잠금 켜기 또는 끄기") }
        OutlinedButton({ backupMode = "export" }, Modifier.fillMaxWidth(), enabled = !working) { Text("암호화된 텍스트 백업 저장") }
        OutlinedButton({ backupMode = "restore" }, Modifier.fillMaxWidth(), enabled = !working) { Text("백업에서 기록 복원") }
        if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (app.githubUpdatesEnabled) GitHubUpdateSection(app, message)
    }
    backupMode?.let { mode ->
        val saving = mode == "export"
        AlertDialog(onDismissRequest = { backupMode = null; password = "" },
            title = { Text(if (saving) "백업 비밀번호" else "백업 잠금 해제") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (saving) "텍스트, 제목과 태그를 백업합니다. 원음과 외부 파일 권한은 별도로 보관하세요."
                    else "백업 내용을 새 기록으로 복원합니다.")
                    OutlinedTextField(password, { password = it.take(256) }, label = { Text("비밀번호 · 8자 이상") },
                        singleLine = true, visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                }
            }, confirmButton = {
                TextButton({
                    backupMode = null
                    if (saving) export.launch("소리책.va1") else restore.launch(arrayOf("application/octet-stream", "*/*"))
                }, enabled = password.length >= 8) { Text("계속") }
            }, dismissButton = { TextButton({ backupMode = null; password = "" }) { Text("취소") } })
    }
}

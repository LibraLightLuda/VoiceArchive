@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package app.voicearchive

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val light = lightColorScheme(
    primary = Color(0xFF28493A), onPrimary = Color.White, primaryContainer = Color(0xFFDCE9CE),
    onPrimaryContainer = Color(0xFF162F23), secondary = Color(0xFF4E6548),
    secondaryContainer = Color(0xFFECF1D8), onSecondaryContainer = Color(0xFF293A25),
    tertiary = Color(0xFF735737), background = Color(0xFFF7F7F0), surface = Color(0xFFFAFAF4),
    surfaceContainer = Color(0xFFEEF0E8), surfaceVariant = Color(0xFFE7EBDF), onSurface = Color(0xFF1B2921),
    onSurfaceVariant = Color(0xFF4D5C50), outline = Color(0xFF6E7B70),
)
private val dark = darkColorScheme(
    primary = Color(0xFFBAE3BE), onPrimary = Color(0xFF163727), primaryContainer = Color(0xFF294C3A),
    onPrimaryContainer = Color(0xFFD5F5D5), secondary = Color(0xFFD0DFAA),
    secondaryContainer = Color(0xFF364528), onSecondaryContainer = Color(0xFFD4E4BE),
    tertiary = Color(0xFFEBC097), background = Color(0xFF151C17), surface = Color(0xFF172018),
    surfaceContainer = Color(0xFF212D24), surfaceVariant = Color(0xFF303D33), onSurface = Color(0xFFE7EEE4),
    onSurfaceVariant = Color(0xFFBDC9BA),
)
private val date = DateTimeFormatter.ofPattern("M월 d일 EEEE", Locale.KOREAN)
private val hour = DateTimeFormatter.ofPattern("HH:mm")
private val speechLanguages = linkedMapOf("ko-KR" to "한국어", "en-US" to "English", "ja-JP" to "日本語")
private val fileTypes = arrayOf("audio/*", "video/*", "text/plain", "text/vtt", "application/x-subrip", "application/octet-stream")

@Composable
fun ArchiveTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) dark else light,
        typography = Typography(
            headlineLarge = Typography().headlineLarge.copy(fontWeight = FontWeight.Bold, letterSpacing = (-1).sp),
            headlineMedium = Typography().headlineMedium.copy(fontWeight = FontWeight.Bold, letterSpacing = (-0.7).sp),
            titleLarge = Typography().titleLarge.copy(fontWeight = FontWeight.SemiBold),
            titleMedium = Typography().titleMedium.copy(fontWeight = FontWeight.SemiBold),
        ),
        content = content,
    )
}

@Composable
fun ArchiveScreen(activity: MainActivity, app: ArchiveApplication) {
    val scope = rememberCoroutineScope()
    val inputs = remember(app) { Inputs(app) }
    val linkMedia = remember(app) { LinkMedia(app) }
    val snack = remember { SnackbarHostState() }
    val changes by app.store.changes.collectAsStateWithLifecycle()
    val live by app.capture.collectAsStateWithLifecycle()
    val shared by activity.pendingShare.collectAsStateWithLifecycle()
    val message by activity.actionMessage.collectAsStateWithLifecycle()
    var route by rememberSaveable { mutableStateOf("home") }
    var detail by rememberSaveable { mutableStateOf<String?>(null) }
    if (app.githubUpdatesEnabled) AnnounceGitHubUpdate(app) { version ->
        if (snack.showSnackbar("새 버전 ${version}을 받을 수 있습니다.", actionLabel = "설정") == SnackbarResult.ActionPerformed) {
            detail = null
            route = "settings"
        }
    }
    var query by rememberSaveable { mutableStateOf("") }
    var favorites by rememberSaveable { mutableStateOf(false) }
    var day by rememberSaveable { mutableStateOf<String?>(null) }
    var collection by rememberSaveable { mutableStateOf<String?>(null) }
    var lang by rememberSaveable { mutableStateOf(app.preferences.getString("language", "ko-KR") ?: "ko-KR") }
    var model by remember { mutableStateOf<ModelState?>(null) }
    var captureFrom by rememberSaveable { mutableStateOf<Source?>(null) }
    var importKind by rememberSaveable { mutableStateOf(Source.FILE) }
    var importMethod by rememberSaveable { mutableStateOf<String?>(null) }
    var sharedCopy by rememberSaveable { mutableStateOf(false) }
    var linkText by rememberSaveable { mutableStateOf("") }
    var attachingTo by rememberSaveable { mutableStateOf<String?>(null) }
    var reconnectTo by rememberSaveable { mutableStateOf<String?>(null) }
    var busyImport by remember { mutableStateOf(false) }
    fun copyText(ids: List<String>, selected: Set<Long>? = null) {
        scope.launch {
            try {
                val created = withContext(Dispatchers.IO) { app.store.copyText(ids, selected) }
                route = "records"
                detail = created
            } catch (error: IllegalArgumentException) {
                snack.showSnackbar(error.message ?: "복사할 텍스트를 선택하세요.")
            }
        }
    }
    var pendingLink by remember { mutableStateOf<Pair<SourceLink, String?>?>(null) }
    var linkJob by remember { mutableStateOf<Job?>(null) }
    var linkProgress by remember { mutableStateOf<Pair<Long, Long?>?>(null) }
    var episodes by remember { mutableStateOf(emptyList<Episode>()) }

    fun goTo(id: String) { route = "records"; detail = id }
    fun show(text: String) { scope.launch { snack.showSnackbar(text) } }
    fun reloadModels() {
        model = null
        scope.launch { model = runCatching { app.speech.check(lang) }.getOrDefault(ModelState.UNAVAILABLE) }
    }
    fun importUris(uris: List<Uri>, allowCopy: Boolean = false, kind: Source = importKind) {
        if (uris.isEmpty()) return
        val attach = attachingTo
        val reconnect = reconnectTo
        attachingTo = null
        reconnectTo = null
        scope.launch {
            busyImport = true
            var latest: String? = null
            var failures = 0
            var reason = ""
            try {
                for (uri in uris) {
                    try {
                        if (reconnect != null) {
                            inputs.reconnect(reconnect, uri)
                            latest = reconnect
                        } else latest = inputs.import(uri, lang, kind, allowCopy, attach)
                    } catch (stopped: CancellationException) {
                        throw stopped
                    } catch (error: Exception) {
                        failures++
                        reason = error.message?.takeIf { error is IllegalArgumentException || error is SpeechFailure }
                            ?: "파일의 형식 또는 접근 권한을 확인하세요."
                    }
                }
                if (latest != null) {
                    if (uris.size == 1) goTo(latest) else { route = "queue"; detail = null }
                }
                if (failures > 0) show(if (failures == 1) reason else "${failures}개 가져오기 실패 · $reason")
            } finally {
                busyImport = false
            }
        }
    }
    fun downloadLink(link: SourceLink, title: String?) {
        if (linkJob?.isActive == true) return
        linkProgress = 0L to null
        linkJob = scope.launch {
            try {
                when (val result = linkMedia.import(link, lang, title) { read, total ->
                    linkProgress = read to total
                }) {
                    is LinkImport.Downloaded -> goTo(result.id)
                    is LinkImport.Feed -> episodes = result.episodes
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                show(error.message?.takeIf { error is IllegalArgumentException }
                    ?: "웹 파일을 가져올 수 없습니다. 링크나 네트워크 상태를 확인하세요.")
            } finally {
                linkProgress = null
            }
        }
    }

    val documentPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) { attachingTo = null; reconnectTo = null }
        importUris(uris)
    }
    val singlePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) { attachingTo = null; reconnectTo = null }
        else importUris(listOf(uri))
    }
    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(50)) { uris ->
        importUris(uris, allowCopy = true)
    }

    LaunchedEffect(lang) {
        model = null
        model = runCatching { app.speech.check(lang) }.getOrDefault(ModelState.UNAVAILABLE)
    }
    LaunchedEffect(message) {
        if (message.isNotBlank()) { show(message); activity.actionMessage.value = "" }
    }
    LaunchedEffect(live.id, live.problem) {
        if (live.id == null && live.problem.isNotBlank()) show(live.problem)
    }

    val activeSearch = route == "records" && detail == null
    var records by remember { mutableStateOf(emptyList<ArchiveItem>()) }
    LaunchedEffect(changes, query, favorites, route, day, collection) {
        if (activeSearch && query.isNotBlank()) delay(160)
        app.ready.await()
        records = withContext(Dispatchers.IO) {
            app.store.list(if (activeSearch) query else "", route == "trash", activeSearch && favorites,
                day.takeIf { activeSearch }, collection.takeIf { activeSearch })
        }
    }

    BackHandler(detail != null || route !in listOf("home", "records", "settings")) {
        if (detail != null) detail = null else route = if (route == "trash") "records" else "home"
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snack) },
        bottomBar = {
            if (detail == null && route in listOf("home", "records", "settings")) {
                NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
                    NavigationBarItem(route == "home", { route = "home" }, { Icon(Icons.Default.Home, null) }, label = { Text("홈") })
                    NavigationBarItem(route == "records", { route = "records" }, { Icon(Icons.AutoMirrored.Filled.List, null) }, label = { Text("기록") })
                    NavigationBarItem(route == "settings", { route = "settings" }, { Icon(Icons.Default.Settings, null) }, label = { Text("설정") })
                }
            }
        },
    ) { insets ->
        Box(Modifier.fillMaxSize().padding(insets), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 850.dp).fillMaxWidth().fillMaxHeight()) {
                AnimatedVisibility(busyImport) { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                val recordId = detail
                if (recordId != null) {
                    RecordScreen(
                        app, recordId, changes, { detail = null }, ::show,
                        attach = { attachingTo = recordId; singlePicker.launch(fileTypes) },
                        reconnect = { reconnectTo = recordId; singlePicker.launch(arrayOf("audio/*", "video/*")) },
                        extract = { selected -> copyText(listOf(recordId), selected) },
                    )
                } else when (route) {
                    "home" -> Home(
                        records, live, model, { captureFrom = Source.MIC },
                        { importMethod = "일반 파일" }, { route = "link" }, { captureFrom = Source.PLAYBACK },
                        { route = "queue" }, { route = "settings" }, ::goTo,
                        { activity.command(it) },
                    )
                    "records" -> RecordList(records, query, { query = it }, favorites, { favorites = !favorites },
                        day, { day = it }, collection, { collection = it }, { route = "trash" }, ::goTo,
                        { ids -> copyText(ids) })
                    "queue" -> QueueScreen(records, { route = "home" }, ::goTo, { id, resume ->
                        scope.launch {
                            if (resume) {
                                withContext(Dispatchers.IO) { app.store.enqueue(id) }
                                app.jobs.kick()
                            } else app.jobs.pause(id)
                        }
                    })
                    "link" -> LinkScreen(linkText, { linkText = it }, { route = "home" }, { link ->
                        runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link.original))) }
                            .onFailure { show("이 링크를 열 수 있는 앱이 없습니다.") }
                    }, { link ->
                        scope.launch {
                            val id = ArchiveStore.id()
                            withContext(Dispatchers.IO) { app.store.create(Entry(id, "${link.platform} 링크", Source.LINK, lang, url = link.saved)) }
                            linkText = ""
                            goTo(id)
                        }
                    }, { importMethod = "일반 파일" }, { captureFrom = Source.PLAYBACK },
                        { pendingLink = it to null }, linkProgress, { linkJob?.cancel() })
                    "trash" -> TrashScreen(records, { route = "records" }, { id, erase ->
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                if (erase) app.store.deletePermanently(id) else app.store.moveToTrash(id, false)
                            }
                            show(if (erase) "앱에서 기록을 삭제했습니다." else "기록을 복구했습니다.")
                        }
                    }, ::goTo)
                    else -> SettingsScreen(lang, model, { selection ->
                        lang = selection
                        app.preferences.edit().putString("language", selection).apply()
                    }, ::reloadModels, {
                        scope.launch {
                            runCatching { app.speech.install(lang) }
                                .onSuccess { show("Android에 언어팩 설치를 요청했습니다."); reloadModels() }
                                .onFailure { show(it.message ?: "언어팩을 요청할 수 없습니다.") }
                        }
                    }, { importKind = Source.CALL_FILE; documentPicker.launch(arrayOf("audio/*", "video/*")) },
                        { route = "trash" }, app, ::show, activity::requestFilePermission, { activity.requestUnlock(true) })
                }
            }
        }
    }

    captureFrom?.let { source ->
        CaptureDialog(source, model, lang, { captureFrom = null }, {
            captureFrom = null
            route = "settings"
        }) { request ->
            captureFrom = null
            route = "home"
            activity.capture(request)
        }
    }
    pendingLink?.let { (link, title) ->
        AlertDialog(onDismissRequest = { pendingLink = null }, title = { Text("공개 미디어를 가져올까요?") },
            text = { Text("사용 권한이 있는 미디어를 선택하세요. 공개 서버에 연결하고 음성·영상 파일을 앱에 저장합니다.") },
            confirmButton = { TextButton({ pendingLink = null; downloadLink(link, title) }) { Text("가져오기") } },
            dismissButton = { TextButton({ pendingLink = null }) { Text("취소") } })
    }
    if (episodes.isNotEmpty()) {
        AlertDialog(onDismissRequest = { episodes = emptyList() }, title = { Text("팟캐스트 항목 선택") },
            text = {
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    items(episodes, key = Episode::url) { episode ->
                        TextButton({
                            pendingLink = parseLink(episode.url) to episode.title
                            episodes = emptyList()
                        }, Modifier.fillMaxWidth()) { Text(episode.title) }
                    }
                }
            }, confirmButton = { TextButton({ episodes = emptyList() }) { Text("닫기") } })
    }
    importMethod?.let {
        AlertDialog(onDismissRequest = { importMethod = null }, title = { Text("무엇을 가져올까요?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton({
                        importMethod = null; importKind = Source.FILE
                        documentPicker.launch(fileTypes)
                    }, Modifier.fillMaxWidth()) { Text("음성·영상·자막 파일") }
                    OutlinedButton({
                        importMethod = null; importKind = Source.FILE
                        photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
                    }, Modifier.fillMaxWidth()) { Text("갤러리 동영상") }
                    OutlinedButton({
                        importMethod = null; importKind = Source.CALL_FILE
                        documentPicker.launch(arrayOf("audio/*", "video/*"))
                    }, Modifier.fillMaxWidth()) { Text("기기에 저장된 통화 녹음 파일") }
                }
            }, confirmButton = { TextButton({ importMethod = null }) { Text("닫기") } })
    }
    shared?.let { incoming ->
        AlertDialog(onDismissRequest = { activity.pendingShare.value = null }, title = { Text("공유한 항목 가져오기") },
            text = {
                if (incoming.uris.isEmpty()) Text("공유한 링크 또는 텍스트를 확인한 후 저장합니다.")
                else Column {
                    Text("${incoming.uris.size}개 파일을 소리책에서 엽니다.")
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(sharedCopy, { sharedCopy = it })
                        Text("읽기 권한 유지가 안 되는 파일은 앱에 복사")
                    }
                }
            },
            confirmButton = {
                TextButton({
                    activity.pendingShare.value = null
                    if (incoming.uris.isNotEmpty()) importUris(incoming.uris, sharedCopy, Source.FILE)
                    else {
                        val text = incoming.text.orEmpty().trim()
                        if (text.startsWith("https://")) { linkText = text; route = "link"; detail = null }
                        else scope.launch {
                            val id = ArchiveStore.id()
                            withContext(Dispatchers.IO) { app.store.create(Entry(id, "공유한 스크립트", Source.CAPTION, lang), listOf(Cue(text = text))) }
                            goTo(id)
                        }
                    }
                }) { Text("가져오기") }
            }, dismissButton = { TextButton({ activity.pendingShare.value = null }) { Text("취소") } })
    }
}

@Composable
private fun Home(
    records: List<ArchiveItem>, live: CaptureState, model: ModelState?, microphone: () -> Unit,
    files: () -> Unit, link: () -> Unit, playback: () -> Unit, queue: () -> Unit, settings: () -> Unit,
    detail: (String) -> Unit, service: (String) -> Unit,
) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(20.dp, 16.dp, 20.dp, 24.dp),
        verticalArrangement = Arrangement.spacedBy(13.dp)) {
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Column {
                    Text(LocalDate.now().format(date), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.secondary)
                    Text("소리책", style = MaterialTheme.typography.headlineLarge)
                }
                OutlinedButton(queue) { Text("작업 대기열") }
            }
        }
        item {
            if (live.id != null) LivePanel(live, service)
            else {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                    shape = RoundedCornerShape(25.dp), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Wave(listOf(.28f, .55f, .78f, .43f, .97f, .70f, .47f, .64f, .38f, .21f), Modifier.width(110.dp).height(29.dp))
                        Text("마이크 녹음", style = MaterialTheme.typography.headlineMedium)
                        Text("회의, 강의, 음성 메모를 기록하세요.", color = MaterialTheme.colorScheme.onPrimaryContainer)
                        Button(microphone, Modifier.fillMaxWidth().heightIn(min = 50.dp)) { Text("녹음 시작") }
                    }
                }
            }
        }
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                HomeAction("파일", "영상·음성·자막", files, Modifier.weight(1f))
                HomeAction("링크", "출처·원본 열기", link, Modifier.weight(1f))
                HomeAction("재생 음성", "지원 앱 캡처", playback, Modifier.weight(1f))
            }
        }
        if (model != ModelState.READY) item {
            Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(16.dp))
                .clickable(onClick = settings).padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Info, null, Modifier.size(19.dp))
                Spacer(Modifier.width(9.dp))
                Text(if (model == null) "기기 음성 모델 확인 중" else "온디바이스 음성 모델을 확인하세요.", Modifier.weight(1f))
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, "모델 설정")
            }
        }
        item { Text("최근 기록", style = MaterialTheme.typography.titleLarge) }
        if (records.isEmpty()) item { Hint("아직 저장한 기록이 없습니다.") }
        items(records.take(5), key = { it.entry.id }) { item -> EntryCard(item, { detail(item.entry.id) }) }
    }
}

@Composable
private fun HomeAction(title: String, description: String, click: () -> Unit, modifier: Modifier = Modifier) {
    Card(onClick = click, modifier = modifier.heightIn(min = 90.dp), shape = RoundedCornerShape(17.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(description, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun LivePanel(state: CaptureState, service: (String) -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.size(9.dp).background(if (state.paused) MaterialTheme.colorScheme.outline else Color(0xFFAB4347), CircleShape))
                Text(if (state.stopping) "자막 정리 중" else if (state.paused) "일시정지" else "${sourceName(state.source)} 수집 중",
                    style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Text(clock(state.elapsedMs), style = MaterialTheme.typography.titleMedium)
            }
            Wave(state.levels, Modifier.fillMaxWidth().height(37.dp))
            if (state.route.isNotBlank()) Text(state.route, style = MaterialTheme.typography.labelMedium)
            if (state.latest.isNotBlank()) Text(state.latest, style = MaterialTheme.typography.bodyLarge)
            if (state.partial.isNotBlank()) Text("인식 중 · ${state.partial}", color = MaterialTheme.colorScheme.secondary)
            if (state.problem.isNotBlank()) Text(state.problem, style = MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton({ service(CaptureService.MARK) }, enabled = !state.stopping) { Text("북마크") }
                TextButton({ service(CaptureService.PAUSE) }, enabled = !state.stopping) { Text(if (state.paused) "재개" else "일시정지") }
                Spacer(Modifier.weight(1f))
                Button({ service(CaptureService.STOP) }, enabled = !state.stopping) { Text("완료") }
            }
        }
    }
}

@Composable
private fun Wave(levels: List<Float>, modifier: Modifier) {
    val color = MaterialTheme.colorScheme.primary
    Canvas(modifier) {
        val values = levels.ifEmpty { List(12) { .08f } }
        val step = size.width / values.size
        values.forEachIndexed { index, raw ->
            val amplitude = size.height * (.12f + raw.coerceIn(0f, 1f) * .88f) / 2
            val x = step * (index + .5f)
            drawLine(color, Offset(x, center.y - amplitude), Offset(x, center.y + amplitude),
                strokeWidth = minOf(step * .55f, 5.dp.toPx()).coerceAtLeast(1f), cap = StrokeCap.Round)
        }
    }
}

@Composable
private fun CaptureDialog(
    source: Source, model: ModelState?, lang: String, dismiss: () -> Unit,
    settings: () -> Unit, start: (RecordingRequest) -> Unit,
) {
    var keepAudio by rememberSaveable(source) { mutableStateOf(false) }
    val canTranscribe = model == ModelState.READY
    AlertDialog(onDismissRequest = dismiss,
        title = { Text(if (source == Source.PLAYBACK) "재생 음성 캡처" else "마이크 녹음") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(if (source == Source.PLAYBACK)
                    "Android에서 승인을 받으면 같은 프로필에서 캡처를 허용한 미디어·게임 음성이 포함될 수 있습니다. 권한이 있는 콘텐츠만 캡처하세요."
                    else "녹음 전 필요한 상대방 동의를 받으세요. 수집 상태와 종료 버튼이 알림에 표시됩니다.")
                Text("언어 · ${speechLanguages[lang] ?: lang}", style = MaterialTheme.typography.labelLarge)
                if (!canTranscribe) {
                    Text("전사 모델이 준비되면 실시간 텍스트를 사용할 수 있습니다. 원음만 녹음하려면 아래 옵션을 켜세요.")
                    TextButton(settings) { Text("언어 모델 확인") }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(keepAudio, { keepAudio = it })
                    Text("원음 보관")
                }
            }
        }, confirmButton = {
            TextButton({ start(RecordingRequest(source, lang, keepAudio, canTranscribe)) }, enabled = canTranscribe || keepAudio) {
                Text(if (source == Source.PLAYBACK) "시스템 승인 요청" else "시작")
            }
        }, dismissButton = { TextButton(dismiss) { Text("취소") } })
}

@Composable
internal fun EntryCard(item: ArchiveItem, click: () -> Unit) {
    val entry = item.entry
    Card(onClick = click, modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer), shape = RoundedCornerShape(17.dp)) {
        Row(Modifier.fillMaxWidth().padding(15.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(entry.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (entry.favorite) Icon(Icons.Default.Favorite, "즐겨찾기", Modifier.size(15.dp), tint = MaterialTheme.colorScheme.tertiary)
                }
                Text(listOfNotNull(sourceName(entry.source), Instant.ofEpochMilli(entry.createdAt).atZone(ZoneId.systemDefault()).format(hour),
                    clock(entry.durationMs.takeIf { it > 0 } ?: entry.processedMs).takeUnless { it == "00:00" },
                    statusName(entry.status).takeIf { entry.status != Status.DONE }).joinToString(" · "),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (item.excerpt.isNotBlank()) Text(item.excerpt, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (entry.tags.isNotBlank()) Text(entry.tags, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.secondary)
            }
            Spacer(Modifier.width(8.dp))
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null)
        }
    }
}

@Composable
internal fun Hint(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier.padding(12.dp, 11.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun Heading(title: String, back: (() -> Unit)? = null, actions: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        if (back != null) IconButton(back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "뒤로") }
        else Spacer(Modifier.width(12.dp))
        Text(title, style = MaterialTheme.typography.headlineMedium, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
        actions()
    }
}

internal fun sourceName(source: Source) = when (source) {
    Source.MIC -> "마이크"
    Source.PLAYBACK -> "재생"
    Source.FILE -> "로컬 파일"
    Source.CALL_FILE -> "통화 파일"
    Source.CAPTION -> "자막·스크립트"
    Source.LINK -> "웹 링크"
    Source.MERGED -> "편집한 기록"
}

internal fun statusName(status: Status) = when (status) {
    Status.QUEUED -> "대기"
    Status.RUNNING -> "변환 중"
    Status.PAUSED -> "일시정지"
    Status.CAPTURING -> "수집 중"
    Status.DONE -> "완료"
    Status.PARTIAL -> "부분 저장"
    Status.FAILED -> "처리 필요"
}

internal fun languageLabel(language: String) = speechLanguages[language] ?: language
internal fun languageOptions() = speechLanguages.entries.toList()
internal fun dateLabel(day: String) = runCatching { LocalDate.parse(day).format(date) }.getOrDefault(day)

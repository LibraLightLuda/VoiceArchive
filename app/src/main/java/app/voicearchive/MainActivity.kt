package app.voicearchive

import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

data class SharedInput(val uris: List<Uri>, val text: String?)
data class RecordingRequest(val source: Source, val language: String, val keep: Boolean, val asr: Boolean)

class MainActivity : ComponentActivity() {
    private val app get() = application as ArchiveApplication
    val pendingShare = MutableStateFlow<SharedInput?>(null)
    val actionMessage = MutableStateFlow("")
    val unlocked = MutableStateFlow(false)
    val speechAllowed = MutableStateFlow(false)
    private var afterSpeechPermission: (() -> Unit)? = null
    private var launchRequest: RecordingRequest? = null
    private var unlockPending = false
    private var lockChanging = false

    private val unlock = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        unlockPending = false
        if (result.resultCode == Activity.RESULT_OK) {
            if (lockChanging) app.preferences.edit().putBoolean("lock", !app.preferences.getBoolean("lock", false)).apply()
            unlocked.value = true
        }
        lockChanging = false
        refreshProtectedWindow()
    }

    private val filePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        app.preferences.edit { putBoolean("speech_permission_denied", !granted) }
        finishSpeechPermission()
    }

    private val speechSettings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        finishSpeechPermission()
    }

    private val microphonePermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val request = launchRequest ?: return@registerForActivityResult
        val microphone = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val notifications = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (microphone && notifications) launchCapture(request)
        else {
            actionMessage.value = if (!microphone) "기기 설정에서 마이크 접근을 허용하면 음성을 수집할 수 있습니다."
            else "녹음 중 종료 버튼을 표시하려면 알림 권한이 필요합니다."
            launchRequest = null
        }
    }

    private val mediaPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val request = launchRequest ?: return@registerForActivityResult
        val consent = result.data
        if (result.resultCode == Activity.RESULT_OK && consent != null) startCapture(request, result.resultCode, consent)
        else {
            launchRequest = null
            actionMessage.value = "재생 캡처 승인이 취소됐습니다."
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) receive(intent)
        unlocked.value = !app.preferences.getBoolean("lock", false)
        refreshProtectedWindow()
        setContent {
            ArchiveTheme {
                val allowed by unlocked.collectAsStateWithLifecycle()
                Surface(Modifier.fillMaxSize()) {
                    if (allowed) ArchiveScreen(this, app)
                    else Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("소리책 잠김", style = MaterialTheme.typography.headlineMedium)
                            Text("기기 화면 잠금으로 기록을 열 수 있습니다.")
                            Button({ requestUnlock(false) }) { Text("잠금 해제") }
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        receive(intent)
    }

    override fun onStart() {
        super.onStart()
        if (app.githubUpdatesEnabled) app.scope.launch { app.githubUpdates.check(automatic = true) }
        app.jobs.visible.value = true
        app.jobs.kick()
    }

    override fun onResume() {
        super.onResume()
        speechAllowed.value = app.hasSpeechPermission()
        if (speechAllowed.value) app.jobs.kick()
    }

    override fun onStop() {
        app.jobs.onActivityHidden()
        if (app.preferences.getBoolean("lock", false) && !unlockPending) unlocked.value = false
        super.onStop()
    }

    fun requestFilePermission() = authorizeSpeech {}

    fun authorizeSpeech(action: () -> Unit) {
        if (app.hasSpeechPermission()) {
            action()
            app.jobs.kick()
            return
        }
        if (afterSpeechPermission != null) return
        afterSpeechPermission = action
        if (app.preferences.getBoolean("speech_permission_denied", false) &&
            !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
        ) {
            speechSettings.launch(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        } else filePermission.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun finishSpeechPermission() {
        val action = afterSpeechPermission
        afterSpeechPermission = null
        speechAllowed.value = app.hasSpeechPermission()
        if (speechAllowed.value) {
            app.preferences.edit { remove("speech_permission_denied") }
            action?.invoke()
            app.jobs.kick()
        } else actionMessage.value = "기기 음성 엔진 권한을 허용하면 대기 중인 전사를 시작합니다."
    }

    fun requestUnlock(changeSetting: Boolean) {
        val keyguard = getSystemService(KeyguardManager::class.java)
        @Suppress("DEPRECATION")
        val confirmation = keyguard.createConfirmDeviceCredentialIntent("소리책", "기기 화면 잠금으로 본인을 확인하세요.")
        if (confirmation != null) {
            lockChanging = changeSetting
            unlockPending = true
            unlock.launch(confirmation)
        } else if (changeSetting && app.preferences.getBoolean("lock", false)) {
            app.preferences.edit().putBoolean("lock", false).apply()
            unlocked.value = true
            refreshProtectedWindow()
        } else actionMessage.value = "Android 화면 잠금을 먼저 설정하세요."
    }

    private fun refreshProtectedWindow() {
        if (app.preferences.getBoolean("lock", false)) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    fun capture(request: RecordingRequest) {
        if (app.capture.value.id != null) return
        launchRequest = request
        val needed = buildList {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (needed.isEmpty()) launchCapture(request) else microphonePermission.launch(needed.toTypedArray())
    }

    private fun launchCapture(request: RecordingRequest) {
        if (request.source == Source.PLAYBACK) {
            mediaPermission.launch(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())
        } else startCapture(request, 0, null)
    }

    private fun startCapture(request: RecordingRequest, code: Int, data: Intent?) {
        launchRequest = null
        app.jobs.yieldForCapture()
        val command = Intent(this, CaptureService::class.java)
            .setAction(if (request.source == Source.PLAYBACK) CaptureService.PLAYBACK else CaptureService.MIC)
            .putExtra(CaptureService.LANGUAGE, request.language)
            .putExtra(CaptureService.ASR, request.asr)
            .putExtra(CaptureService.KEEP_AUDIO, request.keep)
        if (data != null) command.putExtra(CaptureService.RESULT, code).putExtra(CaptureService.CONSENT, data)
        runCatching { ContextCompat.startForegroundService(this, command) }.onFailure {
            actionMessage.value = "현재 화면에서 녹음을 시작할 수 없습니다. 앱을 열고 다시 시도하세요."
        }
    }

    fun command(action: String) {
        if (app.capture.value.id != null) startService(Intent(this, CaptureService::class.java).setAction(action))
    }

    private fun receive(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return
        @Suppress("DEPRECATION")
        val streams = if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
            intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
        } else listOfNotNull(intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
        val clip = intent.clipData?.let { data -> List(data.itemCount) { data.getItemAt(it).uri } }.orEmpty()
        val uris = (streams + clip).filterNotNull().filter { it.scheme == "content" }.distinct().take(500)
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.take(100_000)
        if (uris.isNotEmpty() || !text.isNullOrBlank()) pendingShare.value = SharedInput(uris, text)
    }
}

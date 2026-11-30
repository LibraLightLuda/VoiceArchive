package app.voicearchive

import android.content.Intent
import androidx.core.net.toUri
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
internal fun GitHubUpdateSection(app: ArchiveApplication, message: (String) -> Unit) {
    val updates = app.githubUpdates
    val state by updates.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val release = state.release
    HorizontalDivider()
    Text("앱 업데이트", style = MaterialTheme.typography.titleLarge)
    Text("설치된 버전 ${updates.installedVersion} · GitHub 배포")
    when (state.phase) {
        UpdatePhase.CHECKING -> LinearProgressIndicator(Modifier.fillMaxWidth())
        UpdatePhase.CURRENT -> Text("최신 버전입니다.")
        UpdatePhase.AVAILABLE -> if (release != null) {
            Text("새 버전 ${release.version} · ${(release.size / 1048576.0).roundToInt()}MB", style = MaterialTheme.typography.titleMedium)
            if (release.notes.isNotBlank()) Text(release.notes)
            Button({ app.scope.launch { updates.download() } }, Modifier.fillMaxWidth()) { Text("업데이트 다운로드") }
        }
        UpdatePhase.DOWNLOADING -> if (release != null) {
            Text("${release.version} 받는 중")
            LinearProgressIndicator({ (state.downloaded.toFloat() / release.size).coerceIn(0f, 1f) }, Modifier.fillMaxWidth())
        }
        UpdatePhase.READY -> {
            Text("APK 검증을 마쳤습니다. Android 설치 화면에서 업데이트를 확인하세요.")
            Button({
                if (app.capture.value.id != null) {
                    message("녹음을 종료한 뒤 업데이트를 설치하세요.")
                } else {
                    runCatching {
                        val intent = updates.installationIntent()
                        context.startActivity(intent)
                        if (intent.action == android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES) {
                            message("소리책의 앱 설치를 허용한 뒤 돌아와 설치를 다시 누르세요.")
                        }
                    }.onFailure {
                        message((it as? UpdateFailure)?.message ?: "Android 설치 화면을 열 수 없습니다. 브라우저에서 APK를 받아 설치하세요.")
                    }
                }
            }, Modifier.fillMaxWidth()) { Text("업데이트 설치") }
        }
        UpdatePhase.IDLE -> Unit
    }
    state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    if (release != null && state.phase in listOf(UpdatePhase.AVAILABLE, UpdatePhase.READY)) {
        OutlinedButton({
            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, release.url.toUri())) }
                .onFailure { message("브라우저에서 VoiceArchive GitHub 릴리즈를 열어 APK를 받으세요.") }
        }, Modifier.fillMaxWidth()) { Text("브라우저에서 APK 받기") }
    }
    OutlinedButton({ app.scope.launch { updates.check(automatic = false) } }, Modifier.fillMaxWidth(),
        enabled = state.phase != UpdatePhase.CHECKING && state.phase != UpdatePhase.DOWNLOADING) { Text("최신 버전 확인") }
}

@Composable
internal fun AnnounceGitHubUpdate(app: ArchiveApplication, announce: suspend (String) -> Unit) {
    val state by app.githubUpdates.state.collectAsStateWithLifecycle()
    val version = state.release?.version
    var announced by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(version) {
        if (version != null && version != announced) {
            announced = version
            announce(version)
        }
    }
}

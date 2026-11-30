package app.voicearchive

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

class ArchiveTile : TileService() {
    override fun onStartListening() = updateTile()

    @SuppressLint("StartActivityAndCollapseDeprecated")
    override fun onClick() {
        val running = (application as ArchiveApplication).capture.value.id != null
        if (running) {
            runCatching { startService(Intent(this, CaptureService::class.java).setAction(CaptureService.STOP)) }
        } else {
            val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            if (Build.VERSION.SDK_INT >= 34) {
                startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
            } else {
                // PendingIntent overload is unavailable before Android 14.
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        }
        updateTile()
    }

    private fun updateTile() {
        val current = qsTile ?: return
        val live = (application as ArchiveApplication).capture.value.id != null
        current.label = if (live) "소리책 · 녹음 종료" else "소리책 열기"
        current.state = if (live) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        current.updateTile()
    }
}

package app.myzel394.alibi.services

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat
import app.myzel394.alibi.MainActivity
import app.myzel394.alibi.R

/**
 * 下拉控制中心磁贴（Quick Settings Tile）：
 * - 未录制时点击：拉起 Alibi 并快速开始录制（默认音频）
 * - 录制中点击：触发“一键保存当前缓冲”（后台静默保存，或若设为每次询问则拉起保存确认）
 */
class AlibiQuickTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val snap = RecorderRuntimeState.snapshot.value
        if (RecorderRuntimeState.isActivelyRecording) {
            val targetService = when (snap.kind) {
                RecorderRuntimeState.ActiveKind.AUDIO -> AudioRecorderService::class.java
                RecorderRuntimeState.ActiveKind.VIDEO -> VideoRecorderService::class.java
                else -> null
            }
            if (targetService != null) {
                val saveIntent = Intent(this, targetService).apply {
                    action = RecorderService.ACTION_SAVE_NOW
                }
                ContextCompat.startForegroundService(this, saveIntent)
            }
        } else {
            val launchIntent = Intent(this, MainActivity::class.java).apply {
                action = MainActivity.ACTION_QUICK_AUDIO
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pending = PendingIntent.getActivity(
                    this,
                    REQUEST_CODE_TILE_LAUNCH,
                    launchIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                startActivityAndCollapse(pending)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(launchIntent)
            }
        }
        refreshTile()
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val active = RecorderRuntimeState.isActivelyRecording
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = if (active) {
            getString(R.string.qs_tile_save_label)
        } else {
            getString(R.string.qs_tile_start_label)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (active) {
                getString(R.string.qs_tile_subtitle_recording)
            } else {
                getString(R.string.qs_tile_subtitle_idle)
            }
        }
        tile.updateTile()
    }

    companion object {
        private const val REQUEST_CODE_TILE_LAUNCH = 4101
    }
}

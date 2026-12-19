package app.myzel394.alibi

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.datastore.dataStore
import app.myzel394.alibi.db.AppSettingsSerializer
import app.myzel394.alibi.services.AudioRecorderService
import app.myzel394.alibi.services.RecorderRuntimeState
import app.myzel394.alibi.services.RecorderService
import app.myzel394.alibi.services.VideoRecorderService
import app.myzel394.alibi.ui.AsLockedApp
import app.myzel394.alibi.ui.LockedAppHandlers
import app.myzel394.alibi.ui.Navigation
import app.myzel394.alibi.ui.theme.AlibiTheme
import app.myzel394.alibi.ui.utils.PermissionHelper
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

const val SETTINGS_FILE = "settings.json"
val Context.dataStore by dataStore(
    fileName = SETTINGS_FILE,
    serializer = AppSettingsSerializer()
)

class MainActivity : AppCompatActivity() {
    private var pendingShortcutAction by mutableStateOf<String?>(null)
    private var lastVolumeDownAtMs: Long = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        captureShortcutAction(intent)

        setContent {
            AlibiTheme {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val notificationPermissionLauncher = rememberLauncherForActivityResult(
                        ActivityResultContracts.RequestPermission()
                    ) { }
                    LaunchedEffect(Unit) {
                        if (!PermissionHelper.hasNotificationPermission(this@MainActivity)) {
                            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    }
                }

                LockedAppHandlers()

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            MaterialTheme.colorScheme.background
                        )
                ) {
                    AsLockedApp {
                        Navigation(
                            pendingShortcutAction = pendingShortcutAction,
                            onShortcutActionConsumed = { pendingShortcutAction = null },
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        captureShortcutAction(intent)
    }

    private fun captureShortcutAction(intent: Intent?) {
        val action = intent?.action ?: return
        if (action in SUPPORTED_SHORTCUT_ACTIONS) {
            pendingShortcutAction = action
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN &&
            event?.repeatCount == 0 &&
            RecorderRuntimeState.isActivelyRecording
        ) {
            val enabled = runCatching {
                runBlocking { dataStore.data.first().volumeKeyBookmarkEnabled }
            }.getOrDefault(false)
            if (enabled) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastVolumeDownAtMs <= DOUBLE_PRESS_WINDOW_MS) {
                    lastVolumeDownAtMs = 0L
                    val targetClass = when (RecorderRuntimeState.snapshot.value.kind) {
                        RecorderRuntimeState.ActiveKind.AUDIO -> AudioRecorderService::class.java
                        RecorderRuntimeState.ActiveKind.VIDEO -> VideoRecorderService::class.java
                        else -> null
                    }
                    if (targetClass != null) {
                        ContextCompat.startForegroundService(
                            this,
                            Intent(this, targetClass).apply {
                                action = RecorderService.ACTION_BOOKMARK
                            },
                        )
                        return true
                    }
                } else {
                    lastVolumeDownAtMs = now
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    companion object {
        const val ACTION_QUICK_AUDIO = "app.myzel394.alibi.action.QUICK_AUDIO"
        const val ACTION_QUICK_VIDEO = "app.myzel394.alibi.action.QUICK_VIDEO"
        const val ACTION_QUICK_SAVE = "app.myzel394.alibi.action.QUICK_SAVE"
        const val ACTION_OPEN_HISTORY = "app.myzel394.alibi.action.OPEN_HISTORY"
        private const val DOUBLE_PRESS_WINDOW_MS = 800L

        private val SUPPORTED_SHORTCUT_ACTIONS = setOf(
            ACTION_QUICK_AUDIO,
            ACTION_QUICK_VIDEO,
            ACTION_QUICK_SAVE,
            ACTION_OPEN_HISTORY,
        )
    }
}

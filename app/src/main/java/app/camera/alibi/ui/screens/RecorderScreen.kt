package app.camera.alibi.ui.screens

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.camera.alibi.R
import app.camera.alibi.dataStore
import app.camera.alibi.db.AppSettings
import app.camera.alibi.db.RecordingInformation
import app.camera.alibi.helpers.AudioBatchesFolder
import app.camera.alibi.helpers.VideoBatchesFolder
import app.camera.alibi.ui.RECORDER_INTERNAL_SELECTED_VALUE
import app.camera.alibi.ui.components.RecorderScreen.organisms.AudioRecordingStatus
import app.camera.alibi.ui.components.RecorderScreen.organisms.RecorderEventsHandler
import app.camera.alibi.ui.components.RecorderScreen.organisms.StartRecording
import app.camera.alibi.ui.components.RecorderScreen.organisms.VideoRecordingStatus
import app.camera.alibi.ui.models.AudioRecorderModel
import app.camera.alibi.ui.models.VideoRecorderModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecorderScreen(
    onNavigateToSettingsScreen: () -> Unit,
    onNavigateToHistoryScreen: () -> Unit = {},
    audioRecorder: AudioRecorderModel,
    videoRecorder: VideoRecorderModel,
    settings: AppSettings,
) {
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    // 若上次录制在写入 settings.json 前被强杀，启动时自动从私有缓冲目录恢复可挽救的分片索引
    LaunchedEffect(settings.lastRecording, audioRecorder.isInRecording, videoRecorder.isInRecording) {
        if (settings.lastRecording == null && !audioRecorder.isInRecording && !videoRecorder.isInRecording) {
            val recovered = withContext(Dispatchers.IO) {
                val videoFolder = VideoBatchesFolder.viaInternalFolder(context)
                val audioFolder = AudioBatchesFolder.viaInternalFolder(context)
                when {
                    videoFolder.hasRecordingsAvailable() -> {
                        val validFiles = videoFolder.getInternalFolder().listFiles()
                            ?.filter { it.nameWithoutExtension.toIntOrNull() != null && videoFolder.isValidBatchFile(it) }
                            .orEmpty()
                        val oldestTime = validFiles.minOfOrNull { it.lastModified() }
                            ?: System.currentTimeMillis()
                        val ext = validFiles.firstOrNull()?.extension?.takeIf { it.isNotBlank() }
                            ?: settings.videoRecorderSettings.fileExtension
                        RecordingInformation(
                            folderPath = RECORDER_INTERNAL_SELECTED_VALUE,
                            recordingStart = LocalDateTime.ofInstant(
                                Instant.ofEpochMilli(oldestTime),
                                ZoneId.systemDefault(),
                            ),
                            batchesAmount = validFiles.size,
                            maxDuration = settings.maxDuration,
                            intervalDuration = settings.intervalDuration,
                            fileExtension = ext,
                            type = RecordingInformation.Type.VIDEO,
                        )
                    }

                    audioFolder.hasRecordingsAvailable() -> {
                        val validFiles = audioFolder.getInternalFolder().listFiles()
                            ?.filter { it.nameWithoutExtension.toIntOrNull() != null && audioFolder.isValidBatchFile(it) }
                            .orEmpty()
                        val oldestTime = validFiles.minOfOrNull { it.lastModified() }
                            ?: System.currentTimeMillis()
                        val ext = validFiles.firstOrNull()?.extension?.takeIf { it.isNotBlank() }
                            ?: settings.audioRecorderSettings.fileExtension
                        RecordingInformation(
                            folderPath = RECORDER_INTERNAL_SELECTED_VALUE,
                            recordingStart = LocalDateTime.ofInstant(
                                Instant.ofEpochMilli(oldestTime),
                                ZoneId.systemDefault(),
                            ),
                            batchesAmount = validFiles.size,
                            maxDuration = settings.maxDuration,
                            intervalDuration = settings.intervalDuration,
                            fileExtension = ext,
                            type = RecordingInformation.Type.AUDIO,
                        )
                    }

                    else -> null
                }
            }
            if (recovered != null) {
                context.dataStore.updateData { current ->
                    if (current.lastRecording == null) current.setLastRecording(recovered) else current
                }
            }
        }
    }

    RecorderEventsHandler(
        settings = settings,
        snackbarHostState = snackbarHostState,
        audioRecorder = audioRecorder,
        videoRecorder = videoRecorder,
    )

    // TopAppBar and AudioRecordingStart should be hidden when
    // the video preview is visible.
    // We need to preview the video inline to
    // be able to capture the touch release event.
    var topBarVisible by remember { mutableStateOf(true) }

    Scaffold(
        snackbarHost = {
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.padding(bottom = 84.dp),
                snackbar = { data ->
                    key(data) {
                        val dismissState = rememberSwipeToDismissBoxState(
                            confirmValueChange = { value ->
                                if (value != SwipeToDismissBoxValue.Settled) {
                                    data.dismiss()
                                    true
                                } else {
                                    false
                                }
                            },
                        )
                        SwipeToDismissBox(
                            state = dismissState,
                            backgroundContent = {},
                            content = {
                                Snackbar(
                                    snackbarData = data,
                                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                    actionColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                    actionContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                    dismissActionContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                            },
                        )
                    }
                }
            )
        },
        topBar = {
            if (topBarVisible)
                return@Scaffold TopAppBar(
                    title = {
                        Text(stringResource(R.string.app_name))
                    },
                    actions = {
                        IconButton(
                            onClick = onNavigateToHistoryScreen,
                        ) {
                            Icon(
                                Icons.Default.History,
                                contentDescription = stringResource(R.string.ui_history_title),
                            )
                        }
                        IconButton(
                            onClick = {
                                onNavigateToSettingsScreen()
                            },
                        ) {
                            Icon(
                                Icons.Default.Settings,
                                contentDescription = stringResource(R.string.ui_settings_title),
                            )
                        }
                    }
                )
        },
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            if (audioRecorder.isInRecording)
                AudioRecordingStatus(audioRecorder = audioRecorder)
            else if (videoRecorder.isInRecording)
                VideoRecordingStatus(videoRecorder = videoRecorder)
            else
                StartRecording(
                    audioRecorder = audioRecorder,
                    videoRecorder = videoRecorder,
                    appSettings = settings,
                    onSaveLastRecording = {
                        scope.launch {
                            when (settings.lastRecording!!.type) {
                                RecordingInformation.Type.AUDIO ->
                                    audioRecorder.onRecordingSave(false)

                                RecordingInformation.Type.VIDEO ->
                                    videoRecorder.onRecordingSave(false)
                            }
                        }
                    },
                    showAudioRecorder = topBarVisible,
                    onHideTopBar = {
                        topBarVisible = false
                    },
                    onShowTopBar = {
                        topBarVisible = true
                    },
                )
        }
    }
}

package app.camera.alibi.ui.components.RecorderScreen.organisms

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import app.camera.alibi.dataStore
import app.camera.alibi.helpers.SegmentExportFilter
import app.camera.alibi.ui.components.RecorderScreen.atoms.BlackoutPrivacyOverlay
import app.camera.alibi.ui.components.RecorderScreen.atoms.DailyQuoteCanvas
import app.camera.alibi.ui.components.RecorderScreen.atoms.SaveCurrentNowModal
import app.camera.alibi.ui.components.RecorderScreen.molecules.MicrophoneStatus
import app.camera.alibi.ui.components.RecorderScreen.molecules.RecordingControl
import app.camera.alibi.ui.components.RecorderScreen.molecules.RecordingStatus
import app.camera.alibi.ui.models.AudioRecorderModel
import app.camera.alibi.ui.utils.KeepScreenOn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun AudioRecordingStatus(
    audioRecorder: AudioRecorderModel,
) {
    var blackoutEnabled by remember { mutableStateOf(false) }

    KeepScreenOn()
    Box(modifier = Modifier.fillMaxSize()) {
        DailyQuoteCanvas(modifier = Modifier.fillMaxSize())

        RecordingStatus(
            recordingTime = audioRecorder.recordingTime,
            progress = audioRecorder.progress,
            recordingStart = audioRecorder.recordingStart,
            maxDuration = audioRecorder.settings!!.maxDuration,
            isPaused = audioRecorder.isPaused,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 12.dp, start = 16.dp, end = 16.dp),
            extraContent = {
                MicrophoneStatus(
                    audioRecorder = audioRecorder,
                    compactIconOnly = true,
                )
            },
        )

        _PrimitiveControls(
            audioRecorder = audioRecorder,
            onEnterBlackout = { blackoutEnabled = true },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 24.dp),
        )

        if (blackoutEnabled) {
            BlackoutPrivacyOverlay(onExit = { blackoutEnabled = false })
        }
    }
}

@Composable
fun _PrimitiveControls(
    audioRecorder: AudioRecorderModel,
    onEnterBlackout: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val dataStore = context.dataStore
    val scope = rememberCoroutineScope()

    var showConfirmSaveNow by remember { mutableStateOf(false) }
    var trimSegments by remember { mutableStateOf<List<SegmentExportFilter.SegmentEntry>>(emptyList()) }

    LaunchedEffect(showConfirmSaveNow) {
        if (showConfirmSaveNow) {
            trimSegments = withContext(Dispatchers.IO) {
                val folder = audioRecorder.batchesFolder ?: return@withContext emptyList()
                val bookmarked = audioRecorder.recorderService?.getBookmarkedSegmentsSnapshot() ?: emptySet()
                val fallbackMs = audioRecorder.settings?.intervalDuration ?: 60_000L
                folder.getLocalBatchEntries().map { (idx, file) ->
                    SegmentExportFilter.SegmentEntry(
                        index = idx,
                        path = file.absolutePath,
                        durationMs = folder.measureFileDurationMs(file) ?: fallbackMs,
                        isBookmarked = idx in bookmarked,
                    )
                }
            }
        }
    }

    if (showConfirmSaveNow) {
        SaveCurrentNowModal(
            segments = trimSegments,
            onDismiss = {
                showConfirmSaveNow = false
            },
            onConfirm = {
                showConfirmSaveNow = false

                scope.launch {
                    audioRecorder.recorderService!!.startNewCycle()

                    audioRecorder.onRecordingSave(false).join()
                }
            },
            onConfirmSelected = { selectedPaths ->
                showConfirmSaveNow = false

                scope.launch {
                    audioRecorder.recorderService?.startNewCycle()
                    audioRecorder.onRecordingSaveSelected(false, selectedPaths).join()
                }
            },
        )
    }

    RecordingControl(
        modifier = modifier,
        isPaused = audioRecorder.isPaused,
        recordingTime = audioRecorder.recordingTime,
        bookmarkCount = audioRecorder.bookmarkCount,
        onAddBookmark = { audioRecorder.addBookmark() },
        onEnterBlackout = onEnterBlackout,
        onDelete = {
            audioRecorder.viewModelScope.launch {
                withContext(NonCancellable) {
                    runCatching {
                        audioRecorder.stopRecording(context)
                    }
                    runCatching {
                        audioRecorder.destroyService(context)
                    }
                    audioRecorder.batchesFolder?.deleteRecordings()
                    runCatching {
                        dataStore.updateData { it.setLastRecording(null) }
                    }
                }
            }
        },
        onPauseResume = {
            if (audioRecorder.isPaused) {
                audioRecorder.resumeRecording()
            } else {
                audioRecorder.pauseRecording()
            }
        },
        onSaveAndStop = {
            audioRecorder.viewModelScope.launch {
                withContext(NonCancellable) {
                    runCatching {
                        audioRecorder.stopRecording(context)
                    }

                    runCatching {
                        dataStore.updateData {
                            it.saveLastRecording(audioRecorder)
                        }
                    }

                    runCatching {
                        audioRecorder.onRecordingSave(false).join()
                    }

                    runCatching {
                        audioRecorder.destroyService(context)
                    }
                }
            }
        },
        onSaveCurrent = {
            showConfirmSaveNow = true
        },
    )
}
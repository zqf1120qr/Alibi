package app.myzel394.alibi.ui.components.RecorderScreen.organisms

import android.content.res.Configuration
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import app.myzel394.alibi.R
import app.myzel394.alibi.dataStore
import app.myzel394.alibi.helpers.SegmentExportFilter
import app.myzel394.alibi.ui.components.RecorderScreen.atoms.BlackoutPrivacyOverlay
import app.myzel394.alibi.ui.components.RecorderScreen.atoms.RealtimeAudioVisualizer
import app.myzel394.alibi.ui.components.RecorderScreen.atoms.SaveCurrentNowModal
import app.myzel394.alibi.ui.components.RecorderScreen.molecules.MicrophoneStatus
import app.myzel394.alibi.ui.components.RecorderScreen.molecules.RecordingControl
import app.myzel394.alibi.ui.components.RecorderScreen.molecules.RecordingStatus
import app.myzel394.alibi.ui.models.AudioRecorderModel
import app.myzel394.alibi.ui.utils.KeepScreenOn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDateTime

@Composable
fun AudioRecordingStatus(
    audioRecorder: AudioRecorderModel,
) {
    val configuration = LocalConfiguration.current.orientation

    var now by remember { mutableStateOf(LocalDateTime.now()) }
    var blackoutEnabled by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        while (true) {
            now = LocalDateTime.now()
            delay(900)
        }
    }

    KeepScreenOn()
    Box(modifier = Modifier.fillMaxSize()) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(bottom = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Box {}
        RealtimeAudioVisualizer(
            audioRecorder = audioRecorder,
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 300.dp)
                .weight(1f),
        )

        when (configuration) {
            Configuration.ORIENTATION_LANDSCAPE -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceEvenly,
                ) {
                    Column(
                        verticalArrangement = Arrangement
                            .spacedBy(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.weight(3f),
                    ) {
                        RecordingStatus(
                            recordingTime = audioRecorder.recordingTime,
                            progress = audioRecorder.progress,
                            recordingStart = audioRecorder.recordingStart,
                            maxDuration = audioRecorder.settings!!.maxDuration,
                            progressModifier = Modifier.fillMaxWidth(.9f),
                        )

                        MicrophoneStatus(audioRecorder)
                    }

                    Box(
                        modifier = Modifier.weight(1f)
                    ) {
                        _PrimitiveControls(audioRecorder)
                    }
                }
            }

            else -> {
                RecordingStatus(
                    recordingTime = audioRecorder.recordingTime,
                    progress = audioRecorder.progress,
                    recordingStart = audioRecorder.recordingStart,
                    maxDuration = audioRecorder.settings!!.maxDuration,
                )

                Column(
                    verticalArrangement = Arrangement
                        .spacedBy(32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    MicrophoneStatus(audioRecorder)

                    _QuickUtilityRow(
                        bookmarkCount = audioRecorder.bookmarkCount,
                        onAddBookmark = { audioRecorder.addBookmark() },
                        onEnterBlackout = { blackoutEnabled = true },
                    )

                    HorizontalDivider()

                    _PrimitiveControls(audioRecorder)
                }
            }
        }
    }
    if (blackoutEnabled) {
        BlackoutPrivacyOverlay(onExit = { blackoutEnabled = false })
    }
    }
}

@Composable
private fun _QuickUtilityRow(
    bookmarkCount: Int,
    onAddBookmark: () -> Unit,
    onEnterBlackout: () -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    Row(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FilledTonalButton(
            onClick = {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                onAddBookmark()
            },
        ) {
            Icon(Icons.Default.BookmarkAdd, contentDescription = null)
            Text(
                text = if (bookmarkCount > 0) {
                    stringResource(R.string.ui_recorder_action_bookmark_count, bookmarkCount)
                } else {
                    stringResource(R.string.ui_recorder_action_bookmark)
                },
                modifier = Modifier.padding(start = 6.dp),
            )
        }
        FilledTonalButton(onClick = onEnterBlackout) {
            Icon(Icons.Default.VisibilityOff, contentDescription = null)
            Text(
                text = stringResource(R.string.ui_recorder_action_blackout),
                modifier = Modifier.padding(start = 6.dp),
            )
        }
    }
}

@Composable
fun _PrimitiveControls(audioRecorder: AudioRecorderModel) {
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
        isPaused = audioRecorder.isPaused,
        recordingTime = audioRecorder.recordingTime,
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
package app.camera.alibi.ui.components.RecorderScreen.organisms

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import app.camera.alibi.ui.components.RecorderScreen.atoms.LiveBufferPreviewDialog
import app.camera.alibi.ui.components.RecorderScreen.atoms.PreviewSegment
import app.camera.alibi.ui.components.RecorderScreen.atoms.SaveCurrentNowModal
import app.camera.alibi.ui.components.RecorderScreen.molecules.MicrophoneStatus
import app.camera.alibi.ui.components.RecorderScreen.molecules.RecordingControl
import app.camera.alibi.ui.components.RecorderScreen.molecules.RecordingStatus
import app.camera.alibi.ui.models.AudioRecorderModel
import app.camera.alibi.ui.utils.KeepScreenOn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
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
    var showLivePreview by remember { mutableStateOf(false) }
    var previewSegments by remember { mutableStateOf<List<PreviewSegment>>(emptyList()) }
    var isRefreshingPreview by remember { mutableStateOf(false) }
    var previewLocked by remember { mutableStateOf(false) }

    fun releasePreviewLock() {
        if (previewLocked) {
            previewLocked = false
            runCatching { audioRecorder.recorderService?.unlockFiles(cleanupFiles = false) }
        }
    }

    suspend fun loadPreviewSegments(forceSealActive: Boolean) {
        isRefreshingPreview = true
        try {
            val loaded = withContext(Dispatchers.IO) {
                val service = audioRecorder.recorderService
                val folder = audioRecorder.batchesFolder ?: return@withContext emptyList()
                if (forceSealActive && service != null && !audioRecorder.isPaused) {
                    runCatching { service.startNewCycle() }
                    delay(150L)
                }
                if (!previewLocked && service != null) {
                    service.lockFiles()
                    previewLocked = true
                }
                val fallbackMs = audioRecorder.settings?.intervalDuration ?: 60_000L
                val activeIdx = service?.getActiveSegmentIndex() ?: Long.MAX_VALUE
                var entries = folder.getLocalBatchEntries().filter { (idx, _) ->
                    audioRecorder.isPaused || idx < activeIdx
                }
                if (entries.isEmpty() && !forceSealActive && service != null && !audioRecorder.isPaused) {
                    runCatching { service.startNewCycle() }
                    delay(150L)
                    val nextActiveIdx = service.getActiveSegmentIndex()
                    entries = folder.getLocalBatchEntries().filter { (idx, _) -> idx < nextActiveIdx }
                }
                entries.map { (idx, file) ->
                    PreviewSegment(
                        index = idx,
                        file = file,
                        durationMs = folder.measureFileDurationMs(file) ?: fallbackMs,
                    )
                }
            }
            previewSegments = loaded
        } finally {
            isRefreshingPreview = false
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            releasePreviewLock()
        }
    }

    LaunchedEffect(showLivePreview) {
        if (showLivePreview) {
            loadPreviewSegments(forceSealActive = false)
        } else {
            releasePreviewLock()
            previewSegments = emptyList()
        }
    }

    if (showLivePreview) {
        LiveBufferPreviewDialog(
            isVideo = false,
            segments = previewSegments,
            isRefreshing = isRefreshingPreview,
            onRefreshLatest = {
                scope.launch {
                    loadPreviewSegments(forceSealActive = true)
                }
            },
            onDismiss = {
                showLivePreview = false
            },
        )
    }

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
        onOpenPreview = { showLivePreview = true },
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
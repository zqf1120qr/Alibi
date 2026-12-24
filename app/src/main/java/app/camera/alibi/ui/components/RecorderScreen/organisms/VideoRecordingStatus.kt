package app.camera.alibi.ui.components.RecorderScreen.organisms

import android.content.res.Configuration
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FlashlightOff
import androidx.compose.material.icons.filled.FlashlightOn
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import app.camera.alibi.R
import app.camera.alibi.dataStore
import app.camera.alibi.helpers.SegmentExportFilter
import app.camera.alibi.ui.components.RecorderScreen.atoms.BlackoutPrivacyOverlay
import app.camera.alibi.ui.components.RecorderScreen.atoms.DailyQuoteCanvas
import app.camera.alibi.ui.components.RecorderScreen.atoms.LiveBufferPreviewDialog
import app.camera.alibi.ui.components.RecorderScreen.atoms.PreviewSegment
import app.camera.alibi.ui.components.RecorderScreen.atoms.SaveCurrentNowModal
import app.camera.alibi.ui.components.RecorderScreen.molecules.RecordingControl
import app.camera.alibi.ui.components.RecorderScreen.molecules.RecordingStatus
import app.camera.alibi.ui.models.VideoRecorderModel
import app.camera.alibi.ui.utils.CameraInfo
import app.camera.alibi.ui.utils.KeepScreenOn
import com.valentinilk.shimmer.shimmer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun VideoRecordingStatus(
    videoRecorder: VideoRecorderModel,
) {
    val context = LocalContext.current
    val availableCameras = CameraInfo.queryAvailableCameras(context)
    var blackoutEnabled by remember { mutableStateOf(false) }

    KeepScreenOn()

    Box(modifier = Modifier.fillMaxSize()) {
        DailyQuoteCanvas(modifier = Modifier.fillMaxSize())

        RecordingStatus(
            recordingTime = videoRecorder.recordingTime,
            progress = videoRecorder.progress,
            recordingStart = videoRecorder.recordingStart,
            maxDuration = videoRecorder.settings!!.maxDuration,
            isPaused = videoRecorder.isPaused,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 12.dp, start = 16.dp, end = 16.dp),
            extraContent = {
                if (videoRecorder.isStartingRecording) {
                    Box(
                        modifier = Modifier
                            .width(36.dp)
                            .height(
                                with(LocalDensity.current) {
                                    MaterialTheme.typography.labelSmall.fontSize.toDp()
                                }
                            )
                            .shimmer()
                            .background(
                                MaterialTheme.colorScheme.surfaceVariant,
                                MaterialTheme.shapes.small,
                            ),
                    )
                } else {
                    Text(
                        text = if (CameraInfo.checkHasNormalCameras(availableCameras)) {
                            videoRecorder.cameraID.let {
                                if (it == CameraInfo.Lens.BACK.androidValue)
                                    stringResource(R.string.ui_videoRecorder_action_start_settings_cameraLens_back_label)
                                else
                                    stringResource(R.string.ui_videoRecorder_action_start_settings_cameraLens_front_label)
                            }
                        } else {
                            stringResource(
                                R.string.ui_videoRecorder_action_start_settings_cameraLens_label,
                                videoRecorder.cameraID,
                            )
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    val cameraControl = videoRecorder.recorderService?.cameraControl
                    if (cameraControl?.hasTorchAvailable() == true) {
                        var torchEnabled by rememberSaveable { mutableStateOf(cameraControl.torchEnabled) }
                        val torchLabel = if (torchEnabled) {
                            stringResource(R.string.ui_videoRecorder_action_torch_off)
                        } else {
                            stringResource(R.string.ui_videoRecorder_action_torch_on)
                        }
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .semantics { contentDescription = torchLabel }
                                .clickable {
                                    if (torchEnabled) {
                                        torchEnabled = false
                                        cameraControl.disableTorch()
                                    } else {
                                        torchEnabled = true
                                        cameraControl.enableTorch()
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                if (torchEnabled) Icons.Default.FlashlightOff else Icons.Default.FlashlightOn,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                                tint = if (torchEnabled) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                    }
                }
            },
        )

        _PrimitiveControls(
            videoRecorder = videoRecorder,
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
    videoRecorder: VideoRecorderModel,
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
            runCatching { videoRecorder.recorderService?.unlockFiles(cleanupFiles = false) }
        }
    }

    suspend fun loadPreviewSegments(forceSealActive: Boolean) {
        isRefreshingPreview = true
        try {
            val loaded = withContext(Dispatchers.IO) {
                val service = videoRecorder.recorderService
                val folder = videoRecorder.batchesFolder ?: return@withContext emptyList()
                if (forceSealActive && service != null && !videoRecorder.isPaused) {
                    runCatching { service.startNewCycleAndAwait() }
                }
                if (!previewLocked && service != null) {
                    service.lockFiles()
                    previewLocked = true
                }
                val fallbackMs = videoRecorder.settings?.intervalDuration ?: 60_000L
                val activeIdx = service?.getActiveSegmentIndex() ?: Long.MAX_VALUE
                var entries = folder.getLocalBatchEntries().filter { (idx, _) ->
                    videoRecorder.isPaused || idx < activeIdx
                }
                if (entries.isEmpty() && !forceSealActive && service != null && !videoRecorder.isPaused) {
                    runCatching { service.startNewCycleAndAwait() }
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
            isVideo = true,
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
                val folder = videoRecorder.batchesFolder ?: return@withContext emptyList()
                val bookmarked = videoRecorder.recorderService?.getBookmarkedSegmentsSnapshot() ?: emptySet()
                val fallbackMs = videoRecorder.settings?.intervalDuration ?: 60_000L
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
                    videoRecorder.recorderService?.startNewCycleAndAwait()

                    videoRecorder.onRecordingSave(false).join()
                }
            },
            onConfirmSelected = { selectedPaths ->
                showConfirmSaveNow = false

                scope.launch {
                    videoRecorder.recorderService?.startNewCycleAndAwait()
                    videoRecorder.onRecordingSaveSelected(false, selectedPaths).join()
                }
            },
        )
    }

    RecordingControl(
        modifier = modifier,
        orientation = Configuration.ORIENTATION_PORTRAIT,
        // There may be some edge cases where the app may crash if the
        // user stops or pauses the recording too soon, so we simply add a
        // small delay to prevent that
        initialDelay = 1000L,
        isPaused = videoRecorder.isPaused,
        recordingTime = videoRecorder.recordingTime,
        bookmarkCount = videoRecorder.bookmarkCount,
        onAddBookmark = { videoRecorder.addBookmark() },
        onEnterBlackout = onEnterBlackout,
        onOpenPreview = { showLivePreview = true },
        onDelete = {
            videoRecorder.viewModelScope.launch {
                withContext(NonCancellable) {
                    runCatching {
                        videoRecorder.stopRecording(context)
                    }
                    runCatching {
                        videoRecorder.destroyService(context)
                    }
                    videoRecorder.batchesFolder?.deleteRecordings()
                    runCatching {
                        dataStore.updateData { it.setLastRecording(null) }
                    }
                }
            }
        },
        onPauseResume = {
            if (videoRecorder.isPaused) {
                videoRecorder.resumeRecording()
            } else {
                videoRecorder.pauseRecording()
            }
        },
        onSaveAndStop = {
            println("User initiated video recording save and stop")
            videoRecorder.viewModelScope.launch {
                withContext(NonCancellable) {
                    Log.i("Alibi", "====== Asking to stop recording...")
                    runCatching {
                        videoRecorder.stopRecording(context)
                    }
                    Log.i("Alibi", "====== Asking to stop recording... done")

                    Log.i("Alibi", "====== Updating data store...")
                    runCatching {
                        dataStore.updateData {
                            it.saveLastRecording(videoRecorder)
                        }
                    }
                    Log.i("Alibi", "====== Updating data store... done")

                    Log.i("Alibi", "===== Asking to save recording...")
                    runCatching {
                        videoRecorder.onRecordingSave(false).join()
                    }
                    Log.i("Alibi", "===== Asking to save recording... done")

                    Log.i("Alibi", "===== Destroying service...")
                    runCatching {
                        videoRecorder.destroyService(context)
                    }
                    Log.i("Alibi", "===== Destroying service... done")
                }
            }
        },
        onSaveCurrent = {
            showConfirmSaveNow = true
        }
    )
}
package app.myzel394.alibi.ui.components.RecorderScreen.organisms

import android.net.Uri
import android.util.Log
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.viewModelScope
import app.myzel394.alibi.R
import app.myzel394.alibi.dataStore
import app.myzel394.alibi.db.AppSettings
import app.myzel394.alibi.db.ExportHistoryItem
import app.myzel394.alibi.db.ExportHistoryStore
import app.myzel394.alibi.db.RecordingInformation
import app.myzel394.alibi.helpers.AudioBatchesFolder
import app.myzel394.alibi.helpers.BatchesFolder
import app.myzel394.alibi.helpers.RecordingExporter
import app.myzel394.alibi.helpers.VideoBatchesFolder
import app.myzel394.alibi.services.IntervalRecorderService
import app.myzel394.alibi.ui.components.RecorderScreen.atoms.BatchesInaccessibleDialog
import app.myzel394.alibi.ui.components.RecorderScreen.atoms.RecorderErrorDialog
import app.myzel394.alibi.ui.components.RecorderScreen.atoms.RecorderProcessingDialog
import app.myzel394.alibi.ui.components.RecorderScreen.atoms.SaveErrorDialog
import app.myzel394.alibi.ui.effects.rememberOpenUri
import app.myzel394.alibi.ui.models.AudioRecorderModel
import app.myzel394.alibi.ui.models.BaseRecorderModel
import app.myzel394.alibi.ui.models.VideoRecorderModel
import app.myzel394.alibi.ui.utils.rememberFileSaverDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

typealias RecorderModel = BaseRecorderModel<
        RecordingInformation,
        out BatchesFolder,
        out IntervalRecorderService<RecordingInformation, out BatchesFolder>,
        >

@Composable
fun RecorderEventsHandler(
    settings: AppSettings,
    snackbarHostState: SnackbarHostState,
    audioRecorder: AudioRecorderModel,
    videoRecorder: VideoRecorderModel,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val dataStore = context.dataStore

    var isCopyingFile by rememberSaveable { mutableStateOf(false) }
    var showRecorderError by remember { mutableStateOf(false) }
    var showBatchesInaccessibleError by remember { mutableStateOf(false) }
    var fileCopyErrorMessage by rememberSaveable { mutableStateOf<String?>(null) }

    var pendingAudioCleanupFolderPath by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingVideoCleanupFolderPath by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingAudioHistoryMeta by remember { mutableStateOf<Triple<String, Long?, Int>?>(null) }
    var pendingVideoHistoryMeta by remember { mutableStateOf<Triple<String, Long?, Int>?>(null) }

    val saveAudioFile = rememberFileSaverDialog(
        mimeType = settings.audioRecorderSettings.getMimeType(),
        onCopyStart = {
            isCopyingFile = true
        },
        onError = { error ->
            isCopyingFile = false
            fileCopyErrorMessage = error.localizedMessage ?: error::class.java.simpleName
        },
    ) { uri ->
        isCopyingFile = false
        val targetBatchesFolder = audioRecorder.batchesFolder
            ?: pendingAudioCleanupFolderPath?.let { AudioBatchesFolder.importFromFolder(it, context) }
        pendingAudioCleanupFolderPath = null
        if (uri != null) {
            pendingAudioHistoryMeta?.let { (fileName, durationMs, bookmarkCount) ->
                val size = runCatching {
                    context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: 0L
                }.getOrDefault(0L)
                ExportHistoryStore.recordExport(
                    context = context,
                    item = ExportHistoryItem(
                        uriString = uri.toString(),
                        fileName = fileName,
                        mimeType = settings.audioRecorderSettings.getMimeType(),
                        isVideo = false,
                        durationMs = durationMs,
                        sizeBytes = size.coerceAtLeast(0L),
                        exportMode = AppSettings.ExportMode.ASK_EVERY_TIME.name,
                        bookmarkCount = bookmarkCount,
                    ),
                )
            }
            pendingAudioHistoryMeta = null
            if (settings.deleteRecordingsImmediately) {
                runCatching {
                    targetBatchesFolder?.deleteRecordings()
                }
            }

            if (targetBatchesFolder?.hasRecordingsAvailable() == false) {
                scope.launch {
                    dataStore.updateData {
                        it.setLastRecording(null)
                    }
                }
            }
        }
    }
    val saveVideoFile = rememberFileSaverDialog(
        mimeType = settings.videoRecorderSettings.getMimeType(),
        onCopyStart = {
            isCopyingFile = true
        },
        onError = { error ->
            isCopyingFile = false
            fileCopyErrorMessage = error.localizedMessage ?: error::class.java.simpleName
        },
    ) { uri ->
        isCopyingFile = false
        val targetBatchesFolder = videoRecorder.batchesFolder
            ?: pendingVideoCleanupFolderPath?.let { VideoBatchesFolder.importFromFolder(it, context) }
        pendingVideoCleanupFolderPath = null
        if (uri != null) {
            pendingVideoHistoryMeta?.let { (fileName, durationMs, bookmarkCount) ->
                val size = runCatching {
                    context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: 0L
                }.getOrDefault(0L)
                ExportHistoryStore.recordExport(
                    context = context,
                    item = ExportHistoryItem(
                        uriString = uri.toString(),
                        fileName = fileName,
                        mimeType = settings.videoRecorderSettings.getMimeType(),
                        isVideo = true,
                        durationMs = durationMs,
                        sizeBytes = size.coerceAtLeast(0L),
                        exportMode = AppSettings.ExportMode.ASK_EVERY_TIME.name,
                        bookmarkCount = bookmarkCount,
                    ),
                )
            }
            pendingVideoHistoryMeta = null
            if (settings.deleteRecordingsImmediately) {
                runCatching {
                    targetBatchesFolder?.deleteRecordings()
                }
            }

            if (targetBatchesFolder?.hasRecordingsAvailable() == false) {
                scope.launch {
                    dataStore.updateData {
                        it.setLastRecording(null)
                    }
                }
            }
        }
    }

    suspend fun saveAsLastRecording(
        recorder: BaseRecorderModel<RecordingInformation, *, *>
    ) {
        if (!settings.deleteRecordingsImmediately) {
            val information = recorder.recorderService?.getRecordingInformation()

            if (information == null) {
                Log.e("RecorderEventsHandler", "Recording information is null")
                return
            }

            dataStore.updateData {
                it.setLastRecording(
                    information
                )
            }
        }
    }

    val successMessage = stringResource(R.string.ui_recorder_action_save_success)
    val openFolderLabel = stringResource(R.string.ui_recorder_action_save_openFolder)
    val openFileLabel = stringResource(R.string.ui_recorder_action_save_openFile)
    val fallbackInaccessibleMessage =
        stringResource(R.string.ui_recorder_export_fallback_inaccessible)
    val fallbackPermissionMessage =
        stringResource(R.string.ui_recorder_export_fallback_permission)

    val openUri = rememberOpenUri()

    LaunchedEffect(videoRecorder.videoFallbackNotice) {
        val notice = videoRecorder.videoFallbackNotice ?: return@LaunchedEffect
        videoRecorder.videoFallbackNotice = null
        snackbarHostState.showSnackbar(
            message = notice,
            duration = SnackbarDuration.Long,
        )
    }

    fun showSnackbar() {
        scope.launch {
            snackbarHostState.showSnackbar(
                message = successMessage,
                duration = SnackbarDuration.Short,
            )
        }
    }

    fun showNoticeSnackbar(message: String) {
        scope.launch {
            snackbarHostState.showSnackbar(
                message = message,
                duration = SnackbarDuration.Long,
            )
        }
    }

    fun showExportedSnackbar(result: RecordingExporter.ExportResult.Exported) {
        scope.launch {
            val actionLabel = if (result.folderUri != null) openFolderLabel else openFileLabel
            val snackbarResult = snackbarHostState.showSnackbar(
                message = successMessage,
                actionLabel = actionLabel,
                duration = SnackbarDuration.Long,
            )

            if (snackbarResult == SnackbarResult.ActionPerformed) {
                if (result.folderUri != null) {
                    openUri(result.folderUri, null)
                } else {
                    openUri(result.uri, result.mimeType)
                }
            }
        }
    }

    fun showSnackbar(uri: Uri) {
        scope.launch {
            val result = snackbarHostState.showSnackbar(
                message = successMessage,
                actionLabel = openFolderLabel,
                duration = SnackbarDuration.Short,
            )

            if (result == SnackbarResult.ActionPerformed) {
                openUri(uri, null)
            }
        }
    }

    fun saveRecording(
        recorder: BaseRecorderModel<RecordingInformation, *, *>,
        cleanupOldFiles: Boolean = false,
        selectedFilePaths: List<String>? = null,
    ): CompletableDeferred<Unit> {
        val completer = CompletableDeferred<Unit>()

        // If processing takes this short, don't show the processing dialog
        val processingTimerJob = recorder.viewModelScope.launch(Dispatchers.Main) {
            delay(250L)
            recorder.isSaving = true
        }

        recorder.viewModelScope.launch(Dispatchers.IO) {
            try {
                if (recorder.isCurrentlyActivelyRecording) {
                    recorder.recorderService?.lockFiles()
                }

                val recording =
                    // When new recording created
                    recorder.recorderService?.getRecordingInformation()
                    // When recording is loaded from lastRecording
                        ?: settings.lastRecording
                        ?: throw IllegalStateException("No recording information available")

                val batchesFolder = when (recorder.javaClass) {
                    AudioRecorderModel::class.java -> AudioBatchesFolder.importFromFolder(
                        recording.folderPath,
                        context
                    )

                    VideoRecorderModel::class.java -> VideoBatchesFolder.importFromFolder(
                        recording.folderPath,
                        context
                    )

                    else -> throw IllegalArgumentException("Unknown recorder type: ${recorder.javaClass.name}")
                }

                val fileName = batchesFolder.getName(
                    recording.recordingStart,
                    recording.fileExtension,
                )

                batchesFolder.concatenate(
                    recording,
                    filenameFormat = settings.filenameFormat,
                    fileName = fileName,
                    onProgress = { percentage ->
                        recorder.savingProgress = percentage
                    },
                    selectedFilePaths = selectedFilePaths,
                )

                val isVideo = recorder is VideoRecorderModel
                val mimeType = if (isVideo) {
                    settings.videoRecorderSettings.getMimeType()
                } else {
                    settings.audioRecorderSettings.getMimeType()
                }

                // 导出成片
                when (batchesFolder.type) {
                    BatchesFolder.BatchType.INTERNAL -> {
                        val mergedFile = batchesFolder.asInternalGetOutputFile(fileName)
                        val exportResult = RecordingExporter.exportMergedFile(
                            context = context,
                            sourceFile = mergedFile,
                            fileName = fileName,
                            mimeType = mimeType,
                            isVideo = isVideo,
                            settings = settings,
                        )

                        when (exportResult) {
                            is RecordingExporter.ExportResult.Exported -> {
                                ExportHistoryStore.recordExport(
                                    context = context,
                                    item = ExportHistoryItem(
                                        uriString = exportResult.uri.toString(),
                                        folderUriString = exportResult.folderUri?.toString(),
                                        fileName = fileName,
                                        mimeType = mimeType,
                                        isVideo = isVideo,
                                        durationMs = recording.getFullDuration().takeIf { it > 0L },
                                        sizeBytes = mergedFile.length(),
                                        exportMode = exportResult.mode.name,
                                        bookmarkCount = recording.bookmarkedSegments.size,
                                    ),
                                )
                                showExportedSnackbar(exportResult)

                                if (settings.deleteRecordingsImmediately) {
                                    runCatching { batchesFolder.deleteRecordings() }
                                    dataStore.updateData { it.setLastRecording(null) }
                                }
                            }

                            is RecordingExporter.ExportResult.RequiresManualSave -> {
                                when (exportResult.fallbackReason) {
                                    RecordingExporter.FallbackReason.CUSTOM_FOLDER_INACCESSIBLE ->
                                        showNoticeSnackbar(fallbackInaccessibleMessage)

                                    RecordingExporter.FallbackReason.STORAGE_PERMISSION_MISSING ->
                                        showNoticeSnackbar(fallbackPermissionMessage)

                                    null -> {}
                                }
                                withContext(Dispatchers.Main) {
                                    when (batchesFolder) {
                                        is AudioBatchesFolder -> {
                                            pendingAudioCleanupFolderPath = recording.folderPath
                                            pendingAudioHistoryMeta = Triple(
                                                fileName,
                                                recording.getFullDuration().takeIf { it > 0L },
                                                recording.bookmarkedSegments.size,
                                            )
                                            saveAudioFile(mergedFile, fileName)
                                        }

                                        is VideoBatchesFolder -> {
                                            pendingVideoCleanupFolderPath = recording.folderPath
                                            pendingVideoHistoryMeta = Triple(
                                                fileName,
                                                recording.getFullDuration().takeIf { it > 0L },
                                                recording.bookmarkedSegments.size,
                                            )
                                            saveVideoFile(mergedFile, fileName)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    BatchesFolder.BatchType.CUSTOM -> {
                        showSnackbar(batchesFolder.customFolder!!.uri)

                        if (settings.deleteRecordingsImmediately) {
                            batchesFolder.deleteRecordings()
                        }
                    }

                    BatchesFolder.BatchType.MEDIA -> {
                        showSnackbar()

                        if (settings.deleteRecordingsImmediately) {
                            batchesFolder.deleteRecordings()
                        }
                    }
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                Log.e("RecorderEventsHandler", "Failed to save recording", error)
                withContext(Dispatchers.Main) {
                    recorder.saveError = error.localizedMessage ?: error::class.java.simpleName
                }
            } finally {
                withContext(NonCancellable) {
                    if (recorder.isCurrentlyActivelyRecording) {
                        recorder.recorderService?.unlockFiles(cleanupOldFiles)
                    }
                    processingTimerJob.cancel()
                    withContext(Dispatchers.Main) {
                        recorder.isSaving = false
                        recorder.savingProgress = null
                    }
                    completer.complete(Unit)
                }
            }
        }

        return completer
    }

    // Register audio recorder events
    // Absolutely no idea, but somehow on some devices the `DisposableEffect`
    // is registered twice, and THEN disposed once (AFTER being called twice),
    // which then causes the `onRecordingSave` to be in a weird state.
    // This variable is a workaround to prevent this from happening.
    var previousAudioSettings: AppSettings? = null
    DisposableEffect(settings) {
        if (previousAudioSettings == settings) {
            onDispose { }
        } else {
            previousAudioSettings = settings
            audioRecorder.onRecordingSave = { cleanupOldFiles ->
                saveRecording(audioRecorder, cleanupOldFiles)
            }
            audioRecorder.onRecordingSaveSelected = { cleanupOldFiles, selectedPaths ->
                saveRecording(audioRecorder, cleanupOldFiles, selectedPaths)
            }
            audioRecorder.onRecordingStart = {
                snackbarHostState.currentSnackbarData?.dismiss()
            }
            audioRecorder.onError = {
                scope.launch {
                    saveAsLastRecording(audioRecorder)

                    runCatching {
                        audioRecorder.stopRecording(context)
                    }
                    runCatching {
                        audioRecorder.destroyService(context)
                    }

                    showRecorderError = true
                }
            }
            audioRecorder.onBatchesFolderNotAccessible = {
                scope.launch {
                    showBatchesInaccessibleError = true

                    runCatching {
                        audioRecorder.stopRecording(context)
                    }
                    runCatching {
                        audioRecorder.destroyService(context)
                    }
                }
            }

            onDispose {
                audioRecorder.onRecordingSave = {
                    throw NotImplementedError("onRecordingSave should not be called now")
                }
                audioRecorder.onError = {}
            }
        }
    }

    // Register video recorder events
    var previousVideoSettings: AppSettings? = null
    DisposableEffect(settings) {
        if (previousVideoSettings == settings) {
            onDispose { }
        } else {
            previousVideoSettings = settings
            Log.i("Alibi", "===== Registering videoRecorder events $videoRecorder")
            videoRecorder.onRecordingSave = { cleanupOldFiles ->
                saveRecording(videoRecorder, cleanupOldFiles)
            }
            videoRecorder.onRecordingSaveSelected = { cleanupOldFiles, selectedPaths ->
                saveRecording(videoRecorder, cleanupOldFiles, selectedPaths)
            }
            videoRecorder.onRecordingStart = {
                snackbarHostState.currentSnackbarData?.dismiss()
            }
            videoRecorder.onError = {
                scope.launch {
                    saveAsLastRecording(videoRecorder)

                    runCatching {
                        videoRecorder.stopRecording(context)
                    }
                    runCatching {
                        videoRecorder.destroyService(context)
                    }

                    showRecorderError = true
                }
            }
            videoRecorder.onBatchesFolderNotAccessible = {
                scope.launch {
                    showBatchesInaccessibleError = true

                    runCatching {
                        videoRecorder.stopRecording(context)
                    }
                    runCatching {
                        videoRecorder.destroyService(context)
                    }
                }
            }

            onDispose {
                Log.i("Alibi", "===== Disposing videoRecorder events")
                videoRecorder.onRecordingSave = {
                    throw NotImplementedError("onRecordingSave should not be called now")
                }
                videoRecorder.onError = {}
            }
        }
    }

    val isSaving = audioRecorder.isSaving || videoRecorder.isSaving || isCopyingFile
    val savingProgress = when {
        isCopyingFile -> null
        audioRecorder.isSaving -> audioRecorder.savingProgress
        videoRecorder.isSaving -> videoRecorder.savingProgress
        else -> null
    }
    val activeSaveError = audioRecorder.saveError ?: videoRecorder.saveError ?: fileCopyErrorMessage

    if (isSaving)
        RecorderProcessingDialog(
            progress = savingProgress,
        )

    if (showBatchesInaccessibleError)
        BatchesInaccessibleDialog(
            onClose = {
                showBatchesInaccessibleError = false
            },
        )
    else if (activeSaveError != null)
        SaveErrorDialog(
            errorDetail = activeSaveError,
            onClose = {
                audioRecorder.saveError = null
                videoRecorder.saveError = null
                fileCopyErrorMessage = null
            },
        )
    else if (showRecorderError)
        RecorderErrorDialog(
            onClose = {
                showRecorderError = false
            },
        )
}
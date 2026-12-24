package app.camera.alibi.services

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Range
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.DynamicRange
import androidx.camera.core.TorchState
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileDescriptorOutputOptions
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.PendingRecording
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import app.camera.alibi.NotificationHelper
import app.camera.alibi.R
import app.camera.alibi.db.RecordingInformation
import app.camera.alibi.db.VideoRecorderSettings
import app.camera.alibi.enums.RecorderState
import app.camera.alibi.helpers.BatchesFolder
import app.camera.alibi.helpers.CameraCapabilitiesProbe
import app.camera.alibi.helpers.VideoBatchesFolder
import app.camera.alibi.helpers.VideoRecordingPlanner
import app.camera.alibi.ui.SUPPORTS_SAVING_VIDEOS_IN_CUSTOM_FOLDERS
import app.camera.alibi.ui.SUPPORTS_SCOPED_STORAGE
import app.camera.alibi.ui.utils.PermissionHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.properties.Delegates

class VideoRecorderService :
    IntervalRecorderService<RecordingInformation, VideoBatchesFolder>() {
    override var batchesFolder = VideoBatchesFolder.viaInternalFolder(this)
    override val runtimeKind = RecorderRuntimeState.ActiveKind.VIDEO

    private val job = SupervisorJob()
    private val scope = CoroutineScope(Dispatchers.IO + job)
    private val recordingMutex = Mutex()
    private val recordingEventExecutor = Executors.newSingleThreadExecutor()

    private var camera: Camera? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var videoCapture: VideoCapture<Recorder>? = null

    @Volatile
    private var activeRecording: Recording? = null

    // Used to listen and check if the camera is available
    private var _cameraAvailableListener = CompletableDeferred<Unit>()

    @Volatile
    private var activeRecordingFinalizer: CompletableDeferred<Unit>? = null

    // Absolute last completer that can be awaited to ensure that the camera is closed
    private var _cameraCloserListener = CompletableDeferred<Unit>()

    private lateinit var selectedCamera: CameraSelector
    private var requestedLensFacing: Int = CameraSelector.LENS_FACING_BACK
    private var enableAudio by Delegates.notNull<Boolean>()

    @Volatile
    private var activeEngine: VideoRecordingPlanner.EngineType = VideoRecordingPlanner.EngineType.CAMERAX

    @Volatile
    private var activeStabilization: VideoRecordingPlanner.AppliedStabilization =
        VideoRecordingPlanner.AppliedStabilization.NONE
    private var camera2Engine: Camera2VideoEngine? = null
    private var fmp4Engine: FragmentedMp4VideoEngine? = null
    private var usingFmp4Engine: Boolean = false

    @Volatile
    private var activeCamera2SegmentFile: File? = null

    private var activeCameraId: String? = null
    private var cameraStateLiveData: LiveData<CameraState>? = null
    private var hasCameraBeenOpen = false

    @Volatile
    private var isCameraPreempted = false

    @Volatile
    private var isReconnecting = false

    @Volatile
    private var isClosingCamera = false

    private var reconnectJob: Job? = null
    private var preemptedProbeJob: Job? = null
    private var pendingOpenDeferred: CompletableDeferred<Boolean>? = null
    private var availabilityCallback: CameraManager.AvailabilityCallback? = null
    private val unavailableCameraIds = ConcurrentHashMap.newKeySet<String>()
    private val baselineUnavailableIds = ConcurrentHashMap.newKeySet<String>()
    private var baselineCaptured = false

    var onCameraControlAvailable = {}
    var activeVideoSpecSummary: String? = null
        private set
    var lastFallbackNotice: String? = null
        private set
    var onVideoSpecResolved: ((summary: String, fallbackNotice: String?) -> Unit)? = null

    @Volatile
    private var hasVerifiedActualSpec = false

    var cameraControl: VideoTorchControl? = null
        private set

    private val cameraStateObserver = Observer<CameraState> { cameraState ->
        val error = cameraState.error
        if (cameraState.type == CameraState.Type.OPEN && error == null) {
            hasCameraBeenOpen = true
            pendingOpenDeferred?.complete(true)
            return@Observer
        }

        val isPreemptionError = error != null && (
            error.code == CameraState.ERROR_CAMERA_IN_USE ||
                error.code == CameraState.ERROR_MAX_CAMERAS_IN_USE ||
                error.code == CameraState.ERROR_OTHER_RECOVERABLE_ERROR ||
                error.code == CameraState.ERROR_CAMERA_DISABLED
            )

        // 正在探测重连时，若仍被占用或关闭则立即判定重连失败并保持静默，避免通知来回闪烁
        if (isReconnecting) {
            if (
                isPreemptionError ||
                cameraState.type == CameraState.Type.CLOSED ||
                (cameraState.type == CameraState.Type.PENDING_OPEN && error != null)
            ) {
                pendingOpenDeferred?.complete(false)
            }
            return@Observer
        }

        if (state != RecorderState.RECORDING || isClosingCamera) {
            return@Observer
        }

        // CameraX 被外部应用抢占时通常会从 OPEN 进入 CLOSING / PENDING_OPEN（并不一定触发 CLOSED）
        val isUnexpectedDisconnect = hasCameraBeenOpen && (
            cameraState.type == CameraState.Type.CLOSING ||
                cameraState.type == CameraState.Type.CLOSED ||
                cameraState.type == CameraState.Type.PENDING_OPEN
            )

        if (isPreemptionError || isUnexpectedDisconnect) {
            onCameraPreempted("CameraState type=${cameraState.type}, error=${error?.code}")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "init") {
            val cameraIdExtra = intent.getIntExtra("cameraID", CameraSelector.LENS_FACING_BACK)
            requestedLensFacing = cameraIdExtra
            selectedCamera = CameraSelector.Builder().requireLensFacing(cameraIdExtra).build()
            enableAudio = intent.getBooleanExtra("enableAudio", true)
        }

        return super.onStartCommand(intent, flags, startId)
    }

    override fun start() {
        isClosingCamera = false
        isCameraPreempted = false
        isReconnecting = false
        hasCameraBeenOpen = false
        baselineCaptured = false
        baselineUnavailableIds.clear()
        pendingOpenDeferred?.cancel()
        pendingOpenDeferred = null
        activeRecording = null
        activeRecordingFinalizer = null
        activeCamera2SegmentFile = null
        activeEngine = VideoRecordingPlanner.EngineType.CAMERAX
        activeStabilization = VideoRecordingPlanner.AppliedStabilization.NONE
        activeVideoSpecSummary = null
        lastFallbackNotice = null
        hasVerifiedActualSpec = false
        camera2Engine?.close()
        camera2Engine = null
        fmp4Engine?.close()
        fmp4Engine = null
        usingFmp4Engine = false
        _cameraAvailableListener = CompletableDeferred()
        _cameraCloserListener = CompletableDeferred()
        super.start()

        registerCameraAvailabilityCallback()

        scope.launch {
            delay(80L)
            baselineUnavailableIds.addAll(unavailableCameraIds)
            baselineCaptured = true
            openCamera()
        }
    }

    override suspend fun stop() {
        isClosingCamera = true
        preemptedProbeJob?.cancel()
        reconnectJob?.cancel()
        super.stop()

        recordingMutex.withLock {
            stopActiveRecordingAndAwaitLocked()
        }

        unregisterCameraAvailabilityCallback()
        closeCamera()

        withTimeoutOrNull(CAMERA_CLOSE_TIMEOUT) {
            _cameraCloserListener.await()
        }
        job.cancelChildren()
    }

    override fun onDestroy() {
        isClosingCamera = true
        preemptedProbeJob?.cancel()
        reconnectJob?.cancel()
        unregisterCameraAvailabilityCallback()
        camera2Engine?.close()
        camera2Engine = null
        fmp4Engine?.close()
        fmp4Engine = null
        usingFmp4Engine = false
        job.cancel()
        recordingEventExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun pause() {
        super.pause()
        preemptedProbeJob?.cancel()
        reconnectJob?.cancel()

        scope.launch {
            recordingMutex.withLock {
                stopActiveRecordingAndAwaitLocked()
            }
        }
    }

    override fun resume() {
        super.resume()
        if (isCameraPreempted) {
            scheduleReconnect(delayMs = 0L)
        }
    }

    override fun resolveForegroundServiceType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (enableAudio)
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            else
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        } else {
            0
        }

    override fun startForegroundService() {
        ServiceCompat.startForeground(
            this,
            NotificationHelper.RECORDER_CHANNEL_NOTIFICATION_ID,
            getNotificationHelper().buildStartingNotification(),
            resolveForegroundServiceType(),
        )
    }

    override fun startNewCycle() {
        startNewCycleInternal()
    }

    override suspend fun startNewCycleAndAwait() {
        startNewCycleInternal()?.join()
    }

    private fun startNewCycleInternal(): Job? {
        if (isCameraPreempted || isClosingCamera || state != RecorderState.RECORDING) {
            return null
        }

        super.startNewCycle()
        val cycleCounter = counter

        return scope.launch {
            if (!_cameraAvailableListener.isCompleted) {
                _cameraAvailableListener.await()
            }

            recordingMutex.withLock {
                if (state != RecorderState.RECORDING || isCameraPreempted || isClosingCamera) {
                    return@withLock
                }

                stopActiveRecordingAndAwaitLocked()
                startSegmentRecordingLocked(cycleCounter)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun startSegmentRecordingLocked(cycleCounter: Long) {
        if (usingFmp4Engine && fmp4Engine != null) {
            val engine = fmp4Engine!!
            val outputFile = batchesFolder.asInternalGetFile(
                cycleCounter,
                settings.videoRecorderSettings.fileExtension,
            ).apply {
                parentFile?.mkdirs()
                createNewFile()
            }
            activeCamera2SegmentFile = outputFile
            markSegmentStarted()
            val started = engine.startSegment(outputFile)
            if (!started) {
                markSegmentEnded(0L)
                runCatching { outputFile.delete() }
                activeCamera2SegmentFile = null
                if (state == RecorderState.RECORDING && !isClosingCamera && !isReconnecting) {
                    Log.w(TAG, "fMP4 segment failed to start, falling back to CameraX")
                    engine.close()
                    fmp4Engine = null
                    usingFmp4Engine = false
                    val fallbackPlan = VideoRecordingPlanner.PlannedVideoConfig(
                        engine = VideoRecordingPlanner.EngineType.CAMERAX,
                        targetQualityKey = "HIGHEST",
                        camera2Resolution = null,
                        fpsMatch = VideoRecordingPlanner.FpsMatchResult(
                            selectedRange = null,
                            effectiveUpperFps = null,
                            kind = VideoRecordingPlanner.FpsMatchKind.AUTO,
                        ),
                        effectiveVideoBitRate = null,
                        usedCamera2Unlock = false,
                        useHighSpeedSession = false,
                        needsFallbackNotice = true,
                    )
                    runCatching {
                        bindCameraXUseCases(fallbackPlan, capability = null, forceSafeFallback = true)
                        startSegmentRecordingLocked(cycleCounter)
                    }.onFailure { err ->
                        Log.e(TAG, "CameraX fallback after fMP4 failure also failed", err)
                        onError()
                    }
                }
            }
            return
        }

        if (activeEngine == VideoRecordingPlanner.EngineType.CAMERA2_HIGH_SPEC) {
            val engine = camera2Engine ?: return
            val outputFile = batchesFolder.asInternalGetFile(
                cycleCounter,
                settings.videoRecorderSettings.fileExtension,
            ).apply {
                parentFile?.mkdirs()
                createNewFile()
            }
            activeCamera2SegmentFile = outputFile
            markSegmentStarted()
            val started = engine.startSegment(outputFile)
            if (!started) {
                markSegmentEnded(0L)
                runCatching { outputFile.delete() }
                activeCamera2SegmentFile = null
                if (state == RecorderState.RECORDING && !isClosingCamera && !isReconnecting) {
                    Log.w(TAG, "Camera2 segment failed to start, attempting CameraX fallback")
                    engine.close()
                    camera2Engine = null
                    activeEngine = VideoRecordingPlanner.EngineType.CAMERAX
                    val fallbackPlan = VideoRecordingPlanner.PlannedVideoConfig(
                        engine = VideoRecordingPlanner.EngineType.CAMERAX,
                        targetQualityKey = "HIGHEST",
                        camera2Resolution = null,
                        fpsMatch = VideoRecordingPlanner.FpsMatchResult(
                            selectedRange = null,
                            effectiveUpperFps = null,
                            kind = VideoRecordingPlanner.FpsMatchKind.AUTO,
                        ),
                        effectiveVideoBitRate = null,
                        usedCamera2Unlock = false,
                        useHighSpeedSession = false,
                        needsFallbackNotice = true,
                    )
                    runCatching {
                        bindCameraXUseCases(fallbackPlan, capability = null, forceSafeFallback = true)
                        startSegmentRecordingLocked(cycleCounter)
                    }.onFailure { err ->
                        Log.e(TAG, "CameraX fallback after Camera2 segment failure also failed", err)
                        onError()
                    }
                }
            }
            return
        }

        val capture = videoCapture ?: return
        val (pendingRecording, outputFile) = prepareVideoRecording(capture, cycleCounter)
        val finalizer = CompletableDeferred<Unit>()
        activeRecordingFinalizer = finalizer

        // 使用后台单线程执行器接收 VideoRecordEvent，避免在 onTaskRemoved 主线程阻塞等待时发生死锁
        activeRecording = pendingRecording.start(recordingEventExecutor) { event ->
            if (event is VideoRecordEvent.Start) {
                markSegmentStarted()
            } else if (event is VideoRecordEvent.Finalize) {
                val recordedMs = event.recordingStats.recordedDurationNanos / 1_000_000L
                val isValidSegment = !(event.hasError() && event.error != VideoRecordEvent.Finalize.ERROR_NONE &&
                    (event.error == VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA ||
                        (outputFile != null && !batchesFolder.isValidBatchFile(outputFile))))
                markSegmentEnded(if (isValidSegment) recordedMs else 0L)

                finalizer.complete(Unit)
                if (activeRecordingFinalizer === finalizer) {
                    activeRecording = null
                    activeRecordingFinalizer = null
                }

                if (isValidSegment && outputFile != null) {
                    verifyAndSyncActualSegmentSpec(outputFile)
                }

                if (event.hasError() && event.error != VideoRecordEvent.Finalize.ERROR_NONE) {
                    Log.w(
                        TAG,
                        "Video segment $cycleCounter finalized with error=${event.error}, cause=${event.cause?.message}"
                    )

                    if (
                        event.error == VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA ||
                        (outputFile != null && !batchesFolder.isValidBatchFile(outputFile))
                    ) {
                        Log.w(TAG, "Deleting invalid/unfinalized video segment: ${outputFile?.name}")
                        runCatching { outputFile?.delete() }
                    }

                    if (
                        state == RecorderState.RECORDING &&
                        !isClosingCamera &&
                        !isReconnecting &&
                        (event.error == VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE ||
                            event.error == VideoRecordEvent.Finalize.ERROR_RECORDER_ERROR)
                    ) {
                        onCameraPreempted("VideoRecordEvent.Finalize error=${event.error}")
                    }
                }
            }
        }
    }

    private suspend fun stopActiveRecordingAndAwaitLocked() {
        if (usingFmp4Engine && fmp4Engine != null) {
            val engine = fmp4Engine!!
            val segmentFile = activeCamera2SegmentFile
            activeCamera2SegmentFile = null
            val finalizedFile = engine.stopActiveSegment() ?: segmentFile
            if (finalizedFile != null && !batchesFolder.isValidBatchFile(finalizedFile)) {
                Log.w(TAG, "Deleting invalid fMP4 video segment: ${finalizedFile.name}")
                runCatching { finalizedFile.delete() }
                markSegmentEnded(0L)
            } else {
                val measuredMs = finalizedFile?.let { batchesFolder.measureFileDurationMs(it) }
                markSegmentEnded(measuredMs)
                if (finalizedFile != null) {
                    verifyAndSyncActualSegmentSpec(finalizedFile)
                }
            }
            return
        }

        if (activeEngine == VideoRecordingPlanner.EngineType.CAMERA2_HIGH_SPEC) {
            val engine = camera2Engine
            val segmentFile = activeCamera2SegmentFile
            activeCamera2SegmentFile = null
            if (engine != null) {
                val finalizedFile = engine.stopActiveSegment() ?: segmentFile
                if (finalizedFile != null && !batchesFolder.isValidBatchFile(finalizedFile)) {
                    Log.w(TAG, "Deleting invalid Camera2 video segment: ${finalizedFile.name}")
                    runCatching { finalizedFile.delete() }
                    markSegmentEnded(0L)
                } else {
                    val measuredMs = finalizedFile?.let { batchesFolder.measureFileDurationMs(it) }
                    markSegmentEnded(measuredMs)
                    if (finalizedFile != null) {
                        verifyAndSyncActualSegmentSpec(finalizedFile)
                    }
                }
            }
            return
        }

        val recording = activeRecording
        val finalizer = activeRecordingFinalizer
        activeRecording = null
        activeRecordingFinalizer = null

        if (recording != null) {
            runCatching { recording.stop() }
        }
        if (finalizer != null && !finalizer.isCompleted) {
            withTimeoutOrNull(CAMERA_CLOSE_TIMEOUT) {
                finalizer.await()
            }
        }
    }

    private fun buildQualitySelectorForKey(qualityKey: String?): QualitySelector {
        val targetQuality = qualityKey?.let { VideoRecorderSettings.QUALITY_NAME_QUALITY_MAP[it] }
            ?: Quality.HIGHEST
        val fallbackStart = if (targetQuality == Quality.HIGHEST) Quality.FHD else targetQuality
        return QualitySelector.from(
            targetQuality,
            FallbackStrategy.lowerQualityOrHigherThan(fallbackStart),
        )
    }

    private fun buildRecorder(
        qualityKey: String?,
        effectiveBitRate: Int?,
    ) = Recorder.Builder()
        .setQualitySelector(buildQualitySelectorForKey(qualityKey))
        .apply {
            if (effectiveBitRate != null) {
                setTargetVideoEncodingBitRate(effectiveBitRate)
            }
        }
        .build()

    @OptIn(ExperimentalCamera2Interop::class)
    private fun buildVideoCapture(
        recorder: Recorder,
        fpsRange: VideoRecordingPlanner.FpsRange?,
        appliedStabilization: VideoRecordingPlanner.AppliedStabilization,
        supportsCameraXStabilization: Boolean,
        supportsOis: Boolean,
        explicitlyOff: Boolean,
    ) = VideoCapture.Builder(recorder)
        .apply {
            if (fpsRange != null) {
                setTargetFrameRate(Range(fpsRange.lower, fpsRange.upper))
            }
            when (appliedStabilization) {
                VideoRecordingPlanner.AppliedStabilization.EIS -> {
                    if (supportsCameraXStabilization) {
                        setVideoStabilizationEnabled(true)
                    } else {
                        Camera2Interop.Extender(this).apply {
                            setCaptureRequestOption(
                                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                                CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON,
                            )
                            if (supportsOis) {
                                setCaptureRequestOption(
                                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                                    CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF,
                                )
                            }
                        }
                    }
                }

                VideoRecordingPlanner.AppliedStabilization.PREVIEW_EIS -> {
                    val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
                    } else {
                        CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                    }
                    Camera2Interop.Extender(this).apply {
                        setCaptureRequestOption(
                            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                            mode,
                        )
                        if (supportsOis) {
                            setCaptureRequestOption(
                                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                                CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF,
                            )
                        }
                    }
                }

                VideoRecordingPlanner.AppliedStabilization.OIS -> {
                    Camera2Interop.Extender(this).apply {
                        setCaptureRequestOption(
                            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                            CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
                        )
                        setCaptureRequestOption(
                            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                            CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON,
                        )
                    }
                }

                VideoRecordingPlanner.AppliedStabilization.NONE -> {
                    if (explicitlyOff) {
                        Camera2Interop.Extender(this).apply {
                            setCaptureRequestOption(
                                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                                CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
                            )
                            if (supportsOis) {
                                setCaptureRequestOption(
                                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                                    CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF,
                                )
                            }
                        }
                    }
                }
            }
        }
        .build()

    @OptIn(ExperimentalCamera2Interop::class)
    private suspend fun bindCameraUseCases() {
        val provider = cameraProvider ?: withContext(Dispatchers.IO) {
            ProcessCameraProvider.getInstance(this@VideoRecorderService).get()
        }.also { cameraProvider = it }

        val capability = CameraCapabilitiesProbe.probeForSelector(
            context = this@VideoRecorderService,
            cameraProvider = provider,
            selector = selectedCamera,
            requestedLensFacing = requestedLensFacing,
        )

        val videoSettings = settings.videoRecorderSettings
        val stabilizationMode = videoSettings.stabilizationMode
        val plan = VideoRecordingPlanner.planRecordingConfig(
            requestedQualityKey = videoSettings.quality,
            requestedFps = videoSettings.targetFrameRate,
            requestedBitRate = videoSettings.targetedVideoBitRate,
            cameraXSupportedQualities = capability?.cameraXQualityKeys ?: emptySet(),
            cameraXFpsRanges = capability?.cameraXFpsRanges ?: emptyList(),
            cameraXQualityMaxFpsMap = capability?.cameraXQualityMaxFpsMap ?: emptyMap(),
            camera2Sizes = capability?.camera2Sizes ?: emptyList(),
            camera2FpsRanges = capability?.camera2FpsRanges ?: emptyList(),
            camera2MaxFpsForSize = { res -> capability?.maxFpsForResolution(res) },
            camera2HighSpeedMap = capability?.camera2HighSpeedMap ?: emptyMap(),
        )

        var camera2OpenFailed = false
        // Phase 4: 防强杀 fMP4 模式（每 1.5s 写入 fragment 索引）
        if (
            videoSettings.enableCrashSafeFmp4 &&
            batchesFolder.type == BatchesFolder.BatchType.INTERNAL &&
            capability != null &&
            !plan.useHighSpeedSession
        ) {
            unbindVideoCaptureOnMain()
            camera2Engine?.close()
            camera2Engine = null
            fmp4Engine?.close()
            fmp4Engine = null

            val chosenRes = plan.camera2Resolution
                ?: VideoRecordingPlanner.selectBestCamera2Size(videoSettings.quality, capability.camera2Sizes)
                ?: VideoRecordingPlanner.VideoResolution(1920, 1080)
            val fmp4MaxFps = capability.maxFpsForResolution(chosenRes)
            val fmp4FpsMatch = VideoRecordingPlanner.selectBestFpsRange(
                targetFps = videoSettings.targetFrameRate,
                supportedRanges = capability.camera2FpsRanges,
                maxResolutionFps = fmp4MaxFps,
            )
            val fmp4EffectiveFps = fmp4FpsMatch.effectiveUpperFps ?: fmp4MaxFps?.coerceAtMost(30) ?: 30
            val fmp4BitRate = VideoRecordingPlanner.recommendVideoBitRate(
                width = chosenRes.width,
                height = chosenRes.height,
                fps = fmp4EffectiveFps,
                configuredBitRate = videoSettings.targetedVideoBitRate,
            )

            val fmp4 = FragmentedMp4VideoEngine(this@VideoRecorderService)
            val opened = fmp4.open(
                cameraId = capability.cameraId,
                resolution = chosenRes,
                fpsRange = fmp4FpsMatch.selectedRange,
                videoBitRate = fmp4BitRate,
                enableAudio = enableAudio,
                stabilizationMode = stabilizationMode,
                onPreempted = { reason -> onCameraPreempted(reason) },
                onFatalError = { reason ->
                    Log.e(TAG, "fMP4 fatal error: $reason")
                    onError()
                },
            )
            if (opened) {
                fmp4Engine = fmp4
                usingFmp4Engine = true
                activeStabilization = fmp4.activeStabilization
                activeCameraId = capability.cameraId
                hasCameraBeenOpen = true
                val specLabel = buildSpecLabel(
                    width = chosenRes.width,
                    height = chosenRes.height,
                    fps = fmp4EffectiveFps,
                )
                val requestedMinShortSide = when (videoSettings.quality) {
                    "UHD" -> 2160
                    "FHD" -> 1080
                    "HD" -> 720
                    else -> 0
                }
                val resolutionDowngraded = requestedMinShortSide > 0 &&
                    minOf(chosenRes.width, chosenRes.height) < requestedMinShortSide
                val fpsDowngraded = videoSettings.targetFrameRate != null &&
                    fmp4EffectiveFps < videoSettings.targetFrameRate
                val fallbackNotice = if (resolutionDowngraded || fpsDowngraded) {
                    buildFallbackNoticeText(specLabel)
                } else {
                    null
                }
                updateResolvedVideoSpec(
                    getString(R.string.ui_videoRecorder_spec_active_fmp4, specLabel),
                    fallbackNotice,
                )
                withContext(Dispatchers.Main) {
                    cameraControl = fmp4.torchControl.also { it.init() }
                    onCameraControlAvailable()
                }
                return
            } else {
                fmp4.close()
                usingFmp4Engine = false
                Log.w(TAG, "fMP4 engine failed to open, falling back to Camera2/CameraX")
            }
        }

        if (
            plan.engine == VideoRecordingPlanner.EngineType.CAMERA2_HIGH_SPEC &&
            capability != null &&
            plan.camera2Resolution != null
        ) {
            unbindVideoCaptureOnMain()
            val engine = Camera2VideoEngine(this@VideoRecorderService)
            val opened = engine.open(
                cameraId = capability.cameraId,
                resolution = plan.camera2Resolution,
                fpsRange = plan.fpsMatch.selectedRange,
                videoBitRate = plan.effectiveVideoBitRate ?: 60_000_000,
                enableAudio = enableAudio,
                useHighSpeedSession = false,
                targetFrameRate = plan.fpsMatch.effectiveUpperFps,
                stabilizationMode = stabilizationMode,
                onPreempted = { reason -> onCameraPreempted(reason) },
                onFatalError = { reason ->
                    Log.e(TAG, "Camera2 fatal error: $reason")
                    onError()
                },
            )

            if (opened) {
                activeEngine = VideoRecordingPlanner.EngineType.CAMERA2_HIGH_SPEC
                activeStabilization = engine.activeStabilization
                camera2Engine = engine
                activeCameraId = capability.cameraId
                hasCameraBeenOpen = true

                val specLabel = buildSpecLabel(
                    width = plan.camera2Resolution.width,
                    height = plan.camera2Resolution.height,
                    fps = plan.fpsMatch.effectiveUpperFps ?: capability.camera24kMaxFps ?: 30,
                )
                val summary = getString(R.string.ui_videoRecorder_spec_active_camera2, specLabel)
                val fallbackNotice = if (plan.needsFallbackNotice) {
                    buildFallbackNoticeText(specLabel)
                } else {
                    null
                }
                updateResolvedVideoSpec(summary, fallbackNotice)

                withContext(Dispatchers.Main) {
                    cameraControl = engine.torchControl.also { it.init() }
                    onCameraControlAvailable()
                }
                return
            } else {
                engine.close()
                camera2OpenFailed = true
                Log.w(TAG, "Camera2 high-spec open failed for ${capability.cameraId}, falling back to CameraX")
            }
        }

        bindCameraXUseCases(
            plan = plan,
            capability = capability,
            forceSafeFallback = camera2OpenFailed,
        )
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private suspend fun bindCameraXUseCases(
        plan: VideoRecordingPlanner.PlannedVideoConfig,
        capability: CameraCapabilitiesProbe.CameraCapabilityInfo?,
        forceSafeFallback: Boolean,
    ) {
        val provider = cameraProvider ?: withContext(Dispatchers.IO) {
            ProcessCameraProvider.getInstance(this@VideoRecorderService).get()
        }.also { cameraProvider = it }

        activeEngine = VideoRecordingPlanner.EngineType.CAMERAX
        camera2Engine?.close()
        camera2Engine = null
        fmp4Engine?.close()
        fmp4Engine = null
        usingFmp4Engine = false

        var didBindFallbackRetry = false
        val requestedStabilizationMode = settings.videoRecorderSettings.stabilizationMode
        val explicitlyOff = requestedStabilizationMode == VideoRecorderSettings.StabilizationMode.OFF
        val supportsCameraXStabilization = capability?.supportsCameraXStabilization == true
        val supportsOis = capability?.supportsCamera2Ois == true
        val primaryStabilization = VideoRecordingPlanner.resolveStabilization(
            requestedMode = requestedStabilizationMode,
            supportsVideoEis = supportsCameraXStabilization || capability?.supportsCamera2VideoEis == true,
            supportsPreviewEis = capability?.supportsCamera2PreviewEis == true,
            supportsOis = supportsOis,
        )
        var resolvedStabilization = primaryStabilization

        withContext(Dispatchers.Main) {
            cameraStateLiveData?.removeObserver(cameraStateObserver)
            cameraStateLiveData = null

            videoCapture?.let { existingCapture ->
                runCatching { provider.unbind(existingCapture) }
            }

            hasCameraBeenOpen = false

            var boundCamera: Camera
            var boundVideoCapture: VideoCapture<Recorder>

            val effectiveQualityKey = if (forceSafeFallback && plan.targetQualityKey == null) {
                "HIGHEST"
            } else {
                plan.targetQualityKey
            }
            val effectiveFpsRange = if (forceSafeFallback) {
                // Camera2 高规/高速通路失败后回退 CameraX 时不再强传高帧率，优先保住分辨率
                null
            } else {
                plan.fpsMatch.selectedRange
            }
            val effectiveBitRate = if (forceSafeFallback) null else plan.effectiveVideoBitRate

            try {
                val recorder = buildRecorder(
                    qualityKey = effectiveQualityKey,
                    effectiveBitRate = effectiveBitRate,
                )
                val candidateCapture = buildVideoCapture(
                    recorder = recorder,
                    fpsRange = effectiveFpsRange,
                    appliedStabilization = primaryStabilization,
                    supportsCameraXStabilization = supportsCameraXStabilization,
                    supportsOis = supportsOis,
                    explicitlyOff = explicitlyOff,
                )
                boundCamera = provider.bindToLifecycle(
                    this@VideoRecorderService,
                    selectedCamera,
                    candidateCapture,
                )
                boundVideoCapture = candidateCapture
            } catch (bindError: Exception) {
                if (bindError is CancellationException) throw bindError
                val isEisAttempt =
                    primaryStabilization == VideoRecordingPlanner.AppliedStabilization.EIS ||
                        primaryStabilization == VideoRecordingPlanner.AppliedStabilization.PREVIEW_EIS
                if (isEisAttempt) {
                    val downgradedStabilization = if (supportsOis) {
                        VideoRecordingPlanner.AppliedStabilization.OIS
                    } else {
                        VideoRecordingPlanner.AppliedStabilization.NONE
                    }
                    Log.w(
                        TAG,
                        "Primary CameraX bind failed with stabilization=$primaryStabilization (${bindError.message}), retrying with $downgradedStabilization",
                    )
                    try {
                        val recorder = buildRecorder(
                            qualityKey = effectiveQualityKey,
                            effectiveBitRate = effectiveBitRate,
                        )
                        val retryCapture = buildVideoCapture(
                            recorder = recorder,
                            fpsRange = effectiveFpsRange,
                            appliedStabilization = downgradedStabilization,
                            supportsCameraXStabilization = false,
                            supportsOis = supportsOis,
                            explicitlyOff = explicitlyOff,
                        )
                        boundCamera = provider.bindToLifecycle(
                            this@VideoRecorderService,
                            selectedCamera,
                            retryCapture,
                        )
                        boundVideoCapture = retryCapture
                        resolvedStabilization = downgradedStabilization
                    } catch (retryError: Exception) {
                        if (retryError is CancellationException) throw retryError
                        Log.w(TAG, "CameraX bind retry after stabilization downgrade failed (${retryError.message}), retrying safe fallback")
                        didBindFallbackRetry = true
                        resolvedStabilization = VideoRecordingPlanner.AppliedStabilization.NONE
                        val fallbackRecorder = buildRecorder(
                            qualityKey = "HIGHEST",
                            effectiveBitRate = null,
                        )
                        val fallbackCapture = buildVideoCapture(
                            recorder = fallbackRecorder,
                            fpsRange = null,
                            appliedStabilization = VideoRecordingPlanner.AppliedStabilization.NONE,
                            supportsCameraXStabilization = false,
                            supportsOis = supportsOis,
                            explicitlyOff = explicitlyOff,
                        )
                        boundCamera = provider.bindToLifecycle(
                            this@VideoRecorderService,
                            selectedCamera,
                            fallbackCapture,
                        )
                        boundVideoCapture = fallbackCapture
                    }
                } else {
                    Log.w(TAG, "Primary CameraX bind failed (${bindError.message}), retrying safe fallback")
                    didBindFallbackRetry = true
                    resolvedStabilization = VideoRecordingPlanner.AppliedStabilization.NONE
                    val fallbackRecorder = buildRecorder(
                        qualityKey = "HIGHEST",
                        effectiveBitRate = null,
                    )
                    val fallbackCapture = buildVideoCapture(
                        recorder = fallbackRecorder,
                        fpsRange = null,
                        appliedStabilization = VideoRecordingPlanner.AppliedStabilization.NONE,
                        supportsCameraXStabilization = false,
                        supportsOis = supportsOis,
                        explicitlyOff = explicitlyOff,
                    )
                    boundCamera = provider.bindToLifecycle(
                        this@VideoRecorderService,
                        selectedCamera,
                        fallbackCapture,
                    )
                    boundVideoCapture = fallbackCapture
                }
            }

            activeStabilization = resolvedStabilization
            Log.i(
                TAG,
                "CameraX stabilization requested=$requestedStabilizationMode applied=$resolvedStabilization " +
                    "(cameraX=$supportsCameraXStabilization, ois=$supportsOis)",
            )

            videoCapture = boundVideoCapture
            camera = boundCamera
            activeCameraId = runCatching {
                Camera2CameraInfo.from(boundCamera.cameraInfo).cameraId
            }.getOrNull()

            cameraStateLiveData = boundCamera.cameraInfo.cameraState.also { liveData ->
                liveData.observe(this@VideoRecorderService, cameraStateObserver)
            }

            cameraControl = CameraControl(boundCamera).also {
                it.init()
            }

            val actualRes = runCatching {
                val videoCaps = Recorder.getVideoCapabilities(boundCamera.cameraInfo)
                val supportedQualities = videoCaps.getSupportedQualities(DynamicRange.SDR)
                val targetQuality = if (didBindFallbackRetry) {
                    Quality.HIGHEST
                } else {
                    plan.targetQualityKey?.let { VideoRecorderSettings.QUALITY_NAME_QUALITY_MAP[it] }
                        ?: Quality.HIGHEST
                }
                val resolvedQuality = when (targetQuality) {
                    Quality.HIGHEST -> supportedQualities.firstOrNull()
                    Quality.LOWEST -> supportedQualities.lastOrNull()
                    else -> if (targetQuality in supportedQualities) {
                        targetQuality
                    } else {
                        supportedQualities.firstOrNull()
                    }
                }
                resolvedQuality?.let { QualitySelector.getResolution(boundCamera.cameraInfo, it) }
            }.getOrNull()
            val resolvedWidth = actualRes?.width
                ?: VideoRecordingPlanner.qualityKeyToResolution(plan.targetQualityKey)?.width
                ?: 1920
            val resolvedHeight = actualRes?.height
                ?: VideoRecordingPlanner.qualityKeyToResolution(plan.targetQualityKey)?.height
                ?: 1080
            val resolvedFps = if (didBindFallbackRetry || forceSafeFallback) {
                capability?.cameraXQualityMaxFpsMap?.get(plan.targetQualityKey) ?: 30
            } else {
                plan.fpsMatch.effectiveUpperFps
                    ?: capability?.cameraXQualityMaxFpsMap?.get(plan.targetQualityKey)
                    ?: 30
            }
            val specLabel = buildSpecLabel(resolvedWidth, resolvedHeight, resolvedFps)
            val summary = getString(R.string.ui_videoRecorder_spec_active_camerax, specLabel)
            val fallbackNotice = if (plan.needsFallbackNotice || forceSafeFallback || didBindFallbackRetry) {
                buildFallbackNoticeText(specLabel)
            } else {
                null
            }
            updateResolvedVideoSpec(summary, fallbackNotice)

            onCameraControlAvailable()
        }
    }

    private fun formatResolutionLabel(width: Int, height: Int): String {
        val longSide = maxOf(width, height)
        val shortSide = minOf(width, height)
        return when {
            longSide >= 3840 && shortSide >= 2160 -> "4K"
            longSide >= 1920 && shortSide >= 1080 -> "1080p"
            longSide >= 1280 && shortSide >= 720 -> "720p"
            else -> "${shortSide}p"
        }
    }

    private fun buildSpecLabel(width: Int, height: Int, fps: Int): String {
        val stabSuffix = when (activeStabilization) {
            VideoRecordingPlanner.AppliedStabilization.EIS,
            VideoRecordingPlanner.AppliedStabilization.PREVIEW_EIS -> " · EIS"
            VideoRecordingPlanner.AppliedStabilization.OIS -> " · OIS"
            VideoRecordingPlanner.AppliedStabilization.NONE -> ""
        }
        return "${formatResolutionLabel(width, height)} ${fps}fps$stabSuffix"
    }

    private fun buildFallbackNoticeText(actualSpecLabel: String): String {
        val videoSettings = settings.videoRecorderSettings
        val requestedQualityLabel = when (videoSettings.quality) {
            "UHD" -> "4K"
            "FHD" -> "1080p"
            "HD" -> "720p"
            "SD" -> "480p"
            "HIGHEST" -> getString(R.string.ui_settings_value_videoQuality_values_highest)
            else -> ""
        }
        val requestedFpsLabel = videoSettings.targetFrameRate?.let { "${it}fps" } ?: ""
        val requestedLabel = listOf(requestedQualityLabel, requestedFpsLabel)
            .filter { it.isNotEmpty() }
            .joinToString(" ")
            .ifEmpty { getString(R.string.ui_settings_value_auto_label) }
        return getString(R.string.ui_videoRecorder_spec_fallback_notice, actualSpecLabel, requestedLabel)
    }

    private fun updateResolvedVideoSpec(summary: String, fallbackNotice: String?) {
        activeVideoSpecSummary = summary
        if (fallbackNotice != null) {
            lastFallbackNotice = fallbackNotice
        }
        onVideoSpecResolved?.invoke(summary, fallbackNotice)
    }

    private fun verifyAndSyncActualSegmentSpec(file: File) {
        if (hasVerifiedActualSpec) return
        val actual = batchesFolder.probeActualVideoSpec(file) ?: return
        hasVerifiedActualSpec = true

        val actualFps = actual.fps ?: 30
        val specLabel = buildSpecLabel(actual.width, actual.height, actualFps)
        val summary = when {
            usingFmp4Engine -> getString(R.string.ui_videoRecorder_spec_active_fmp4, specLabel)
            activeEngine == VideoRecordingPlanner.EngineType.CAMERA2_HIGH_SPEC ->
                getString(R.string.ui_videoRecorder_spec_active_camera2, specLabel)
            else -> getString(R.string.ui_videoRecorder_spec_active_camerax, specLabel)
        }

        val videoSettings = settings.videoRecorderSettings
        val requestedMinShortSide = when (videoSettings.quality) {
            "UHD" -> 2160
            "FHD" -> 1080
            "HD" -> 720
            else -> 0
        }
        val actualShortSide = minOf(actual.width, actual.height)
        val resolutionDowngraded = requestedMinShortSide > 0 && actualShortSide < requestedMinShortSide
        val requestedFps = videoSettings.targetFrameRate
        val fpsDowngraded = requestedFps != null && actualFps < (requestedFps - 5)

        val fallbackNotice = if ((resolutionDowngraded || fpsDowngraded) && lastFallbackNotice == null) {
            buildFallbackNoticeText(specLabel)
        } else {
            null
        }
        Log.i(TAG, "Verified first segment spec: ${actual.width}x${actual.height} @ ${actualFps}fps (engine=$activeEngine)")
        updateResolvedVideoSpec(summary, fallbackNotice)
    }

    // Open the camera.
    // Used to open it for a longer time, shouldn't be called when pausing / resuming.
    // This should only be called when starting a recording.
    private suspend fun openCamera() {
        try {
            bindCameraUseCases()
            _cameraAvailableListener.complete(Unit)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            Log.e(TAG, "Failed to open camera", error)
            _cameraAvailableListener.complete(Unit)
            onError()
        }
    }

    private suspend fun unbindVideoCaptureOnMain() {
        withContext(Dispatchers.Main) {
            cameraStateLiveData?.removeObserver(cameraStateObserver)
            cameraStateLiveData = null
            videoCapture?.let { existingCapture ->
                runCatching { cameraProvider?.unbind(existingCapture) }
            }
            videoCapture = null
            camera = null
        }
    }

    private fun onCameraPreempted(reason: String) {
        if (isCameraPreempted || isClosingCamera || isReconnecting || state != RecorderState.RECORDING) {
            return
        }
        isCameraPreempted = true
        hasCameraBeenOpen = false
        preemptedProbeJob?.cancel()
        reconnectJob?.cancel()
        Log.w(TAG, "Camera preempted by another app: $reason")

        notifyCameraPreempted()

        scope.launch {
            recordingMutex.withLock {
                stopActiveRecordingAndAwaitLocked()
                camera2Engine?.close()
                camera2Engine = null
                fmp4Engine?.close()
                fmp4Engine = null
                usingFmp4Engine = false
                // 主动解绑避免 CameraX 内部 PENDING_OPEN 与受控重连竞争
                unbindVideoCaptureOnMain()
            }
            // 解绑后若目标摄像头已空闲则立即尝试恢复；否则启动静默周期探测，应对 HyperOS 后台相机保活不释放问题
            delay(300L)
            if (
                isCameraPreempted &&
                !isReconnecting &&
                state == RecorderState.RECORDING &&
                !isClosingCamera
            ) {
                if (!isTargetCameraUnavailable()) {
                    scheduleReconnect(delayMs = 300L)
                }
                startPreemptedProbeLoop()
            }
        }
    }

    private fun hasExternalCameraInUse(): Boolean {
        val activeExternals = if (baselineCaptured) {
            unavailableCameraIds - baselineUnavailableIds
        } else {
            unavailableCameraIds.toSet()
        }
        return activeExternals.isNotEmpty()
    }

    private fun isTargetCameraUnavailable(): Boolean {
        val targetId = activeCameraId
        if (targetId != null) {
            return unavailableCameraIds.contains(targetId)
        }
        return hasExternalCameraInUse()
    }

    private fun startPreemptedProbeLoop() {
        preemptedProbeJob?.cancel()
        preemptedProbeJob = scope.launch {
            val backoffDelays = longArrayOf(1200L, 2000L, 3000L, 4000L)
            var attempt = 0
            while (isCameraPreempted && state == RecorderState.RECORDING && !isClosingCamera) {
                val waitMs = if (attempt < backoffDelays.size) backoffDelays[attempt] else 5000L
                attempt += 1
                delay(waitMs)
                if (
                    isCameraPreempted &&
                    !isReconnecting &&
                    state == RecorderState.RECORDING &&
                    !isClosingCamera
                ) {
                    // 系统相机退到桌面进入后台后，HyperOS 可能保活会话不发 onCameraAvailable；
                    // 作为 Camera 前台服务静默探测可抢回后台相机而不影响仍在前台的相机应用
                    reconnectCameraAndResume(allowProbeWhenUnavailable = true)
                }
            }
        }
    }

    private suspend fun awaitCameraOpen(timeoutMs: Long = 1500L): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        pendingOpenDeferred = deferred
        val currentState = withContext(Dispatchers.Main) { cameraStateLiveData?.value }
        if (currentState?.type == CameraState.Type.OPEN && currentState.error == null) {
            deferred.complete(true)
        } else if (currentState?.error != null) {
            deferred.complete(false)
        }
        val opened = withTimeoutOrNull(timeoutMs) { deferred.await() } ?: false
        if (pendingOpenDeferred === deferred) {
            pendingOpenDeferred = null
        }
        return opened
    }

    private fun scheduleReconnect(delayMs: Long = 500L) {
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            if (delayMs > 0L) {
                delay(delayMs)
            }
            reconnectCameraAndResume(allowProbeWhenUnavailable = false)
        }
    }

    private suspend fun reconnectCameraAndResume(allowProbeWhenUnavailable: Boolean = false) {
        recordingMutex.withLock {
            if (!isCameraPreempted || state != RecorderState.RECORDING || isClosingCamera) {
                return@withLock
            }

            if (!allowProbeWhenUnavailable && isTargetCameraUnavailable()) {
                Log.i(TAG, "Target camera $activeCameraId still unavailable, keeping preempted")
                return@withLock
            }

            isReconnecting = true
            try {
                bindCameraUseCases()
                val opened = if (usingFmp4Engine) {
                    fmp4Engine != null && hasCameraBeenOpen
                } else if (activeEngine == VideoRecordingPlanner.EngineType.CAMERA2_HIGH_SPEC) {
                    camera2Engine != null && hasCameraBeenOpen
                } else {
                    awaitCameraOpen(timeoutMs = 1500L)
                }
                if (!opened || state != RecorderState.RECORDING || isClosingCamera) {
                    Log.w(TAG, "Camera failed to reach OPEN state (opened=$opened), unbinding silently")
                    camera2Engine?.close()
                    camera2Engine = null
                    fmp4Engine?.close()
                    fmp4Engine = null
                    usingFmp4Engine = false
                    unbindVideoCaptureOnMain()
                    return@withLock
                }

                isCameraPreempted = false
                hasCameraBeenOpen = true
                preemptedProbeJob?.cancel()

                // 增量进入新分片并启动录像，确保后续分片画面正常
                super@VideoRecorderService.startNewCycle()
                startSegmentRecordingLocked(counter)
                notifyCameraReconnected()
                Log.i(TAG, "Camera reconnected and recording resumed")
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                Log.w(TAG, "Reconnect attempt failed: ${error.message}")
                camera2Engine?.close()
                camera2Engine = null
                fmp4Engine?.close()
                fmp4Engine = null
                usingFmp4Engine = false
                unbindVideoCaptureOnMain()
            } finally {
                isReconnecting = false
            }
        }
    }

    private fun registerCameraAvailabilityCallback() {
        val cameraManager = getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return
        val callback = object : CameraManager.AvailabilityCallback() {
            override fun onCameraUnavailable(cameraId: String) {
                unavailableCameraIds.add(cameraId)
                val isRelevant = activeCameraId == null || cameraId == activeCameraId
                // 只要当前录制目标相机再次被占用且处于等待恢复状态，取消尚未执行的重连探测
                if (isRelevant && isCameraPreempted && !isReconnecting) {
                    reconnectJob?.cancel()
                }
            }

            override fun onCameraAvailable(cameraId: String) {
                unavailableCameraIds.remove(cameraId)
                val isRelevant = activeCameraId == null || cameraId == activeCameraId
                if (
                    isRelevant &&
                    isCameraPreempted &&
                    !isReconnecting &&
                    state == RecorderState.RECORDING &&
                    !isClosingCamera &&
                    !isTargetCameraUnavailable()
                ) {
                    scheduleReconnect(delayMs = 500L)
                }
            }
        }
        availabilityCallback = callback
        cameraManager.registerAvailabilityCallback(callback, Handler(Looper.getMainLooper()))
    }

    private fun unregisterCameraAvailabilityCallback() {
        val callback = availabilityCallback ?: return
        availabilityCallback = null
        unavailableCameraIds.clear()
        val cameraManager = getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return
        runCatching { cameraManager.unregisterAvailabilityCallback(callback) }
    }

    @SuppressLint("MissingPermission")
    private fun notifyCameraPreempted() {
        val helper = getNotificationHelper()
        updateForegroundNotification(helper.buildCameraPreemptedNotification())

        if (!PermissionHelper.hasNotificationPermission(this)) {
            return
        }
        val manager = NotificationManagerCompat.from(this)
        helper.buildCameraPreemptedAlertNotification()?.let { alert ->
            manager.notify(NotificationHelper.RECORDER_ALERT_NOTIFICATION_ID, alert)
        }
    }

    @SuppressLint("MissingPermission")
    private fun notifyCameraReconnected() {
        val helper = getNotificationHelper()
        updateForegroundNotification(helper.buildRecordingNotification(recordingTime))

        if (!PermissionHelper.hasNotificationPermission(this)) {
            return
        }
        val manager = NotificationManagerCompat.from(this)
        helper.buildCameraReconnectedAlertNotification()?.let { alert ->
            manager.notify(NotificationHelper.RECORDER_ALERT_NOTIFICATION_ID, alert)
        }
    }

    // Close the camera
    // Used to close it finally, shouldn't be called when pausing / resuming.
    // This should only be called after recording has finished.
    private fun closeCamera() {
        camera2Engine?.close()
        camera2Engine = null
        fmp4Engine?.close()
        fmp4Engine = null
        usingFmp4Engine = false
        scope.launch(Dispatchers.Main) {
            runCatching {
                cameraStateLiveData?.removeObserver(cameraStateObserver)
                cameraStateLiveData = null
                videoCapture?.let { capture ->
                    cameraProvider?.unbind(capture)
                }
            }
            _cameraCloserListener.complete(Unit)

            cameraProvider = null
            videoCapture = null
            camera = null
            activeCameraId = null
        }
    }

    // `resume` override handled above to recover if camera was preempted while paused

    private fun getNameForMediaFile(cycleCounter: Long) =
        "${batchesFolder.mediaPrefix}$cycleCounter.${settings.videoRecorderSettings.fileExtension}"

    @SuppressLint("MissingPermission", "NewApi")
    private fun prepareVideoRecording(
        capture: VideoCapture<Recorder>,
        cycleCounter: Long,
    ): Pair<PendingRecording, File?> {
        var internalFile: File? = null
        val pending = capture.output
            .let {
                if (batchesFolder.type == BatchesFolder.BatchType.CUSTOM && SUPPORTS_SAVING_VIDEOS_IN_CUSTOM_FOLDERS) {
                    it.prepareRecording(
                        this,
                        FileDescriptorOutputOptions.Builder(
                            batchesFolder.asCustomGetParcelFileDescriptor(
                                cycleCounter,
                                settings.videoRecorderSettings.fileExtension
                            )
                        ).build()
                    )
                } else if (batchesFolder.type == BatchesFolder.BatchType.MEDIA) {
                    if (SUPPORTS_SCOPED_STORAGE) {
                        val name = getNameForMediaFile(cycleCounter)

                        it.prepareRecording(
                            this,
                            MediaStoreOutputOptions
                                .Builder(
                                    contentResolver,
                                    batchesFolder.scopedMediaContentUri,
                                )
                                .setContentValues(
                                    batchesFolder.asMediaGetScopedStorageContentValues(
                                        name
                                    )
                                )
                                .build()
                        )
                    } else {
                        val name = getNameForMediaFile(cycleCounter)
                        val legacyFile = batchesFolder.asMediaGetLegacyFile(name)
                        internalFile = legacyFile

                        it.prepareRecording(
                            this,
                            FileOutputOptions
                                .Builder(legacyFile)
                                .build()
                        )
                    }
                } else {
                    val file = batchesFolder.asInternalGetFile(
                        cycleCounter,
                        settings.videoRecorderSettings.fileExtension
                    ).apply {
                        createNewFile()
                    }
                    internalFile = file

                    it.prepareRecording(
                        this,
                        FileOutputOptions.Builder(file).build()
                    )
                }
            }
            .run {
                if (enableAudio) {
                    return@run withAudioEnabled()
                }

                this
            }

        return pending to internalFile
    }

    override fun getRecoverableRecordingInformation() =
        RecordingInformation(
            folderPath = batchesFolder.exportFolderForSettings(),
            recordingStart = recordingStart,
            maxDuration = settings.maxDuration,
            batchesAmount = batchesFolder.countBatchFiles(),
            fileExtension = settings.videoRecorderSettings.fileExtension,
            intervalDuration = settings.intervalDuration,
            type = RecordingInformation.Type.VIDEO,
            totalDurationMs = getEffectiveRecordedDurationMs()
                .coerceAtMost(settings.maxDuration)
                .takeIf { it > 0L },
            bookmarkedSegments = getBookmarkedSegmentsSnapshot(),
            bookmarks = getBookmarksSnapshot(),
        )

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // 用户从近期任务划掉界面时同步停止当前录制并等待 MP4 moov 写入与 DataStore 落盘
        if (state == RecorderState.RECORDING && !isCameraPreempted && !isClosingCamera) {
            runBlocking {
                withTimeoutOrNull(1800L) {
                    recordingMutex.withLock {
                        stopActiveRecordingAndAwaitLocked()
                    }
                    persistLastRecordingSnapshotBlocking()
                }
            }
            // 若服务未被系统强杀（例如已在多任务锁定 Alibi），无缝开启下一段继续后台录像
            if (state == RecorderState.RECORDING && !isCameraPreempted && !isClosingCamera) {
                startNewCycle()
            }
        } else if (state == RecorderState.PAUSED) {
            runBlocking {
                withTimeoutOrNull(800L) {
                    persistLastRecordingSnapshotBlocking()
                }
            }
        }
    }

    override fun getRecordingInformation(): RecordingInformation {
        val batchFiles = batchesFolder.getBatchesForFFmpeg()
        val measuredDurationMs = batchesFolder.measureTotalDurationMs(batchFiles)
            ?: getEffectiveRecordedDurationMs()
                .coerceAtMost(settings.maxDuration)
                .takeIf { it > 0L }
        return RecordingInformation(
            folderPath = batchesFolder.exportFolderForSettings(),
            recordingStart = recordingStart,
            maxDuration = settings.maxDuration,
            batchesAmount = batchFiles.size,
            fileExtension = settings.videoRecorderSettings.fileExtension,
            intervalDuration = settings.intervalDuration,
            type = RecordingInformation.Type.VIDEO,
            totalDurationMs = measuredDurationMs,
            bookmarkedSegments = getBookmarkedSegmentsSnapshot(),
            bookmarks = getBookmarksSnapshot(),
        )
    }

    companion object {
        private const val TAG = "VideoRecorderService"
        const val CAMERA_CLOSE_TIMEOUT = 20000L
    }

    class CameraControl(
        val camera: Camera,
        // Save state for optimistic updates
        override var torchEnabled: Boolean = false,
    ) : VideoTorchControl {
        override fun init() {
            torchEnabled = camera.cameraInfo.torchState.value == TorchState.ON
        }

        override fun enableTorch() {
            torchEnabled = true
            camera.cameraControl.enableTorch(true)
        }

        override fun disableTorch() {
            torchEnabled = false
            camera.cameraControl.enableTorch(false)
        }

        override fun isHardwareTorchReallyEnabled(): Boolean {
            return camera.cameraInfo.torchState.value == TorchState.ON
        }

        override fun hasTorchAvailable() = camera.cameraInfo.hasFlashUnit()
    }
}

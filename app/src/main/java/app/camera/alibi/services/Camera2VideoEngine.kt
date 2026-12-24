package app.camera.alibi.services

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.view.Display
import android.hardware.display.DisplayManager
import android.view.Surface
import app.camera.alibi.db.VideoRecorderSettings
import app.camera.alibi.helpers.VideoRecordingPlanner
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.Executor

interface VideoTorchControl {
    var torchEnabled: Boolean
    fun init()
    fun enableTorch()
    fun disableTorch()
    fun isHardwareTorchReallyEnabled(): Boolean
    fun hasTorchAvailable(): Boolean
}

internal fun applyCamera2Stabilization(
    builder: CaptureRequest.Builder,
    applied: VideoRecordingPlanner.AppliedStabilization,
    supportsOis: Boolean,
) {
    when (applied) {
        VideoRecordingPlanner.AppliedStabilization.EIS -> {
            builder.set(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON,
            )
            // 按 Camera2 规范：开启 EIS 时禁止同时请求 OIS ON，由 HAL 内部协同光学防抖
            if (supportsOis) {
                builder.set(
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF,
                )
            }
        }
        VideoRecordingPlanner.AppliedStabilization.PREVIEW_EIS -> {
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
            } else {
                CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
            }
            builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, mode)
            if (supportsOis) {
                builder.set(
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF,
                )
            }
        }
        VideoRecordingPlanner.AppliedStabilization.OIS -> {
            builder.set(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
            )
            if (supportsOis) {
                builder.set(
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON,
                )
            }
        }
        VideoRecordingPlanner.AppliedStabilization.NONE -> {
            builder.set(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF,
            )
            if (supportsOis) {
                builder.set(
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF,
                )
            }
        }
    }
}

/**
 * 基于 Camera2 + MediaRecorder 的高规视频录制引擎。
 * 用于在 CameraX 被 OEM 限制为 1080p 或 30fps 时，直接解锁硬件支持的 4K (3840x2160) / 60fps 通路。
 */
class Camera2VideoEngine(
    private val context: Context,
) {
    private val lock = Any()
    private var handlerThread: HandlerThread? = null
    private var cameraHandler: Handler? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var mediaRecorder: MediaRecorder? = null
    private var activeOutputFile: File? = null
    private var activeRequestBuilder: CaptureRequest.Builder? = null

    private var cameraId: String = "0"
    private var resolution: VideoRecordingPlanner.VideoResolution =
        VideoRecordingPlanner.VideoResolution(3840, 2160)
    private var fpsRange: VideoRecordingPlanner.FpsRange? = null
    private var targetFrameRate: Int? = null
    private var videoBitRate: Int = 60_000_000
    private var enableAudio: Boolean = true
    private var sensorOrientation: Int = 90
    private var hasFlashUnit: Boolean = false
    private var supportsOpticalStabilization: Boolean = false
    var activeStabilization: VideoRecordingPlanner.AppliedStabilization =
        VideoRecordingPlanner.AppliedStabilization.NONE
        private set
    private var isClosing: Boolean = false

    @Volatile
    private var torchRequested: Boolean = false

    private var onPreemptedCallback: ((String) -> Unit)? = null
    private var onFatalErrorCallback: ((String) -> Unit)? = null

    val torchControl: VideoTorchControl = object : VideoTorchControl {
        override var torchEnabled: Boolean
            get() = torchRequested
            set(value) {
                torchRequested = value
            }

        override fun init() {
            torchRequested = false
        }

        override fun enableTorch() {
            torchRequested = true
            applyTorchToRepeatingRequest(true)
        }

        override fun disableTorch() {
            torchRequested = false
            applyTorchToRepeatingRequest(false)
        }

        override fun isHardwareTorchReallyEnabled(): Boolean = torchRequested && hasFlashUnit

        override fun hasTorchAvailable(): Boolean = hasFlashUnit
    }

    @SuppressLint("MissingPermission")
    suspend fun open(
        cameraId: String,
        resolution: VideoRecordingPlanner.VideoResolution,
        fpsRange: VideoRecordingPlanner.FpsRange?,
        videoBitRate: Int,
        enableAudio: Boolean,
        useHighSpeedSession: Boolean = false,
        targetFrameRate: Int? = null,
        stabilizationMode: VideoRecorderSettings.StabilizationMode = VideoRecorderSettings.StabilizationMode.AUTO,
        onPreempted: (String) -> Unit,
        onFatalError: (String) -> Unit,
    ): Boolean {
        close()

        // 常规录像强制走标准 SESSION_REGULAR，忽略慢动作 HFR 开关以杜绝全零绿屏帧闪烁
        @Suppress("UNUSED_EXPRESSION")
        useHighSpeedSession

        synchronized(lock) {
            isClosing = false
            this.cameraId = cameraId
            this.resolution = resolution
            this.fpsRange = fpsRange
            this.targetFrameRate = targetFrameRate
            this.videoBitRate = videoBitRate
            this.enableAudio = enableAudio
            this.onPreemptedCallback = onPreempted
            this.onFatalErrorCallback = onFatalError
            this.torchRequested = false
        }

        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return false
        val characteristics = runCatching { manager.getCameraCharacteristics(cameraId) }.getOrNull()
            ?: return false

        sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        hasFlashUnit = characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true

        val videoStabModes = characteristics
            .get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
            ?: IntArray(0)
        val opticalStabModes = characteristics
            .get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
            ?: IntArray(0)
        val supportsVideoEis = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON in videoStabModes
        val supportsPreviewEis = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION in videoStabModes
        supportsOpticalStabilization = CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON in opticalStabModes
        activeStabilization = VideoRecordingPlanner.resolveStabilization(
            requestedMode = stabilizationMode,
            supportsVideoEis = supportsVideoEis,
            supportsPreviewEis = supportsPreviewEis,
            supportsOis = supportsOpticalStabilization,
        )
        Log.i(
            TAG,
            "Camera2 $cameraId stabilization requested=$stabilizationMode applied=$activeStabilization " +
                "(videoEis=$supportsVideoEis, previewEis=$supportsPreviewEis, ois=$supportsOpticalStabilization)",
        )

        val thread = HandlerThread("AlibiCamera2Engine").apply { start() }
        val handler = Handler(thread.looper)
        synchronized(lock) {
            handlerThread = thread
            cameraHandler = handler
        }

        val openResult = CompletableDeferred<Boolean>()
        return try {
            manager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        synchronized(lock) {
                            if (isClosing) {
                                runCatching { camera.close() }
                                openResult.complete(false)
                                return
                            }
                            cameraDevice = camera
                        }
                        openResult.complete(true)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        val wasOpened = openResult.isCompleted
                        runCatching { camera.close() }
                        synchronized(lock) {
                            if (cameraDevice === camera) {
                                cameraDevice = null
                            }
                        }
                        if (!wasOpened) {
                            openResult.complete(false)
                        } else if (!isClosing) {
                            onPreemptedCallback?.invoke("Camera2 device disconnected")
                        }
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        val wasOpened = openResult.isCompleted
                        runCatching { camera.close() }
                        synchronized(lock) {
                            if (cameraDevice === camera) {
                                cameraDevice = null
                            }
                        }
                        if (!wasOpened) {
                            openResult.complete(false)
                        } else if (!isClosing) {
                            val isPreemption = error == ERROR_CAMERA_IN_USE ||
                                error == ERROR_MAX_CAMERAS_IN_USE ||
                                error == ERROR_CAMERA_DISABLED
                            if (isPreemption) {
                                onPreemptedCallback?.invoke("Camera2 error=$error")
                            } else {
                                onFatalErrorCallback?.invoke("Camera2 fatal error=$error")
                            }
                        }
                    }
                },
                handler,
            )

            val opened = withTimeoutOrNull(OPEN_TIMEOUT_MS) { openResult.await() } ?: false
            if (!opened) {
                close()
            }
            opened
        } catch (error: Exception) {
            Log.e(TAG, "Failed to open Camera2 device $cameraId", error)
            close()
            false
        }
    }

    suspend fun startSegment(outputFile: File): Boolean {
        val device = synchronized(lock) { cameraDevice } ?: return false
        val handler = synchronized(lock) { cameraHandler } ?: return false
        if (isClosing) return false

        stopActiveSegment()

        val recorder = try {
            prepareMediaRecorder(outputFile)
        } catch (error: Exception) {
            Log.e(TAG, "Failed to prepare MediaRecorder for ${resolution.formatLabel()}", error)
            runCatching { outputFile.delete() }
            return false
        }

        val recordingSurface = recorder.surface
        val configuredSession = CompletableDeferred<CameraCaptureSession?>()

        try {
            val stateCallback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    configuredSession.complete(session)
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    Log.e(TAG, "Camera2 CaptureSession configure failed for ${resolution.formatLabel()}")
                    configuredSession.complete(null)
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val executor = Executor { runnable -> handler.post(runnable) }
                val config = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    listOf(OutputConfiguration(recordingSurface)),
                    executor,
                    stateCallback,
                )
                device.createCaptureSession(config)
            } else {
                @Suppress("DEPRECATION")
                device.createCaptureSession(listOf(recordingSurface), stateCallback, handler)
            }

            val session = withTimeoutOrNull(SESSION_TIMEOUT_MS) { configuredSession.await() }
            if (session == null || isClosing) {
                runCatching { session?.close() }
                runCatching { recorder.reset() }
                runCatching { recorder.release() }
                runCatching { outputFile.delete() }
                return false
            }

            val requestBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(recordingSurface)
                set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                fpsRange?.let { range ->
                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(range.lower, range.upper))
                }
                applyCamera2Stabilization(this, activeStabilization, supportsOpticalStabilization)
                if (torchRequested && hasFlashUnit) {
                    set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_TORCH)
                }
            }

            session.setRepeatingRequest(requestBuilder.build(), null, handler)
            recorder.start()

            synchronized(lock) {
                captureSession = session
                mediaRecorder = recorder
                activeOutputFile = outputFile
                activeRequestBuilder = requestBuilder
            }
            return true
        } catch (error: Exception) {
            Log.e(TAG, "Failed to start Camera2 segment recording", error)
            runCatching { recorder.reset() }
            runCatching { recorder.release() }
            runCatching { outputFile.delete() }
            return false
        }
    }

    /**
     * 停止并封口当前分段（写入 MP4 moov 索引），返回本次输出文件供有效性校验。
     */
    fun stopActiveSegment(): File? {
        val session: CameraCaptureSession?
        val recorder: MediaRecorder?
        val outputFile: File?
        synchronized(lock) {
            session = captureSession
            recorder = mediaRecorder
            outputFile = activeOutputFile
            captureSession = null
            mediaRecorder = null
            activeOutputFile = null
            activeRequestBuilder = null
        }

        if (session != null) {
            runCatching { session.stopRepeating() }
            runCatching { session.abortCaptures() }
        }

        var stopSucceeded = true
        if (recorder != null) {
            try {
                recorder.stop()
            } catch (error: RuntimeException) {
                stopSucceeded = false
                Log.w(TAG, "MediaRecorder.stop failed (short or interrupted segment): ${error.message}")
            }
            runCatching { recorder.reset() }
            runCatching { recorder.release() }
        }

        if (session != null) {
            runCatching { session.close() }
        }

        if (!stopSucceeded && outputFile != null && outputFile.exists() && outputFile.length() == 0L) {
            runCatching { outputFile.delete() }
            return null
        }
        return outputFile
    }

    fun close() {
        synchronized(lock) {
            isClosing = true
        }
        stopActiveSegment()

        val device: CameraDevice?
        val thread: HandlerThread?
        synchronized(lock) {
            device = cameraDevice
            thread = handlerThread
            cameraDevice = null
            handlerThread = null
            cameraHandler = null
            onPreemptedCallback = null
            onFatalErrorCallback = null
        }

        if (device != null) {
            runCatching { device.close() }
        }
        if (thread != null) {
            runCatching { thread.quitSafely() }
        }
    }

    private fun prepareMediaRecorder(outputFile: File): MediaRecorder {
        val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }

        val targetFps = minOf(targetFrameRate ?: 60, fpsRange?.upper ?: 30).coerceIn(15, 60)
        val displayDegrees = resolveDisplayRotationDegrees()
        val orientationHint = VideoRecordingPlanner.computeMediaRecorderOrientationHint(
            sensorOrientation = sensorOrientation,
            displayRotationDegrees = displayDegrees,
        )

        return recorder.apply {
            if (enableAudio) {
                try {
                    setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
                } catch (_: Exception) {
                    setAudioSource(MediaRecorder.AudioSource.MIC)
                }
            }
            setVideoSource(MediaRecorder.VideoSource.SURFACE)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setOutputFile(outputFile.absolutePath)
            setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            setVideoSize(resolution.width, resolution.height)
            setVideoFrameRate(targetFps)
            setVideoEncodingBitRate(videoBitRate)
            if (enableAudio) {
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioChannels(1)
                setAudioSamplingRate(48_000)
                setAudioEncodingBitRate(128_000)
            }
            setOrientationHint(orientationHint)
            setOnErrorListener { _, what, extra ->
                Log.w(TAG, "MediaRecorder error what=$what extra=$extra")
                if (!isClosing) {
                    onFatalErrorCallback?.invoke("MediaRecorder error=$what")
                }
            }
            prepare()
        }
    }

    private fun resolveDisplayRotationDegrees(): Int {
        val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val rotation = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
        return when (rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    private fun applyTorchToRepeatingRequest(enabled: Boolean) {
        if (!hasFlashUnit) return
        val session = synchronized(lock) { captureSession } ?: return
        val builder = synchronized(lock) { activeRequestBuilder } ?: return
        val handler = synchronized(lock) { cameraHandler } ?: return

        runCatching {
            builder.set(
                CaptureRequest.FLASH_MODE,
                if (enabled) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF,
            )
            session.setRepeatingRequest(builder.build(), null, handler)
        }.onFailure { error ->
            Log.w(TAG, "Failed to update Camera2 torch state", error)
        }
    }

    companion object {
        private const val TAG = "Camera2VideoEngine"
        private const val OPEN_TIMEOUT_MS = 5000L
        private const val SESSION_TIMEOUT_MS = 4000L
    }
}

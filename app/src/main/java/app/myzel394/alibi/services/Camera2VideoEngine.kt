package app.myzel394.alibi.services

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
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
import app.myzel394.alibi.helpers.VideoRecordingPlanner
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
    private var videoBitRate: Int = 60_000_000
    private var enableAudio: Boolean = true
    private var useHighSpeedSession: Boolean = false
    private var sensorOrientation: Int = 90
    private var hasFlashUnit: Boolean = false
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
        onPreempted: (String) -> Unit,
        onFatalError: (String) -> Unit,
    ): Boolean {
        close()

        synchronized(lock) {
            isClosing = false
            this.cameraId = cameraId
            this.resolution = resolution
            this.fpsRange = fpsRange
            this.videoBitRate = videoBitRate
            this.enableAudio = enableAudio
            this.useHighSpeedSession = useHighSpeedSession
            this.onPreemptedCallback = onPreempted
            this.onFatalErrorCallback = onFatalError
            this.torchRequested = false
        }

        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return false
        val characteristics = runCatching { manager.getCameraCharacteristics(cameraId) }.getOrNull()
            ?: return false

        sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        hasFlashUnit = characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true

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
                val sessionType = if (useHighSpeedSession) {
                    SessionConfiguration.SESSION_HIGH_SPEED
                } else {
                    SessionConfiguration.SESSION_REGULAR
                }
                val config = SessionConfiguration(
                    sessionType,
                    listOf(OutputConfiguration(recordingSurface)),
                    executor,
                    stateCallback,
                )
                device.createCaptureSession(config)
            } else {
                @Suppress("DEPRECATION")
                if (useHighSpeedSession) {
                    device.createConstrainedHighSpeedCaptureSession(
                        listOf(recordingSurface),
                        stateCallback,
                        handler,
                    )
                } else {
                    device.createCaptureSession(listOf(recordingSurface), stateCallback, handler)
                }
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
                if (torchRequested && hasFlashUnit) {
                    set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_TORCH)
                }
            }

            if (useHighSpeedSession && session is CameraConstrainedHighSpeedCaptureSession) {
                val burst = session.createHighSpeedRequestList(requestBuilder.build())
                session.setRepeatingBurst(burst, null, handler)
            } else {
                session.setRepeatingRequest(requestBuilder.build(), null, handler)
            }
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

        val targetFps = (fpsRange?.upper ?: 30).coerceAtLeast(15)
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
            if (useHighSpeedSession) {
                setCaptureRate(targetFps.toDouble())
            }
            setVideoEncodingBitRate(videoBitRate)
            if (enableAudio) {
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioSamplingRate(48_000)
                setAudioEncodingBitRate(192_000)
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
            if (useHighSpeedSession && session is CameraConstrainedHighSpeedCaptureSession) {
                val burst = session.createHighSpeedRequestList(builder.build())
                session.setRepeatingBurst(burst, null, handler)
            } else {
                session.setRepeatingRequest(builder.build(), null, handler)
            }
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

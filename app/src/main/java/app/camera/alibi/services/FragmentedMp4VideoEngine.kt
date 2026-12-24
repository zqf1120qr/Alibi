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
import android.hardware.display.DisplayManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.view.Display
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.Mp4OrientationData
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.FragmentedMp4Muxer
import app.camera.alibi.db.VideoRecorderSettings
import app.camera.alibi.helpers.VideoRecordingPlanner
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 防强杀 Fragmented MP4 (fMP4) 录像引擎。
 * 基于 Camera2 + MediaCodec + Jetpack Media3 FragmentedMp4Muxer，
 * 每 1.5 秒自动写入一个独立的 moof+mdat fragment 索引，遭遇 SIGKILL 强杀也能秒级恢复已写入画面。
 */
@OptIn(UnstableApi::class)
class FragmentedMp4VideoEngine(
    private val context: Context,
) {
    private val lock = Any()
    private var handlerThread: HandlerThread? = null
    private var cameraHandler: Handler? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var activeRequestBuilder: CaptureRequest.Builder? = null

    private var videoEncoder: MediaCodec? = null
    private var videoInputSurface: Surface? = null
    private var audioEncoder: MediaCodec? = null
    private var audioRecord: AudioRecord? = null

    private var videoDrainThread: Thread? = null
    private var audioCaptureThread: Thread? = null
    private var audioDrainThread: Thread? = null

    private var muxer: FragmentedMp4Muxer? = null
    private var muxerStream: FileOutputStream? = null
    private var videoTrackId: Int = -1
    private var audioTrackId: Int = -1
    private val muxerWriteLock = Any()
    private val isRecordingSegment = AtomicBoolean(false)
    @Volatile
    private var videoKeyFrameReady: Boolean = false
    private val audioSampleRate = 48_000

    private var activeOutputFile: File? = null
    private var cameraId: String = "0"
    private var resolution = VideoRecordingPlanner.VideoResolution(1920, 1080)
    private var fpsRange: VideoRecordingPlanner.FpsRange? = null
    private var videoBitRate: Int = 16_000_000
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
            applyTorch(true)
        }

        override fun disableTorch() {
            torchRequested = false
            applyTorch(false)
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
        stabilizationMode: VideoRecorderSettings.StabilizationMode = VideoRecorderSettings.StabilizationMode.AUTO,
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
            "fMP4 $cameraId stabilization requested=$stabilizationMode applied=$activeStabilization " +
                "(videoEis=$supportsVideoEis, previewEis=$supportsPreviewEis, ois=$supportsOpticalStabilization)",
        )

        val thread = HandlerThread("AlibiFmp4Engine").apply { start() }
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
                            if (cameraDevice === camera) cameraDevice = null
                        }
                        if (!wasOpened) {
                            openResult.complete(false)
                        } else if (!isClosing) {
                            onPreemptedCallback?.invoke("fMP4 Camera2 disconnected")
                        }
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        val wasOpened = openResult.isCompleted
                        runCatching { camera.close() }
                        synchronized(lock) {
                            if (cameraDevice === camera) cameraDevice = null
                        }
                        if (!wasOpened) {
                            openResult.complete(false)
                        } else if (!isClosing) {
                            if (error == ERROR_CAMERA_IN_USE ||
                                error == ERROR_MAX_CAMERAS_IN_USE ||
                                error == ERROR_CAMERA_DISABLED
                            ) {
                                onPreemptedCallback?.invoke("fMP4 Camera2 error=$error")
                            } else {
                                onFatalErrorCallback?.invoke("fMP4 Camera2 fatal error=$error")
                            }
                        }
                    }
                },
                handler,
            )

            val opened = withTimeoutOrNull(OPEN_TIMEOUT_MS) { openResult.await() } ?: false
            if (!opened) close()
            opened
        } catch (error: Exception) {
            Log.e(TAG, "Failed to open Camera2 for fMP4 engine", error)
            close()
            false
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun startSegment(outputFile: File): Boolean {
        val device = synchronized(lock) { cameraDevice } ?: return false
        val handler = synchronized(lock) { cameraHandler } ?: return false
        if (isClosing) return false

        stopActiveSegment()
        videoKeyFrameReady = false

        return try {
            outputFile.parentFile?.mkdirs()
            val fos = FileOutputStream(outputFile)
            val newMuxer = FragmentedMp4Muxer.Builder(fos.channel)
                .setFragmentDurationMs(FRAGMENT_DURATION_MS)
                .build()

            val orientationHint = VideoRecordingPlanner.computeMediaRecorderOrientationHint(
                sensorOrientation = sensorOrientation,
                displayRotationDegrees = resolveDisplayRotationDegrees(),
            )
            runCatching {
                newMuxer.addMetadataEntry(Mp4OrientationData(orientationHint))
            }

            val targetFps = (fpsRange?.upper ?: 30).coerceAtLeast(15)
            val videoFormat = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC,
                resolution.width,
                resolution.height,
            ).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                )
                setInteger(MediaFormat.KEY_BIT_RATE, videoBitRate)
                setInteger(MediaFormat.KEY_FRAME_RATE, targetFps)
                // 每 1 秒强制输出关键帧，确保 1.5s fragment 边界稳定落盘
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    setInteger(MediaFormat.KEY_OPERATING_RATE, targetFps)
                }
            }

            val vEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            try {
                vEncoder.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (e: Exception) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    Log.w(TAG, "Video encoder configure failed with KEY_OPERATING_RATE=$targetFps, retrying without it: ${e.message}")
                    videoFormat.removeKey(MediaFormat.KEY_OPERATING_RATE)
                    vEncoder.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                } else {
                    throw e
                }
            }
            val surface = vEncoder.createInputSurface()

            var aEncoder: MediaCodec? = null
            var aRecord: AudioRecord? = null
            if (enableAudio) {
                val sampleRate = audioSampleRate
                val channelConfig = AudioFormat.CHANNEL_IN_MONO
                val audioFormat = MediaFormat.createAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_AAC,
                    sampleRate,
                    1,
                ).apply {
                    setInteger(
                        MediaFormat.KEY_AAC_PROFILE,
                        MediaCodecInfo.CodecProfileLevel.AACObjectLC,
                    )
                    setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
                }
                val minBuf = AudioRecord.getMinBufferSize(
                    sampleRate,
                    channelConfig,
                    AudioFormat.ENCODING_PCM_16BIT,
                ).coerceAtLeast(4096)

                val candidateRecord = try {
                    AudioRecord(
                        MediaRecorder.AudioSource.CAMCORDER,
                        sampleRate,
                        channelConfig,
                        AudioFormat.ENCODING_PCM_16BIT,
                        minBuf * 2,
                    )
                } catch (_: Exception) {
                    AudioRecord(
                        MediaRecorder.AudioSource.MIC,
                        sampleRate,
                        channelConfig,
                        AudioFormat.ENCODING_PCM_16BIT,
                        minBuf * 2,
                    )
                }
                if (candidateRecord.state == AudioRecord.STATE_INITIALIZED) {
                    aRecord = candidateRecord
                    aEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                        configure(audioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    }
                } else {
                    candidateRecord.release()
                }
            }

            val configuredSession = CompletableDeferred<CameraCaptureSession?>()
            val stateCallback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    configuredSession.complete(session)
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    configuredSession.complete(null)
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val config = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    listOf(OutputConfiguration(surface)),
                    Executor { runnable -> handler.post(runnable) },
                    stateCallback,
                )
                device.createCaptureSession(config)
            } else {
                @Suppress("DEPRECATION")
                device.createCaptureSession(listOf(surface), stateCallback, handler)
            }

            val session = withTimeoutOrNull(SESSION_TIMEOUT_MS) { configuredSession.await() }
            if (session == null || isClosing) {
                runCatching { session?.close() }
                runCatching { vEncoder.release() }
                runCatching { surface.release() }
                runCatching { aEncoder?.release() }
                runCatching { aRecord?.release() }
                runCatching { newMuxer.close() }
                runCatching { fos.close() }
                runCatching { outputFile.delete() }
                return false
            }

            val requestBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(surface)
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

            synchronized(lock) {
                muxer = newMuxer
                muxerStream = fos
                videoTrackId = -1
                audioTrackId = -1
                videoEncoder = vEncoder
                videoInputSurface = surface
                audioEncoder = aEncoder
                audioRecord = aRecord
                captureSession = session
                activeRequestBuilder = requestBuilder
                activeOutputFile = outputFile
            }

            isRecordingSegment.set(true)
            vEncoder.start()
            aEncoder?.start()
            aRecord?.startRecording()

            startDrainThreads(vEncoder, aEncoder, aRecord, newMuxer)
            session.setRepeatingRequest(requestBuilder.build(), null, handler)
            true
        } catch (error: Exception) {
            Log.e(TAG, "Failed to start fMP4 segment", error)
            stopActiveSegment()
            runCatching { outputFile.delete() }
            false
        }
    }

    private fun startDrainThreads(
        vEncoder: MediaCodec,
        aEncoder: MediaCodec?,
        aRecord: AudioRecord?,
        targetMuxer: FragmentedMp4Muxer,
    ) {
        val baseTimeNs = System.nanoTime()

        videoDrainThread = Thread({
            drainEncoder(
                encoder = vEncoder,
                targetMuxer = targetMuxer,
                isVideo = true,
            )
        }, "AlibiFmp4VideoDrain").apply { start() }

        if (aEncoder != null && aRecord != null) {
            audioCaptureThread = Thread({
                val pcmBuffer = ByteArray(2048) // 正好 1024 采样 @ 16-bit mono
                var totalSubmittedSamples = 0L
                while (isRecordingSegment.get()) {
                    val read = runCatching { aRecord.read(pcmBuffer, 0, pcmBuffer.size) }.getOrDefault(-1)
                    if (read <= 0) continue
                    var offset = 0
                    while (offset < read && isRecordingSegment.get()) {
                        val inputIndex = runCatching { aEncoder.dequeueInputBuffer(10_000L) }.getOrDefault(-1)
                        if (inputIndex < 0) continue
                        val buf = aEncoder.getInputBuffer(inputIndex) ?: break
                        buf.clear()
                        val copyLen = (read - offset).coerceAtMost(buf.remaining())
                        if (copyLen <= 0) break
                        buf.put(pcmBuffer, offset, copyLen)
                        val ptsUs = computeSampleAccuratePtsUs(totalSubmittedSamples, audioSampleRate)
                        aEncoder.queueInputBuffer(inputIndex, 0, copyLen, ptsUs, 0)
                        totalSubmittedSamples += (copyLen / 2).toLong()
                        offset += copyLen
                    }
                }
                val eosIndex = runCatching { aEncoder.dequeueInputBuffer(50_000L) }.getOrDefault(-1)
                if (eosIndex >= 0) {
                    val ptsUs = computeSampleAccuratePtsUs(totalSubmittedSamples, audioSampleRate)
                    runCatching {
                        aEncoder.queueInputBuffer(
                            eosIndex,
                            0,
                            0,
                            ptsUs,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                        )
                    }
                }
            }, "AlibiFmp4AudioCapture").apply { start() }

            audioDrainThread = Thread({
                drainEncoder(
                    encoder = aEncoder,
                    targetMuxer = targetMuxer,
                    isVideo = false,
                )
            }, "AlibiFmp4AudioDrain").apply { start() }
        }
    }

    private fun drainEncoder(
        encoder: MediaCodec,
        targetMuxer: FragmentedMp4Muxer,
        isVideo: Boolean,
    ) {
        val codecInfo = MediaCodec.BufferInfo()
        val startElapsedMs = android.os.SystemClock.elapsedRealtime()
        var firstPtsUs = -1L
        var lastPtsUs = -1L
        var sawVideoKeyFrame = !isVideo
        var writtenAudioFrames = 0L
        while (true) {
            val status = try {
                encoder.dequeueOutputBuffer(codecInfo, 20_000L)
            } catch (e: Exception) {
                if (isRecordingSegment.get()) {
                    Log.w(TAG, "dequeueOutputBuffer failed (isVideo=$isVideo): ${e.message}")
                }
                break
            }
            when {
                status == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!isRecordingSegment.get()) break
                }

                status == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val outFmt = encoder.outputFormat
                    synchronized(muxerWriteLock) {
                        val m3Format = convertToMedia3Format(outFmt, isVideo)
                        if (isVideo && videoTrackId < 0) {
                            videoTrackId = targetMuxer.addTrack(m3Format)
                        } else if (!isVideo && audioTrackId < 0) {
                            audioTrackId = targetMuxer.addTrack(m3Format)
                        }
                    }
                }

                status >= 0 -> {
                    val encodedData = encoder.getOutputBuffer(status)
                    val isConfig = (codecInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    val isEos = (codecInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    if (encodedData != null && codecInfo.size > 0 && !isConfig) {
                        val isKeyFrame = (codecInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                        val expectAudio = enableAudio && audioEncoder != null
                        val trackId: Int
                        val tracksReady: Boolean
                        synchronized(muxerWriteLock) {
                            trackId = if (isVideo) videoTrackId else audioTrackId
                            val audioTimeoutReached =
                                (android.os.SystemClock.elapsedRealtime() - startElapsedMs) > 1_500L
                            tracksReady = videoTrackId >= 0 &&
                                (!expectAudio || audioTrackId >= 0 || audioTimeoutReached)
                        }

                        // 等待视频轨（及预期音频轨，最多 1.5s）就绪，且视频首帧必须为关键帧，音频等待视频首关键帧起跑避免音画漂移
                        val audioTimeoutReached =
                            (android.os.SystemClock.elapsedRealtime() - startElapsedMs) > 1_500L
                        val canWriteNow = if (isVideo) {
                            trackId >= 0 && tracksReady
                        } else {
                            trackId >= 0 && tracksReady && (videoKeyFrameReady || audioTimeoutReached)
                        }
                        if (canWriteNow) {
                            if (isVideo && !sawVideoKeyFrame) {
                                if (isKeyFrame) {
                                    sawVideoKeyFrame = true
                                    videoKeyFrameReady = true
                                } else {
                                    runCatching { encoder.releaseOutputBuffer(status, false) }
                                    if (isEos) break
                                    continue
                                }
                            }

                            val normPtsUs = if (isVideo) {
                                val rawPtsUs = codecInfo.presentationTimeUs.coerceAtLeast(0L)
                                if (firstPtsUs < 0L) {
                                    firstPtsUs = rawPtsUs
                                    lastPtsUs = 0L
                                    0L
                                } else {
                                    var candidate = (rawPtsUs - firstPtsUs).coerceAtLeast(0L)
                                    if (candidate <= lastPtsUs) {
                                        candidate = lastPtsUs + 1_000L
                                    }
                                    lastPtsUs = candidate
                                    candidate
                                }
                            } else {
                                val candidate = computeSampleAccuratePtsUs(
                                    writtenAudioFrames * 1024L,
                                    audioSampleRate,
                                )
                                writtenAudioFrames += 1L
                                candidate
                            }

                            encodedData.position(codecInfo.offset)
                            encodedData.limit(codecInfo.offset + codecInfo.size)
                            val sampleCopy = ByteBuffer.allocateDirect(codecInfo.size)
                            sampleCopy.put(encodedData)
                            sampleCopy.flip()

                            val m3Flags = if (isKeyFrame) C.BUFFER_FLAG_KEY_FRAME else 0
                            synchronized(muxerWriteLock) {
                                runCatching {
                                    targetMuxer.writeSampleData(
                                        trackId,
                                        sampleCopy,
                                        BufferInfo(normPtsUs, codecInfo.size, m3Flags),
                                    )
                                }.onFailure { err ->
                                    Log.w(TAG, "fMP4 writeSampleData failed: ${err.message}")
                                }
                            }
                        }
                    }
                    runCatching { encoder.releaseOutputBuffer(status, false) }
                    if (isEos) break
                }
            }
        }
    }

    private fun convertToMedia3Format(mediaFormat: MediaFormat, isVideo: Boolean): Format {
        val initData = mutableListOf<ByteArray>()
        for (key in listOf("csd-0", "csd-1", "csd-2")) {
            if (mediaFormat.containsKey(key)) {
                val buf = mediaFormat.getByteBuffer(key) ?: continue
                val copy = ByteArray(buf.remaining())
                val pos = buf.position()
                buf.get(copy)
                buf.position(pos)
                initData.add(copy)
            }
        }

        val builder = Format.Builder()
            .setInitializationData(initData)

        return if (isVideo) {
            builder
                .setSampleMimeType(MimeTypes.VIDEO_H264)
                .setWidth(mediaFormat.getInteger(MediaFormat.KEY_WIDTH))
                .setHeight(mediaFormat.getInteger(MediaFormat.KEY_HEIGHT))
                .setFrameRate((fpsRange?.upper ?: 30).toFloat())
                .build()
        } else {
            val sampleRate = if (mediaFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                mediaFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else 48_000
            val channels = if (mediaFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                mediaFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else 1
            builder
                .setSampleMimeType(MimeTypes.AUDIO_AAC)
                .setSampleRate(sampleRate)
                .setChannelCount(channels)
                .build()
        }
    }

    fun stopActiveSegment(): File? {
        val wasActive = isRecordingSegment.getAndSet(false)
        val session: CameraCaptureSession?
        val vEnc: MediaCodec?
        val vSurface: Surface?
        val aEnc: MediaCodec?
        val aRec: AudioRecord?
        val activeMuxer: FragmentedMp4Muxer?
        val activeStream: FileOutputStream?
        val outFile: File?
        val vThread: Thread?
        val aCapThread: Thread?
        val aDrainThread: Thread?

        synchronized(lock) {
            session = captureSession
            vEnc = videoEncoder
            vSurface = videoInputSurface
            aEnc = audioEncoder
            aRec = audioRecord
            activeMuxer = muxer
            activeStream = muxerStream
            outFile = activeOutputFile
            vThread = videoDrainThread
            aCapThread = audioCaptureThread
            aDrainThread = audioDrainThread

            captureSession = null
            videoEncoder = null
            videoInputSurface = null
            audioEncoder = null
            audioRecord = null
            muxer = null
            muxerStream = null
            activeOutputFile = null
            activeRequestBuilder = null
            videoDrainThread = null
            audioCaptureThread = null
            audioDrainThread = null
        }

        if (session != null) {
            runCatching { session.stopRepeating() }
            runCatching { session.abortCaptures() }
        }
        if (wasActive) {
            runCatching { vEnc?.signalEndOfInputStream() }
        }
        runCatching { aRec?.stop() }

        runCatching { aCapThread?.join(1000L) }
        runCatching { vThread?.join(2000L) }
        runCatching { aDrainThread?.join(1500L) }

        runCatching { vEnc?.stop() }
        runCatching { vEnc?.release() }
        runCatching { vSurface?.release() }
        runCatching { aEnc?.stop() }
        runCatching { aEnc?.release() }
        runCatching { aRec?.release() }
        runCatching { session?.close() }

        synchronized(muxerWriteLock) {
            runCatching { activeMuxer?.close() }
            runCatching { activeStream?.flush() }
            runCatching { activeStream?.close() }
        }

        if (outFile != null && (!outFile.exists() || outFile.length() == 0L)) {
            runCatching { outFile.delete() }
            return null
        }
        return outFile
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
        runCatching { device?.close() }
        runCatching { thread?.quitSafely() }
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

    private fun applyTorch(enabled: Boolean) {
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
        }
    }

    companion object {
        private const val TAG = "FragmentedMp4Engine"
        private const val FRAGMENT_DURATION_MS = 1_500L
        private const val OPEN_TIMEOUT_MS = 5_000L
        private const val SESSION_TIMEOUT_MS = 4_000L

        internal fun computeSampleAccuratePtsUs(totalSamples: Long, sampleRate: Int): Long {
            if (totalSamples <= 0L || sampleRate <= 0) return 0L
            return (totalSamples * 1_000_000L) / sampleRate.toLong()
        }
    }
}

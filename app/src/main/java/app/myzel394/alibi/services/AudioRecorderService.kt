package app.myzel394.alibi.services

import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.media.MediaRecorder.OnErrorListener
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.app.ServiceCompat
import app.myzel394.alibi.NotificationHelper
import app.myzel394.alibi.db.RecordingInformation
import app.myzel394.alibi.enums.RecorderState
import app.myzel394.alibi.helpers.AudioBatchesFolder
import app.myzel394.alibi.helpers.BatchesFolder
import app.myzel394.alibi.ui.utils.MicrophoneInfo
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

class AudioRecorderService :
    IntervalRecorderService<RecordingInformation, AudioBatchesFolder>() {
    override var batchesFolder = AudioBatchesFolder.viaInternalFolder(this)
    override val runtimeKind = RecorderRuntimeState.ActiveKind.AUDIO

    private val handler = Handler(Looper.getMainLooper())

    var amplitudes = mutableListOf<Int>()
        private set
    var amplitudesAmount = 1000

    var selectedMicrophone: MicrophoneInfo? = null

    var recorder: MediaRecorder? = null
        private set
    private var zeroGapEngine: ZeroGapAudioEngine? = null
    private var usingZeroGapEngine: Boolean = false

    private val recorderLock = Any()
    private var activeCommunicationDeviceId: Int? = null

    // Callbacks
    var onSelectedMicrophoneChange: (MicrophoneInfo?) -> Unit = {}
    var onMicrophoneDisconnected: () -> Unit = {}
    var onMicrophoneReconnected: () -> Unit = {}
    var onAmplitudeChange: ((List<Int>) -> Unit)? = null

    override fun startNewCycle() {
        synchronized(recorderLock) {
            if (state != RecorderState.RECORDING) {
                return
            }

            super.startNewCycle()

            val audioSettings = settings.audioRecorderSettings
            val canUseZeroGap = audioSettings.useZeroGapEngine &&
                batchesFolder.type == BatchesFolder.BatchType.INTERNAL &&
                selectedMicrophone == null

            if (canUseZeroGap) {
                val nextFile = batchesFolder.asInternalGetFile(counter, "aac")
                val activeEngine = zeroGapEngine
                if (activeEngine != null && usingZeroGapEngine) {
                    // 真正的零间隙切片：不停止麦克风采集，仅切换输出文件句柄
                    markSegmentEnded()
                    activeEngine.switchOutputFile(nextFile)
                    markSegmentStarted()
                    return
                }
                releaseRecorderOnly()
                batchesFolder.cleanup()
                val newEngine = ZeroGapAudioEngine(
                    sampleRate = audioSettings.getSamplingRate(),
                    bitRate = audioSettings.bitRate,
                    vadEnabled = audioSettings.vadEnabled,
                    vadThresholdDb = audioSettings.vadThresholdDb,
                    onError = { onError() },
                )
                if (newEngine.start(nextFile)) {
                    zeroGapEngine = newEngine
                    usingZeroGapEngine = true
                    markSegmentStarted()
                    return
                } else {
                    Log.w("AudioRecorderService", "ZeroGapAudioEngine failed to start, falling back to MediaRecorder")
                    usingZeroGapEngine = false
                    zeroGapEngine = null
                }
            }

            // 常规 MediaRecorder 通路（先释放旧实例再准备新实例，避免单麦设备上并发 prepare 失败）
            releaseRecorderOnly()
            batchesFolder.cleanup()
            startAudioDevice()

            try {
                val newRecorder = createRecorder().also {
                    it.prepare()
                    it.start()
                }
                recorder = newRecorder
                markSegmentStarted()
            } catch (error: Exception) {
                Log.e("AudioRecorderService", "Failed to start audio recording cycle", error)
                releaseRecorderOnly()
                onError()
            }
        }
    }

    override fun start() {
        super.start()

        createAmplitudesTimer()
        registerMicrophoneListener()
    }

    override fun pause() {
        synchronized(recorderLock) {
            super.pause()

            releaseRecorderOnly()
            clearAudioDevice()
            batchesFolder.cleanup()
        }
    }

    override suspend fun stop() {
        synchronized(recorderLock) {
            releaseRecorderOnly()
            clearAudioDevice()
            runCatching {
                unregisterMicrophoneListener()
            }
            handler.removeCallbacksAndMessages(null)
            batchesFolder.cleanup()
        }

        super.stop()
    }

    override fun resume() {
        super.resume()
        createAmplitudesTimer()
    }

    override fun resolveForegroundServiceType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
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

    // ==== Amplitude related ====
    private fun getAmplitudeAmount(): Int = amplitudesAmount

    private fun getAmplitude(): Int {
        if (usingZeroGapEngine) {
            return zeroGapEngine?.maxAmplitude ?: 0
        }
        val currentRecorder = recorder ?: return 0
        return try {
            currentRecorder.maxAmplitude
        } catch (error: IllegalStateException) {
            0
        } catch (error: RuntimeException) {
            0
        }
    }

    private fun updateAmplitude() {
        if (state !== RecorderState.RECORDING) {
            return
        }

        amplitudes.add(getAmplitude())
        onAmplitudeChange?.invoke(amplitudes)

        // Delete old amplitudes
        if (amplitudes.size > getAmplitudeAmount()) {
            // Should be more efficient than dropping the elements, getting a new list
            // clearing old list and adding new elements to it
            repeat(amplitudes.size - getAmplitudeAmount()) {
                amplitudes.removeAt(0)
            }
        }

        handler.postDelayed(::updateAmplitude, 100)
    }

    private fun createAmplitudesTimer() {
        handler.postDelayed(::updateAmplitude, 100)
    }

    // ==== Audio device related ====

    /// Tell Android to use the correct bluetooth microphone, if any selected
    private fun startAudioDevice() {
        val mic = selectedMicrophone ?: return
        if (activeCommunicationDeviceId == mic.deviceInfo.id) {
            return
        }

        val audioManager = getSystemService(AUDIO_SERVICE)!! as AudioManager

        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.setCommunicationDevice(mic.deviceInfo)
            } else {
                @Suppress("DEPRECATION")
                audioManager.startBluetoothSco()
            }
            activeCommunicationDeviceId = mic.deviceInfo.id
        }.onFailure { error ->
            Log.w("AudioRecorderService", "Failed to start audio device", error)
        }
    }

    private fun clearAudioDevice() {
        if (activeCommunicationDeviceId == null) {
            return
        }

        val audioManager = getSystemService(AUDIO_SERVICE)!! as AudioManager

        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                audioManager.stopBluetoothSco()
            }
        }
        activeCommunicationDeviceId = null
    }

    private fun getNameForMediaFile() =
        "${batchesFolder.mediaPrefix}$counter.${settings.audioRecorderSettings.fileExtension}"

    // ==== Actual recording related ====
    private fun createRecorder(): MediaRecorder {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(this)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }.apply {
            val audioSettings = settings.audioRecorderSettings

            // Audio Source is kinda strange, here are my experimental findings using a Pixel 7 Pro
            // and Redmi Buds 3 Pro:
            // - MIC: Uses the bottom microphone of the phone (17)
            // - CAMCORDER: Uses the top microphone of the phone (2)
            // - VOICE_COMMUNICATION: Uses the bottom microphone of the phone (17)
            // - DEFAULT: Uses the bottom microphone of the phone (17)
            setAudioSource(MediaRecorder.AudioSource.MIC)

            when (batchesFolder.type) {
                BatchesFolder.BatchType.INTERNAL -> {
                    setOutputFile(
                        batchesFolder.asInternalGetFile(
                            counter,
                            audioSettings.fileExtension
                        ).absolutePath
                    )
                }

                BatchesFolder.BatchType.CUSTOM -> {
                    setOutputFile(
                        batchesFolder.asCustomGetFileDescriptor(
                            counter,
                            audioSettings.fileExtension
                        )
                    )
                }

                BatchesFolder.BatchType.MEDIA -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        setOutputFile(
                            batchesFolder.asMediaGetScopedStorageFileDescriptor(
                                getNameForMediaFile(),
                                "audio/${audioSettings.fileExtension}"
                            )
                        )
                    } else {
                        val name = getNameForMediaFile()
                        val file = batchesFolder.asMediaGetLegacyFile(name)

                        setOutputFile(file.absolutePath)
                    }
                }
            }

            setOutputFormat(audioSettings.getOutputFormat())

            setAudioEncoder(audioSettings.getEncoder())
            setAudioEncodingBitRate(audioSettings.bitRate)
            setAudioSamplingRate(audioSettings.getSamplingRate())
            setOnErrorListener(OnErrorListener { _, _, _ ->
                onError()
            })
        }
    }

    // ==== Microphone related ====
    private fun releaseRecorderOnly() {
        val zg = zeroGapEngine
        if (zg != null) {
            zeroGapEngine = null
            usingZeroGapEngine = false
            runCatching { zg.stop() }
            markSegmentEnded()
        }
        val oldRecorder = recorder ?: return
        recorder = null
        runCatching { oldRecorder.stop() }
        runCatching { oldRecorder.reset() }
        runCatching { oldRecorder.release() }
        markSegmentEnded()
    }

    fun changeMicrophone(microphone: MicrophoneInfo?) {
        synchronized(recorderLock) {
            selectedMicrophone = microphone
            onSelectedMicrophoneChange(microphone)
            clearAudioDevice()
        }

        if (state == RecorderState.RECORDING) {
            startNewCycle()
        }
    }

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            super.onAudioDevicesAdded(addedDevices)

            if (selectedMicrophone == null) {
                return
            }

            // We can't compare the ID, as it seems to be changing on each reconnect
            val newDevice = addedDevices?.find {
                it.productName == selectedMicrophone!!.deviceInfo.productName &&
                        it.isSink == selectedMicrophone!!.deviceInfo.isSink &&
                        it.type == selectedMicrophone!!.deviceInfo.type && (
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            it.address == selectedMicrophone!!.deviceInfo.address
                        } else true
                        )
            }
            if (newDevice != null) {
                changeMicrophone(MicrophoneInfo.fromDeviceInfo(newDevice))

                onMicrophoneReconnected()
            }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            super.onAudioDevicesRemoved(removedDevices)

            if (selectedMicrophone == null) {
                return
            }

            if (removedDevices?.find { it.id == selectedMicrophone!!.deviceInfo.id } != null) {
                onMicrophoneDisconnected()
            }
        }
    }

    private fun registerMicrophoneListener() {
        val audioManager = getSystemService(Context.AUDIO_SERVICE)!! as AudioManager

        audioManager.registerAudioDeviceCallback(
            audioDeviceCallback,
            Handler(Looper.getMainLooper())
        )
    }

    private fun unregisterMicrophoneListener() {
        val audioManager = getSystemService(Context.AUDIO_SERVICE)!! as AudioManager

        audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
    }

    private fun resolveActiveExtension(): String =
        if (usingZeroGapEngine) "aac" else settings.audioRecorderSettings.fileExtension

    override fun getRecoverableRecordingInformation() =
        RecordingInformation(
            folderPath = batchesFolder.exportFolderForSettings(),
            recordingStart = recordingStart,
            maxDuration = settings.maxDuration,
            batchesAmount = batchesFolder.countBatchFiles(),
            fileExtension = resolveActiveExtension(),
            intervalDuration = settings.intervalDuration,
            type = RecordingInformation.Type.AUDIO,
            totalDurationMs = getEffectiveRecordedDurationMs()
                .coerceAtMost(settings.maxDuration)
                .takeIf { it > 0L },
            bookmarkedSegments = getBookmarkedSegmentsSnapshot(),
            bookmarks = getBookmarksSnapshot(),
        )

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // 用户从近期任务划掉界面时，同步停止并封口当前音频分段且等待 DataStore 落盘
        if (state == RecorderState.RECORDING) {
            synchronized(recorderLock) {
                releaseRecorderOnly()
                batchesFolder.cleanup()
            }
            runBlocking {
                withTimeoutOrNull(800L) {
                    persistLastRecordingSnapshotBlocking()
                }
            }
            if (state == RecorderState.RECORDING) {
                runCatching { startNewCycle() }
            }
        } else if (state == RecorderState.PAUSED) {
            runBlocking {
                withTimeoutOrNull(800L) {
                    persistLastRecordingSnapshotBlocking()
                }
            }
        }
    }

    // ==== Settings ====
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
            fileExtension = resolveActiveExtension(),
            intervalDuration = settings.intervalDuration,
            type = RecordingInformation.Type.AUDIO,
            totalDurationMs = measuredDurationMs,
            bookmarkedSegments = getBookmarkedSegmentsSnapshot(),
            bookmarks = getBookmarksSnapshot(),
        )
    }
}
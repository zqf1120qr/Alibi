package app.myzel394.alibi.services

import android.annotation.SuppressLint
import android.app.Notification
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import app.myzel394.alibi.NotificationHelper
import app.myzel394.alibi.enums.RecorderState
import app.myzel394.alibi.ui.utils.PermissionHelper
import kotlinx.serialization.json.Json
import java.time.LocalDateTime
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit


abstract class RecorderService : LifecycleService() {
    private val binder = RecorderBinder()

    private var isPaused: Boolean = false
    lateinit var recordingStart: LocalDateTime
        private set
    private lateinit var recordingTimeTimer: ScheduledExecutorService
    private var notificationDetails: RecorderNotificationHelper.NotificationDetails? = null
    private var wakeLock: PowerManager.WakeLock? = null

    var state = RecorderState.IDLE
        private set

    var onStateChange: ((RecorderState) -> Unit)? = null
    var onError: () -> Unit = {}
    var onRecordingTimeChange: ((Long) -> Unit)? = null

    var recordingTime = 0L
        private set

    protected open fun start() {
        acquireWakeLock()
        createRecordingTimeTimer()
    }

    protected open fun pause() {
        isPaused = true
        releaseWakeLock()

        if (::recordingTimeTimer.isInitialized) {
            recordingTimeTimer.shutdownNow()
        }
    }

    protected open fun resume() {
        acquireWakeLock()
        createRecordingTimeTimer()
    }

    protected open suspend fun stop() {
        releaseWakeLock()
        if (::recordingTimeTimer.isInitialized) {
            recordingTimeTimer.shutdownNow()
        }
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        runCatching {
            if (wakeLock == null) {
                val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
                wakeLock = powerManager.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "alibi:RecorderWakeLock"
                ).apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld == false) {
                // 12 小时兜底超时，防止极端情况下 WakeLock 永久泄漏
                wakeLock?.acquire(12 * 60 * 60 * 1000L)
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        }
    }

    protected open fun resolveForegroundServiceType(): Int = 0

    protected abstract fun startForegroundService()

    @SuppressLint("MissingPermission")
    protected fun updateForegroundNotification(notification: Notification) {
        runCatching {
            ServiceCompat.startForeground(
                this,
                NotificationHelper.RECORDER_CHANNEL_NOTIFICATION_ID,
                notification,
                resolveForegroundServiceType(),
            )
        }
        if (PermissionHelper.hasNotificationPermission(this)) {
            runCatching {
                NotificationManagerCompat.from(this).notify(
                    NotificationHelper.RECORDER_CHANNEL_NOTIFICATION_ID,
                    notification,
                )
            }
        }
    }

    fun startRecording() {
        // 确保每次新录制都从 0 秒和干净状态重新开始，避免服务实例复用时沿用上次计时
        recordingTime = 0L
        isPaused = false
        if (state != RecorderState.IDLE) {
            state = RecorderState.IDLE
        }
        recordingStart = LocalDateTime.now()

        startForegroundService()
        changeState(RecorderState.RECORDING)

        try {
            start()
        } catch (error: RuntimeException) {
            error.printStackTrace()

            if (error !is AvoidErrorDialogError) {
                onError()
            }
        }
    }

    suspend fun stopRecording() {
        changeState(RecorderState.STOPPED)
        stop()
    }

    fun pauseRecording() {
        changeState(RecorderState.PAUSED)
    }

    fun resumeRecording() {
        changeState(RecorderState.RECORDING)
    }

    fun destroy() {
        releaseWakeLock()
        if (::recordingTimeTimer.isInitialized) {
            recordingTimeTimer.shutdownNow()
        }
        recordingTime = 0L
        isPaused = false
        state = RecorderState.IDLE
        NotificationManagerCompat.from(this).apply {
            cancel(NotificationHelper.RECORDER_CHANNEL_NOTIFICATION_ID)
            cancel(NotificationHelper.RECORDER_ALERT_NOTIFICATION_ID)
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        releaseWakeLock()
        if (::recordingTimeTimer.isInitialized) {
            recordingTimeTimer.shutdownNow()
        }
        recordingTime = 0L
        isPaused = false
        state = RecorderState.IDLE
        super.onDestroy()
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return binder
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            "init" -> {
                notificationDetails = intent.getStringExtra("notificationDetails")?.let {
                    Json.decodeFromString(
                        RecorderNotificationHelper.NotificationDetails.serializer(),
                        it
                    )
                }
            }

            "changeState" -> {
                val newState = intent.getStringExtra("newState")?.let {
                    RecorderState.valueOf(it)
                } ?: RecorderState.STOPPED
                changeState(newState)
            }

            ACTION_SAVE_NOW -> {
                onSaveNowRequested()
            }

            ACTION_BOOKMARK -> {
                onBookmarkRequested()
            }
        }

        return super.onStartCommand(intent, flags, startId)
    }

    protected open fun onSaveNowRequested() {}

    protected open fun onBookmarkRequested() {}

    companion object {
        const val ACTION_SAVE_NOW = "app.myzel394.alibi.service.SAVE_NOW"
        const val ACTION_BOOKMARK = "app.myzel394.alibi.service.BOOKMARK"
    }

    inner class RecorderBinder : Binder() {
        fun getService(): RecorderService = this@RecorderService
    }

    private fun createRecordingTimeTimer() {
        if (::recordingTimeTimer.isInitialized) {
            recordingTimeTimer.shutdownNow()
        }
        recordingTimeTimer = Executors.newSingleThreadScheduledExecutor().also {
            it.scheduleAtFixedRate(
                {
                    recordingTime += 1
                    onRecordingTimeChange?.invoke(recordingTime)
                },
                0,
                1,
                TimeUnit.SECONDS
            )
        }
    }

    // Used to change the state of the service
    // will internally call start() / pause() / resume() / stop()
    // Immediately after creating the service make sure to call `changeState(RecorderState.RECORDING)`
    @SuppressLint("MissingPermission")
    fun changeState(newState: RecorderState) {
        if (state == newState) {
            return
        }

        state = newState
        when (newState) {
            RecorderState.RECORDING -> {
                if (isPaused) {
                    resume()
                    isPaused = false
                }
                // `start` is handled by `startRecording`
            }

            RecorderState.PAUSED -> pause()

            else -> {}
        }

        // Update notification
        if (
            arrayOf(
                RecorderState.RECORDING,
                RecorderState.PAUSED
            ).contains(newState)
        ) {
            val notification = buildNotification()
            updateForegroundNotification(notification)
        }

        onStateChange?.invoke(newState)
    }

    protected fun getNotificationHelper(): RecorderNotificationHelper {
        return RecorderNotificationHelper(this, notificationDetails)
    }

    private fun buildNotification(): Notification {
        val notificationHelper = getNotificationHelper()

        return when (state) {
            RecorderState.RECORDING -> {
                notificationHelper.buildRecordingNotification(recordingTime)
            }

            RecorderState.PAUSED -> {
                notificationHelper.buildPausedNotification(recordingStart)
            }

            else -> {
                throw IllegalStateException("Notification can't be built in state $state")
            }
        }
    }


    // Throw this error if you show a dialog yourself.
    // This will prevent the service from showing their generic error dialog.
    class AvoidErrorDialogError : RuntimeException()
}
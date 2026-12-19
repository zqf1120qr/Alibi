package app.myzel394.alibi.services

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import app.myzel394.alibi.MainActivity
import app.myzel394.alibi.NotificationHelper
import app.myzel394.alibi.R
import app.myzel394.alibi.db.NotificationSettings
import app.myzel394.alibi.enums.RecorderState
import kotlinx.serialization.Serializable
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Calendar
import java.util.Date

data class RecorderNotificationHelper(
    val context: Context,
    val details: NotificationDetails? = null,
) {
    @Serializable
    data class NotificationDetails(
        val title: String,
        val description: String,
        val icon: Int,
        val isOngoing: Boolean,
    ) {
        companion object {
            fun fromNotificationSettings(
                context: Context,
                settings: NotificationSettings,
            ): NotificationDetails {
                return if (settings.preset == null) {
                    NotificationDetails(
                        settings.title,
                        settings.message,
                        settings.iconID,
                        settings.showOngoing,
                    )
                } else {
                    NotificationDetails(
                        context.getString(settings.preset.titleID),
                        context.getString(settings.preset.messageID),
                        settings.preset.iconID,
                        settings.preset.showOngoing,
                    )
                }
            }
        }
    }

    private fun getNotificationChangeStateIntent(
        newState: RecorderState,
        requestCode: Int
    ): PendingIntent {
        return PendingIntent.getService(
            context,
            requestCode,
            Intent(context, context::class.java).apply {
                action = "changeState"
                putExtra("newState", newState.name)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun getServiceActionIntent(
        actionName: String,
        requestCode: Int,
    ): PendingIntent {
        return PendingIntent.getService(
            context,
            requestCode,
            Intent(context, context::class.java).apply {
                action = actionName
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun getIconID(): Int = details?.icon ?: R.drawable.launcher_monochrome_noopacity

    private fun createBaseNotification(): NotificationCompat.Builder {
        return NotificationCompat.Builder(
            context,
            NotificationHelper.RECORDER_CHANNEL_ID
        )
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setSmallIcon(getIconID())
            .setContentIntent(
                PendingIntent.getActivity(
                    context,
                    0,
                    Intent(context, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            )
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setChronometerCountDown(false)
    }

    private fun getStringForRecorder(audioRes: Int, videoRes: Int): String =
        when (context::class.java) {
            AudioRecorderService::class.java -> context.getString(audioRes)

            VideoRecorderService::class.java -> context.getString(videoRes)

            else -> ""
        }

    fun buildStartingNotification(): Notification {
        return createBaseNotification()
            .setOngoing(details?.isOngoing ?: true)
            .setContentTitle(
                details?.title
                    ?: getStringForRecorder(
                        R.string.ui_audioRecorder_state_recording_title,
                        R.string.ui_videoRecorder_state_recording_title,
                    )
            )
            .setContentText(
                details?.description
                    ?: context.getString(R.string.ui_recorder_state_recording_description)
            )
            .build()
    }

    fun buildRecordingNotification(recordingTime: Long): Notification {
        val builder = createBaseNotification()
            .setUsesChronometer(details?.isOngoing ?: true)
            .setOngoing(details?.isOngoing ?: true)
            .setShowWhen(details?.isOngoing ?: true)
            .setWhen(
                Date.from(
                    Calendar
                        .getInstance()
                        .also { it.add(Calendar.SECOND, -recordingTime.toInt()) }
                        .toInstant()
                ).time,
            )
            .addAction(
                R.drawable.ic_pause,
                context.getString(R.string.ui_recorder_action_pause_label),
                getNotificationChangeStateIntent(RecorderState.PAUSED, 2),
            )
            .setContentTitle(
                details?.title
                    ?: getStringForRecorder(
                        R.string.ui_audioRecorder_state_recording_title,
                        R.string.ui_videoRecorder_state_recording_title,
                    )
            )
            .setContentText(
                details?.description
                    ?: context.getString(R.string.ui_recorder_state_recording_description)
            )

        // 默认非伪装通知下提供“立即保存”和“打标”快捷操作；伪装模式下隐藏以保护隐私
        if (details == null) {
            builder
                .addAction(
                    R.drawable.ic_download,
                    context.getString(R.string.notification_action_saveNow),
                    getServiceActionIntent(RecorderService.ACTION_SAVE_NOW, 4),
                )
                .addAction(
                    R.drawable.ic_note,
                    context.getString(R.string.notification_action_bookmark),
                    getServiceActionIntent(RecorderService.ACTION_BOOKMARK, 5),
                )
        }

        return builder.build()
    }

    fun buildPausedNotification(start: LocalDateTime): Notification {
        return createBaseNotification()
            .setContentTitle(context.getString(R.string.ui_recorder_state_paused_title))
            .setContentText(context.getString(R.string.ui_recorder_state_paused_description))
            .setOngoing(false)
            .setUsesChronometer(false)
            .setWhen(Date.from(start.atZone(ZoneId.systemDefault()).toInstant()).time)
            .addAction(
                R.drawable.ic_play,
                context.getString(R.string.ui_recorder_action_resume_label),
                getNotificationChangeStateIntent(RecorderState.RECORDING, 3),
            )
            .build()
    }

    fun buildCameraPreemptedNotification(): Notification {
        val title = details?.title
            ?: context.getString(R.string.ui_videoRecorder_state_cameraPreempted_title)
        val text = details?.description?.let { "$it (⏸)" }
            ?: context.getString(R.string.ui_videoRecorder_state_cameraPreempted_description)

        return createBaseNotification()
            .setOngoing(details?.isOngoing ?: true)
            .setUsesChronometer(false)
            .setContentTitle(title)
            .setContentText(text)
            .build()
    }

    fun buildCameraPreemptedAlertNotification(): Notification? {
        if (details != null) {
            // 伪装通知模式下不发送显性相机占用横幅提醒
            return null
        }
        return NotificationCompat.Builder(
            context,
            NotificationHelper.RECORDER_ALERT_CHANNEL_ID
        )
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setSmallIcon(getIconID())
            .setContentTitle(context.getString(R.string.ui_videoRecorder_state_cameraPreempted_title))
            .setContentText(context.getString(R.string.ui_videoRecorder_state_cameraPreempted_description))
            .setAutoCancel(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    context,
                    0,
                    Intent(context, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            )
            .build()
    }

    fun buildCameraReconnectedAlertNotification(): Notification? {
        if (details != null) {
            return null
        }
        return NotificationCompat.Builder(
            context,
            NotificationHelper.RECORDER_ALERT_CHANNEL_ID
        )
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setSmallIcon(getIconID())
            .setContentTitle(context.getString(R.string.ui_videoRecorder_state_cameraReconnected_title))
            .setContentText(context.getString(R.string.ui_videoRecorder_state_cameraReconnected_description))
            .setAutoCancel(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    context,
                    0,
                    Intent(context, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            )
            .build()
    }

    fun buildStatusAlertNotification(title: String, message: String): Notification? {
        if (details != null) {
            return null
        }
        return NotificationCompat.Builder(
            context,
            NotificationHelper.RECORDER_ALERT_CHANNEL_ID
        )
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setSmallIcon(getIconID())
            .setContentTitle(title)
            .setContentText(message)
            .setAutoCancel(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    context,
                    0,
                    Intent(context, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            )
            .build()
    }
}
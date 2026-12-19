package app.myzel394.alibi.ui.models

import android.Manifest
import android.content.Context
import android.content.Intent
import androidx.camera.core.CameraSelector
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewModelScope
import app.myzel394.alibi.db.AppSettings
import app.myzel394.alibi.db.RecordingInformation
import app.myzel394.alibi.enums.RecorderState
import app.myzel394.alibi.helpers.VideoBatchesFolder
import app.myzel394.alibi.services.VideoRecorderService
import app.myzel394.alibi.ui.utils.CameraInfo
import app.myzel394.alibi.ui.utils.PermissionHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class VideoRecorderModel :
    BaseRecorderModel<RecordingInformation, VideoBatchesFolder, VideoRecorderService>() {
    override var batchesFolder: VideoBatchesFolder? = null
    override val intentClass = VideoRecorderService::class.java

    var enableAudio by mutableStateOf(true)
    var cameraID by mutableIntStateOf(CameraInfo.Lens.BACK.androidValue)

    override val isInRecording: Boolean
        get() = super.isInRecording

    var isStartingRecording by mutableStateOf(true)
        private set

    var activeVideoSpecSummary by mutableStateOf<String?>(null)
        private set

    var videoFallbackNotice by mutableStateOf<String?>(null)

    val cameraSelector: CameraSelector
        get() = CameraSelector.Builder().requireLensFacing(cameraID).build()

    override fun reset() {
        super.reset()
        activeVideoSpecSummary = null
        videoFallbackNotice = null
    }

    fun init(context: Context) {
        enableAudio = PermissionHelper.hasGranted(context, Manifest.permission.RECORD_AUDIO)
        cameraID = CameraInfo.Lens.BACK.androidValue
    }

    override fun startRecording(context: Context, settings: AppSettings) {
        // 所有新录制的临时环形分片统一写入应用私有高速目录，导出时再写入目标位置
        batchesFolder = VideoBatchesFolder.viaInternalFolder(context)

        super.startRecording(context, settings)
    }

    override fun onServiceConnected(service: VideoRecorderService) {
        // `onServiceConnected` may be called when reconnecting to the service,
        // so we only want to actually start the recording if the service is idle and thus
        // not already recording
        if (service.state == RecorderState.IDLE) {
            isStartingRecording = true

            service.clearAllRecordings()
            service.startRecording()
            onRecordingStart()
        } else {
            isStartingRecording = false
        }

        service.onCameraControlAvailable = {
            isStartingRecording = false
        }
        activeVideoSpecSummary = service.activeVideoSpecSummary
        videoFallbackNotice = service.lastFallbackNotice
        service.onVideoSpecResolved = { summary, fallbackNotice ->
            viewModelScope.launch(Dispatchers.Main) {
                activeVideoSpecSummary = summary
                if (fallbackNotice != null) {
                    videoFallbackNotice = fallbackNotice
                }
            }
        }

        recorderState = service.state
        recordingTime = service.recordingTime
    }

    override fun handleIntent(intent: Intent) =
        intent.apply {
            putExtra("cameraID", cameraID)
            putExtra("enableAudio", enableAudio)
        }
}
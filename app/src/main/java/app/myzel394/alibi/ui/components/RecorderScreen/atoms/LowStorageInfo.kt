package app.myzel394.alibi.ui.components.RecorderScreen.atoms

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.myzel394.alibi.R
import app.myzel394.alibi.db.AppSettings
import app.myzel394.alibi.helpers.BatchesFolder
import app.myzel394.alibi.helpers.VideoBatchesFolder
import app.myzel394.alibi.ui.components.atoms.MessageBox
import app.myzel394.alibi.ui.components.atoms.MessageType
import app.myzel394.alibi.ui.components.atoms.VisualDensity

@Composable
fun LowStorageInfo(
    modifier: Modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
    appSettings: AppSettings,
) {
    val context = LocalContext.current
    val availableBytes =
        VideoBatchesFolder.viaInternalFolder(context).getAvailableBytes() ?: return

    val durationMinutes = (appSettings.maxDuration / 1000 / 60).coerceAtLeast(1)
    val audioRequiredBytes = durationMinutes * BatchesFolder.requiredBytesForOneMinuteOfAudio(appSettings)
    val videoRequiredBytes = durationMinutes * BatchesFolder.requiredBytesForOneMinuteOfVideo(appSettings)

    // 预留 10% 余量，分别判断音频与视频存储充足性
    val isLowForAudio = availableBytes < audioRequiredBytes * 1.1
    val isLowForVideo = availableBytes < videoRequiredBytes * 1.1

    if (isLowForAudio || isLowForVideo) {
        Box(modifier = modifier) {
            BoxWithConstraints {
                val isLarge = maxHeight > 600.dp

                MessageBox(
                    type = MessageType.WARNING,
                    message = if (isLowForAudio) {
                        stringResource(R.string.ui_recorder_lowOnStorage_hint)
                    } else {
                        stringResource(R.string.ui_recorder_lowOnStorage_videoHint)
                    },
                    density = if (isLarge) VisualDensity.COMFORTABLE else VisualDensity.COMPACT
                )
            }
        }
    }
}

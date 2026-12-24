package app.camera.alibi.ui.components.RecorderScreen.molecules

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.camera.alibi.ui.utils.formatDuration
import app.camera.alibi.ui.utils.rememberInitialRecordingAnimation
import java.time.LocalDateTime

@Composable
fun RecordingStatus(
    recordingTime: Long,
    progress: Float,
    recordingStart: LocalDateTime,
    maxDuration: Long,
    progressModifier: Modifier = Modifier.width(120.dp),
    isPaused: Boolean = false,
    modifier: Modifier = Modifier,
    extraContent: @Composable RowScope.() -> Unit = {},
) {
    val animateIn = rememberInitialRecordingAnimation(recordingTime)

    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.86f),
        border = BorderStroke(
            0.5.dp,
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
        ),
        tonalElevation = 1.dp,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = formatDuration(recordingTime * 1000),
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontFeatureSettings = "tnum",
                    ),
                    color = if (isPaused) {
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                )
                extraContent()
            }

            AnimatedVisibility(
                visible = animateIn,
                enter = expandHorizontally(tween(600)),
            ) {
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = progressModifier.height(2.dp),
                    trackColor = MaterialTheme.colorScheme.surfaceVariant,
                    drawStopIndicator = { },
                    gapSize = 0.dp,
                )
            }
        }
    }
}
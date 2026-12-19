package app.myzel394.alibi.ui.components.RecorderScreen.organisms

import android.content.res.Configuration
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredWidthIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Save
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import app.myzel394.alibi.R
import app.myzel394.alibi.db.AppSettings
import app.myzel394.alibi.ui.BIG_PRIMARY_BUTTON_MAX_WIDTH
import app.myzel394.alibi.ui.BIG_PRIMARY_BUTTON_SIZE
import app.myzel394.alibi.ui.components.RecorderScreen.atoms.LowStorageInfo
import app.myzel394.alibi.ui.components.RecorderScreen.molecules.AudioRecordingStart
import app.myzel394.alibi.ui.components.RecorderScreen.molecules.QuickMaxDurationSelector
import app.myzel394.alibi.ui.components.RecorderScreen.molecules.VideoRecordingStart
import app.myzel394.alibi.ui.effects.rememberLifecycleTick
import app.myzel394.alibi.ui.models.AudioRecorderModel
import app.myzel394.alibi.ui.models.VideoRecorderModel
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

@Composable
fun StartRecording(
    audioRecorder: AudioRecorderModel,
    videoRecorder: VideoRecorderModel,
    // Loading this from parent, because if we load it ourselves
    // and permissions have already been granted, initial
    // settings will be used, instead of the actual settings.
    appSettings: AppSettings,
    onSaveLastRecording: () -> Unit,
    onHideTopBar: () -> Unit,
    onShowTopBar: () -> Unit,
    showAudioRecorder: Boolean,
) {
    val context = LocalContext.current
    val orientation = LocalConfiguration.current.orientation

    var showQuickMaxDurationSelector by rememberSaveable {
        mutableStateOf(false)
    }

    val label = stringResource(
        R.string.ui_recorder_action_start_description_2,
        appSettings.maxDuration / 1000 / 60
    )
    val annotatedDescription = buildAnnotatedString {
        append(stringResource(R.string.ui_recorder_action_start_description_1))

        withLink(
            LinkAnnotation.Clickable(
                tag = "minutes",
                styles = TextLinkStyles(
                    style = SpanStyle(background = MaterialTheme.colorScheme.surfaceVariant),
                ),
                linkInteractionListener = {
                    showQuickMaxDurationSelector = true
                },
            )
        ) {
            append(label)
        }

        append(stringResource(R.string.ui_recorder_action_start_description_3))
    }

    if (showQuickMaxDurationSelector) {
        QuickMaxDurationSelector(
            onDismiss = {
                showQuickMaxDurationSelector = false
            },
        )
    }

    BoxWithConstraints {
        val isLargeDisplay =
            maxWidth > 250.dp && maxHeight > 600.dp && orientation == Configuration.ORIENTATION_PORTRAIT

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(bottom = if (orientation == Configuration.ORIENTATION_PORTRAIT) 0.dp else 16.dp),
            verticalArrangement = Arrangement.SpaceBetween,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            when (orientation) {
                Configuration.ORIENTATION_LANDSCAPE -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (showAudioRecorder)
                            AudioRecordingStart(
                                audioRecorder = audioRecorder,
                                appSettings = appSettings,
                            )
                        VideoRecordingStart(
                            videoRecorder = videoRecorder,
                            appSettings = appSettings,
                            onHideAudioRecording = onHideTopBar,
                            onShowAudioRecording = onShowTopBar,
                            showPreview = !showAudioRecorder,
                        )
                    }
                }

                else -> {
                    Spacer(modifier = Modifier.weight(1f))

                    if (showAudioRecorder)
                        AudioRecordingStart(
                            audioRecorder = audioRecorder,
                            appSettings = appSettings,
                            useLargeButtons = isLargeDisplay,
                        )
                    VideoRecordingStart(
                        videoRecorder = videoRecorder,
                        appSettings = appSettings,
                        onHideAudioRecording = onHideTopBar,
                        onShowAudioRecording = onShowTopBar,
                        showPreview = !showAudioRecorder,
                        useLargeButtons = isLargeDisplay,
                    )
                }
            }


            val resumeTick = rememberLifecycleTick()
            val hasLastRecordingAvailable = remember(appSettings.lastRecording, resumeTick) {
                appSettings.lastRecording?.hasRecordingsAvailable(context) == true
            }
            Column(
                modifier = Modifier
                    .weight(1f),
                verticalArrangement = Arrangement.Bottom,
            ) {
                if (hasLastRecordingAvailable) {
                    val lastRecording = appSettings.lastRecording!!
                    val label = stringResource(
                        R.string.ui_recorder_action_saveOldRecording_label,
                        DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
                            .format(lastRecording.recordingStart),
                    )
                    androidx.compose.material3.FilledTonalButton(
                        modifier = Modifier
                            .fillMaxWidth()
                            .requiredWidthIn(max = BIG_PRIMARY_BUTTON_MAX_WIDTH)
                            .height(BIG_PRIMARY_BUTTON_SIZE)
                            .semantics {
                                contentDescription = label
                            },
                        onClick = onSaveLastRecording,
                        contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
                    ) {
                        Icon(
                            Icons.Default.Save,
                            contentDescription = null,
                            modifier = Modifier.size(ButtonDefaults.IconSize),
                        )
                        Spacer(modifier = Modifier.width(ButtonDefaults.IconSpacing))
                        Text(label)
                    }
                } else {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Image(
                            painter = painterResource(R.drawable.launcher_monochrome_noopacity),
                            contentDescription = null,
                            colorFilter = ColorFilter.tint(MaterialTheme.colorScheme.onSurfaceVariant),
                            modifier = Modifier
                                .size(ButtonDefaults.IconSize)
                        )

                        Spacer(modifier = Modifier.width(ButtonDefaults.IconSpacing))

                        Text(
                            text = annotatedDescription,
                            modifier = Modifier
                                .widthIn(max = 300.dp)
                                .fillMaxWidth(),
                            style = MaterialTheme.typography.bodySmall.copy(
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            ),
                        )
                    }
                }
            }

            LowStorageInfo(
                modifier = if (isLargeDisplay) Modifier
                    .padding(16.dp)
                    .widthIn(max = 400.dp) else Modifier
                    .fillMaxWidth()
                    .padding(4.dp),
                appSettings = appSettings
            )
        }
    }
}
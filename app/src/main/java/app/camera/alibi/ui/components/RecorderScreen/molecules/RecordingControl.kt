package app.camera.alibi.ui.components.RecorderScreen.molecules

import android.content.res.Configuration
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.camera.alibi.R
import app.camera.alibi.ui.components.RecorderScreen.atoms.ConfirmDeletionDialog
import app.camera.alibi.ui.utils.rememberInitialRecordingAnimation
import kotlinx.coroutines.delay

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun RecordingControl(
    modifier: Modifier = Modifier,
    orientation: Int = LocalConfiguration.current.orientation,
    initialDelay: Long = 0L,
    isPaused: Boolean,
    recordingTime: Long,
    onDelete: () -> Unit,
    onPauseResume: () -> Unit,
    onSaveAndStop: () -> Unit,
    onSaveCurrent: () -> Unit,
    bookmarkCount: Int = 0,
    onAddBookmark: (() -> Unit)? = null,
    onEnterBlackout: (() -> Unit)? = null,
    onOpenPreview: (() -> Unit)? = null,
) {
    val haptic = LocalHapticFeedback.current
    val animateIn = rememberInitialRecordingAnimation(recordingTime)

    var controlsReady by rememberSaveable { mutableStateOf(false) }
    val controlsAlpha by animateFloatAsState(
        targetValue = if (controlsReady) 1f else 0f,
        animationSpec = tween(durationMillis = 350),
        label = "controlsAlpha",
    )

    LaunchedEffect(animateIn) {
        if (animateIn) {
            if (initialDelay > 0L) delay(initialDelay)
            controlsReady = true
        }
    }

    var showDeleteDialog by remember { mutableStateOf(false) }
    if (showDeleteDialog) {
        ConfirmDeletionDialog(
            onDismiss = { showDeleteDialog = false },
            onConfirm = {
                showDeleteDialog = false
                onDelete()
            },
        )
    }

    val deleteLabel = stringResource(R.string.ui_recorder_action_delete_label)
    val previewLabel = stringResource(R.string.ui_recorder_action_preview)
    val bookmarkLabel = if (bookmarkCount > 0) {
        stringResource(R.string.ui_recorder_action_bookmark_count, bookmarkCount)
    } else {
        stringResource(R.string.ui_recorder_action_bookmark)
    }
    val blackoutLabel = stringResource(R.string.ui_recorder_action_blackout)
    val pauseResumeLabel = stringResource(
        if (isPaused) R.string.ui_recorder_action_resume_label
        else R.string.ui_recorder_action_pause_label
    )
    val saveLabel = stringResource(R.string.ui_recorder_action_save_label)
    val iconColor = MaterialTheme.colorScheme.onSurfaceVariant

    Surface(
        modifier = modifier.alpha(controlsAlpha),
        shape = RoundedCornerShape(28.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.9f),
        border = BorderStroke(
            0.5.dp,
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
        ),
        tonalElevation = 2.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .semantics { contentDescription = deleteLabel }
                    .clickable(enabled = controlsReady) { showDeleteDialog = true },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Default.Close,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = iconColor,
                )
            }

            if (onOpenPreview != null) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .semantics { contentDescription = previewLabel }
                        .clickable(enabled = controlsReady, onClick = onOpenPreview),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Default.Replay,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = iconColor,
                    )
                }
            }

            if (onAddBookmark != null) {
                Row(
                    modifier = Modifier
                        .clip(CircleShape)
                        .semantics { contentDescription = bookmarkLabel }
                        .clickable(enabled = controlsReady) {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onAddBookmark()
                        }
                        .padding(horizontal = if (bookmarkCount > 0) 8.dp else 10.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Icon(
                        if (bookmarkCount > 0) Icons.Default.Bookmark else Icons.Default.BookmarkAdd,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = if (bookmarkCount > 0) MaterialTheme.colorScheme.primary else iconColor,
                    )
                    if (bookmarkCount > 0) {
                        Text(
                            text = bookmarkCount.toString(),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }

            if (onEnterBlackout != null) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .semantics { contentDescription = blackoutLabel }
                        .clickable(enabled = controlsReady, onClick = onEnterBlackout),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Default.DarkMode,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = iconColor,
                    )
                }
            }

            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .semantics { contentDescription = pauseResumeLabel }
                    .clickable(enabled = controlsReady, onClick = onPauseResume),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    if (isPaused) Icons.Default.PlayArrow else Icons.Default.Pause,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = iconColor,
                )
            }

            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primaryContainer)
                    .semantics { contentDescription = saveLabel }
                    .combinedClickable(
                        enabled = controlsReady,
                        interactionSource = remember { MutableInteractionSource() },
                        indication = ripple(
                            bounded = true,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        ),
                        onClick = onSaveAndStop,
                        onLongClick = onSaveCurrent,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Default.Check,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
        }
    }
}
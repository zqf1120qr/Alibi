package app.myzel394.alibi.ui.components.RecorderScreen.atoms

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.myzel394.alibi.R

@Composable
fun RecorderErrorDialog(
    onClose: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onClose,
        icon = {
            Icon(
                Icons.Default.Warning,
                contentDescription = null,
            )
        },
        title = {
            Text(stringResource(R.string.ui_recorder_error_recording_title))
        },
        text = {
            Text(stringResource(R.string.ui_recorder_error_recording_description))
        },
        confirmButton = {
            TextButton(onClick = onClose) {
                Text(stringResource(R.string.dialog_close_neutral_label))
            }
        }
    )
}

@Composable
fun SaveErrorDialog(
    errorDetail: String?,
    onClose: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onClose,
        icon = {
            Icon(
                Icons.Default.Warning,
                contentDescription = null,
            )
        },
        title = {
            Text(stringResource(R.string.ui_recorder_error_save_title))
        },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.ui_recorder_error_save_description))
                if (!errorDetail.isNullOrBlank()) {
                    Text(
                        text = errorDetail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onClose) {
                Text(stringResource(R.string.dialog_close_neutral_label))
            }
        }
    )
}
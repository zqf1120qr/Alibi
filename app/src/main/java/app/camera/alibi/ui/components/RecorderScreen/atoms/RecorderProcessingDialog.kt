package app.camera.alibi.ui.components.RecorderScreen.atoms

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.camera.alibi.R
import app.camera.alibi.ui.utils.KeepScreenOn

@Composable
fun RecorderProcessingDialog(
    progress: Float?,
) {
    KeepScreenOn()
    AlertDialog(
        onDismissRequest = { },
        title = {
            Text(
                stringResource(R.string.ui_recorder_action_save_processing_dialog_title),
                style = MaterialTheme.typography.titleMedium,
            )
        },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(
                    stringResource(R.string.ui_recorder_action_save_processing_dialog_description),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (progress == null)
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                else
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier.fillMaxWidth(),
                    )
            }
        },
        confirmButton = {}
    )
}
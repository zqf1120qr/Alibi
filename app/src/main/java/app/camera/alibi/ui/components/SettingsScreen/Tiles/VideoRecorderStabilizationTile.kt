package app.camera.alibi.ui.components.SettingsScreen.Tiles

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.VideoStable
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.camera.alibi.R
import app.camera.alibi.dataStore
import app.camera.alibi.db.AppSettings
import app.camera.alibi.db.VideoRecorderSettings
import app.camera.alibi.helpers.CameraCapabilitiesProbe.CameraCapabilityInfo
import app.camera.alibi.ui.components.atoms.SettingsTile
import app.camera.alibi.ui.utils.CameraInfo
import kotlinx.coroutines.launch

@Composable
fun VideoRecorderStabilizationTile(
    settings: AppSettings,
    capabilities: List<CameraCapabilityInfo> = emptyList(),
) {
    val scope = rememberCoroutineScope()
    val dataStore = LocalContext.current.dataStore
    val selectedMode = settings.videoRecorderSettings.stabilizationMode

    val primaryBackCap = capabilities.firstOrNull { it.lens == CameraInfo.Lens.BACK }
        ?: capabilities.firstOrNull()

    val supportSummary = primaryBackCap?.let { cap ->
        when {
            cap.supportsAnyEis && cap.supportsCamera2Ois ->
                stringResource(R.string.ui_settings_option_videoStabilization_support_eisAndOis)
            cap.supportsAnyEis ->
                stringResource(R.string.ui_settings_option_videoStabilization_support_eisOnly)
            cap.supportsCamera2Ois ->
                stringResource(R.string.ui_settings_option_videoStabilization_support_oisOnly)
            else ->
                stringResource(R.string.ui_settings_option_videoStabilization_support_none)
        }
    }

    val modeHint = when (selectedMode) {
        VideoRecorderSettings.StabilizationMode.AUTO ->
            stringResource(R.string.ui_settings_option_videoStabilization_hint_auto)
        VideoRecorderSettings.StabilizationMode.OPTICAL ->
            stringResource(R.string.ui_settings_option_videoStabilization_hint_optical)
        VideoRecorderSettings.StabilizationMode.OFF ->
            stringResource(R.string.ui_settings_option_videoStabilization_hint_off)
    }

    fun updateMode(mode: VideoRecorderSettings.StabilizationMode) {
        scope.launch {
            dataStore.updateData {
                it.setVideoRecorderSettings(
                    it.videoRecorderSettings.setStabilizationMode(mode)
                )
            }
        }
    }

    SettingsTile(
        title = stringResource(R.string.ui_settings_option_videoStabilization_title),
        description = supportSummary,
        leading = {
            Icon(
                Icons.Default.VideoStable,
                contentDescription = null,
            )
        },
        extra = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 56.dp, end = 16.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val options = listOf(
                        VideoRecorderSettings.StabilizationMode.AUTO to R.string.ui_settings_option_videoStabilization_mode_auto,
                        VideoRecorderSettings.StabilizationMode.OPTICAL to R.string.ui_settings_option_videoStabilization_mode_optical,
                        VideoRecorderSettings.StabilizationMode.OFF to R.string.ui_settings_option_videoStabilization_mode_off,
                    )
                    options.forEach { (mode, labelRes) ->
                        FilterChip(
                            selected = selectedMode == mode,
                            onClick = { updateMode(mode) },
                            label = { Text(stringResource(labelRes)) },
                        )
                    }
                }
                Text(
                    text = modeHint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
    )
}

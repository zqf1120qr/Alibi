package app.myzel394.alibi.ui.components.SettingsScreen.Tiles

import androidx.camera.video.Quality
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.HighQuality
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.myzel394.alibi.R
import app.myzel394.alibi.dataStore
import app.myzel394.alibi.db.AppSettings
import app.myzel394.alibi.db.VideoRecorderSettings
import app.myzel394.alibi.helpers.CameraCapabilitiesProbe.CameraCapabilityInfo
import app.myzel394.alibi.ui.components.atoms.ExampleListRoulette
import app.myzel394.alibi.ui.components.atoms.SettingsTile
import app.myzel394.alibi.ui.utils.CameraInfo
import kotlinx.coroutines.launch

@Composable
fun VideoRecorderQualityTile(
    settings: AppSettings,
    capabilities: List<CameraCapabilityInfo> = emptyList(),
) {
    val QUALITY_NAME_TEXT_MAP = mapOf<Quality, String>(
        Quality.HIGHEST to stringResource(R.string.ui_settings_value_videoQuality_values_highest),
        Quality.UHD to stringResource(R.string.ui_settings_value_videoQuality_values_uhd),
        Quality.FHD to stringResource(R.string.ui_settings_value_videoQuality_values_fhd),
        Quality.HD to stringResource(R.string.ui_settings_value_videoQuality_values_hd),
        Quality.SD to stringResource(R.string.ui_settings_value_videoQuality_values_sd),
        Quality.LOWEST to stringResource(R.string.ui_settings_value_videoQuality_values_lowest),
    )

    val scope = rememberCoroutineScope()
    var showDialog by remember { mutableStateOf(false) }
    val dataStore = LocalContext.current.dataStore

    val primaryBackCap = capabilities.firstOrNull { it.lens == CameraInfo.Lens.BACK }
        ?: capabilities.firstOrNull()

    val nativeBadge = stringResource(R.string.ui_settings_videoQuality_badge_camerax)
    val camera2UnlockBadge = stringResource(R.string.ui_settings_videoQuality_badge_camera2Unlock)
    val unsupportedBadge = stringResource(R.string.ui_settings_videoQuality_badge_unsupported)

    fun badgeForQuality(quality: Quality): String? {
        val cap = primaryBackCap ?: return null
        return when (quality) {
            Quality.UHD -> when {
                cap.supportsCameraX4k -> nativeBadge
                cap.supportsCamera24k -> camera2UnlockBadge
                else -> unsupportedBadge
            }
            Quality.FHD -> when {
                "FHD" in cap.cameraXQualityKeys -> nativeBadge
                cap.supportsCamera21080p -> camera2UnlockBadge
                else -> unsupportedBadge
            }
            Quality.HD -> when {
                "HD" in cap.cameraXQualityKeys -> nativeBadge
                cap.camera2Sizes.any { it.isAtLeast720p } -> camera2UnlockBadge
                else -> unsupportedBadge
            }
            Quality.SD -> when {
                "SD" in cap.cameraXQualityKeys -> nativeBadge
                else -> null
            }
            else -> null
        }
    }

    fun updateValue(quality: Quality?) {
        scope.launch {
            dataStore.updateData {
                it.setVideoRecorderSettings(
                    it.videoRecorderSettings.setQuality(quality)
                )
            }
        }
    }

    if (showDialog) {
        AlertDialog(
            onDismissRequest = { showDialog = false },
            icon = {
                Icon(Icons.Default.HighQuality, contentDescription = null)
            },
            title = {
                Text(stringResource(R.string.ui_settings_option_videoQualityTile_title))
            },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    VideoRecorderSettings.AVAILABLE_QUALITIES.forEach { quality ->
                        val isSelected = settings.videoRecorderSettings.quality == quality.toString() ||
                            settings.videoRecorderSettings.getQuality() == quality
                        val badge = badgeForQuality(quality)

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(MaterialTheme.shapes.medium)
                                .clickable {
                                    updateValue(quality)
                                    showDialog = false
                                }
                                .padding(horizontal = 8.dp, vertical = 8.dp),
                        ) {
                            RadioButton(
                                selected = isSelected,
                                onClick = {
                                    updateValue(quality)
                                    showDialog = false
                                },
                            )
                            Column(modifier = Modifier.padding(start = 8.dp)) {
                                Text(
                                    text = QUALITY_NAME_TEXT_MAP[quality]!!,
                                    style = MaterialTheme.typography.bodyLarge,
                                )
                                if (badge != null) {
                                    Text(
                                        text = badge,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (badge == camera2UnlockBadge) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showDialog = false }) {
                    Text(stringResource(R.string.dialog_close_neutral_label))
                }
            },
        )
    }

    val summaryDescription = primaryBackCap?.let { cap ->
        stringResource(
            R.string.ui_settings_videoQuality_summary_line,
            cap.effectiveMaxResolutionShortLabel(),
            cap.effectiveMaxFpsForMaxResolution(),
        )
    }

    SettingsTile(
        title = stringResource(R.string.ui_settings_option_videoQualityTile_title),
        description = summaryDescription,
        leading = {
            Icon(
                Icons.Default.HighQuality,
                contentDescription = null,
            )
        },
        trailing = {
            Button(
                onClick = { showDialog = true },
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                ),
                shape = MaterialTheme.shapes.medium,
            ) {
                Text(
                    QUALITY_NAME_TEXT_MAP[settings.videoRecorderSettings.getQuality()]
                        ?: stringResource(
                            R.string.ui_settings_value_auto_label
                        )
                )
            }
        },
        extra = {
            ExampleListRoulette(
                items = listOf(null, Quality.UHD, Quality.FHD, Quality.HD),
                onItemSelected = ::updateValue,
            ) { quality ->
                Text(
                    quality?.let { QUALITY_NAME_TEXT_MAP[it] }
                        ?: stringResource(R.string.ui_settings_value_auto_label)
                )
            }
        },
    )
}
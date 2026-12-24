package app.camera.alibi.ui.components.SettingsScreen.Tiles

import androidx.camera.video.Quality
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.camera.alibi.R
import app.camera.alibi.helpers.CameraCapabilitiesProbe.CameraCapabilityInfo
import app.camera.alibi.ui.components.atoms.MessageBox
import app.camera.alibi.ui.components.atoms.MessageType
import app.camera.alibi.ui.components.atoms.SettingsTile
import app.camera.alibi.ui.utils.CameraInfo

@Composable
fun VideoCameraCapabilitiesTile(
    capabilities: List<CameraCapabilityInfo>,
    isProbing: Boolean,
) {
    var showDialog by remember { mutableStateOf(false) }

    val primaryBack = capabilities.firstOrNull { it.lens == CameraInfo.Lens.BACK }
        ?: capabilities.firstOrNull()

    val summaryText = when {
        primaryBack != null -> stringResource(
            R.string.ui_settings_videoQuality_summary_line,
            primaryBack.effectiveMaxResolutionShortLabel(),
            primaryBack.effectiveMaxFpsForMaxResolution(),
        )
        isProbing -> stringResource(R.string.ui_settings_videoCapabilities_probing)
        else -> stringResource(R.string.ui_settings_videoCapabilities_none)
    }

    if (showDialog) {
        val noneLabel = stringResource(R.string.ui_settings_videoCapabilities_none)
        val hasAnyCamera2Unlock = capabilities.any {
            it.needsCamera2UnlockFor4k || it.needsCamera2UnlockFor60fps
        }

        AlertDialog(
            onDismissRequest = { showDialog = false },
            icon = {
                Icon(Icons.Default.Videocam, contentDescription = null)
            },
            title = {
                Text(stringResource(R.string.ui_settings_videoCapabilities_dialog_title))
            },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (hasAnyCamera2Unlock) {
                        MessageBox(
                            type = MessageType.INFO,
                            message = stringResource(R.string.ui_settings_videoCapabilities_unlockHint),
                        )
                    }

                    capabilities.forEachIndexed { index, cap ->
                        if (index > 0) {
                            HorizontalDivider()
                        }
                        val lensTitle = when (cap.lens) {
                            CameraInfo.Lens.BACK -> stringResource(R.string.ui_settings_videoCapabilities_backLabel)
                            CameraInfo.Lens.FRONT -> stringResource(R.string.ui_settings_videoCapabilities_frontLabel)
                            else -> stringResource(R.string.ui_settings_videoCapabilities_otherLabel, cap.cameraId)
                        }
                        val cxQualitiesText = cap.cameraXQualities
                            .mapNotNull { quality ->
                                val label = formatCameraXQualityLabel(quality) ?: return@mapNotNull null
                                val key = when (quality) {
                                    Quality.UHD -> "UHD"
                                    Quality.FHD -> "FHD"
                                    Quality.HD -> "HD"
                                    Quality.SD -> "SD"
                                    else -> null
                                }
                                val fps = key?.let { cap.cameraXQualityMaxFpsMap[it] }
                                if (fps != null) "$label(${fps}fps)" else label
                            }
                            .joinToString(", ")
                            .ifEmpty { noneLabel }
                        val cxFpsText = cap.cameraXFpsRanges
                            .joinToString(", ") { it.toString() }
                            .ifEmpty { noneLabel }
                        val c2MaxSizeText = cap.camera2Sizes.firstOrNull()?.formatLabel() ?: noneLabel
                        val c24kMaxFpsText = cap.camera24kMaxFps?.toString() ?: noneLabel
                        val c2FpsText = cap.camera2FpsRanges
                            .joinToString(", ") { it.toString() }
                            .ifEmpty { noneLabel }
                        val highSpeedText = cap.camera2HighSpeedMap.entries
                            .joinToString("; ") { (res, ranges) ->
                                "${res.formatLabel()}@${ranges.maxOf { it.upper }}fps"
                            }
                            .ifEmpty { noneLabel }
                        val stabText = buildList {
                            if (cap.supportsCameraXStabilization) add("CameraX EIS")
                            if (cap.supportsCamera2VideoEis) add("EIS")
                            if (cap.supportsCamera2PreviewEis) add("Preview EIS")
                            if (cap.supportsCamera2Ois) add("OIS")
                        }.joinToString(", ").ifEmpty { noneLabel }

                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = "$lensTitle (ID ${cap.cameraId})",
                                style = MaterialTheme.typography.titleSmall,
                            )
                            Text(
                                text = stringResource(
                                    R.string.ui_settings_videoCapabilities_cameraXLine,
                                    cxQualitiesText,
                                    cxFpsText,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = stringResource(
                                    R.string.ui_settings_videoCapabilities_camera2Line,
                                    c2MaxSizeText,
                                    c24kMaxFpsText,
                                    c2FpsText,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = stringResource(
                                    R.string.ui_settings_videoCapabilities_highSpeedLine,
                                    highSpeedText,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = stringResource(
                                    R.string.ui_settings_videoCapabilities_stabilizationLine,
                                    stabText,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Text(
                        text = stringResource(R.string.ui_settings_videoCapabilities_oemLimitNote),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showDialog = false }) {
                    Text(stringResource(R.string.dialog_close_neutral_label))
                }
            },
        )
    }

    SettingsTile(
        title = stringResource(R.string.ui_settings_videoCapabilities_title),
        description = summaryText,
        leading = {
            Icon(
                Icons.Default.Videocam,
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
                Text(stringResource(R.string.ui_settings_videoCapabilities_action_details))
            }
        },
    )
}

private fun formatCameraXQualityLabel(quality: Quality): String? = when (quality) {
    Quality.UHD -> "4K"
    Quality.FHD -> "1080p"
    Quality.HD -> "720p"
    Quality.SD -> "480p"
    else -> null
}

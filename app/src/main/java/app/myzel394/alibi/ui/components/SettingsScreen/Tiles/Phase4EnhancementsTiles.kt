package app.myzel394.alibi.ui.components.SettingsScreen.Tiles

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryAlert
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.myzel394.alibi.R
import app.myzel394.alibi.dataStore
import app.myzel394.alibi.db.AppSettings
import app.myzel394.alibi.ui.components.atoms.SettingsTile
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
fun CrashSafeFmp4Tile(settings: AppSettings) {
    val scope = rememberCoroutineScope()
    val dataStore = LocalContext.current.dataStore
    SettingsTile(
        title = stringResource(R.string.ui_settings_option_fmp4_title),
        description = stringResource(R.string.ui_settings_option_fmp4_description),
        leading = {
            Icon(
                Icons.Default.Shield,
                contentDescription = null,
            )
        },
        trailing = {
            Switch(
                checked = settings.videoRecorderSettings.enableCrashSafeFmp4,
                onCheckedChange = { enabled ->
                    scope.launch {
                        dataStore.updateData {
                            it.setVideoRecorderSettings(
                                it.videoRecorderSettings.setEnableCrashSafeFmp4(enabled)
                            )
                        }
                    }
                },
            )
        },
    )
}

@Composable
fun ZeroGapAudioAndVadTile(settings: AppSettings) {
    val scope = rememberCoroutineScope()
    val dataStore = LocalContext.current.dataStore
    val audio = settings.audioRecorderSettings

    Column(modifier = Modifier.fillMaxWidth()) {
        SettingsTile(
            title = stringResource(R.string.ui_settings_option_zeroGapAudio_title),
            description = stringResource(R.string.ui_settings_option_zeroGapAudio_description),
            leading = {
                Icon(
                    Icons.Default.GraphicEq,
                    contentDescription = null,
                )
            },
            trailing = {
                Switch(
                    checked = audio.useZeroGapEngine,
                    onCheckedChange = { enabled ->
                        scope.launch {
                            dataStore.updateData {
                                it.setAudioRecorderSettings(
                                    it.audioRecorderSettings.setUseZeroGapEngine(enabled)
                                )
                            }
                        }
                    },
                )
            },
        )

        AnimatedVisibility(visible = audio.useZeroGapEngine) {
            SettingsTile(
                title = stringResource(R.string.ui_settings_option_vad_title),
                description = null,
                leading = {
                    Icon(
                        Icons.Default.RecordVoiceOver,
                        contentDescription = null,
                    )
                },
                trailing = {
                    Switch(
                        checked = audio.vadEnabled,
                        onCheckedChange = { enabled ->
                            scope.launch {
                                dataStore.updateData {
                                    it.setAudioRecorderSettings(
                                        it.audioRecorderSettings.setVadEnabled(enabled)
                                    )
                                }
                            }
                        },
                    )
                },
                extra = {
                    AnimatedVisibility(visible = audio.vadEnabled) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 56.dp, end = 16.dp, bottom = 8.dp),
                        ) {
                            Text(
                                text = stringResource(
                                    R.string.ui_settings_option_vad_threshold,
                                    audio.vadThresholdDb,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Slider(
                                value = audio.vadThresholdDb.toFloat(),
                                onValueChange = { value ->
                                    val db = value.roundToInt()
                                    scope.launch {
                                        dataStore.updateData {
                                            it.setAudioRecorderSettings(
                                                it.audioRecorderSettings.setVadThresholdDb(db)
                                            )
                                        }
                                    }
                                },
                                valueRange = -65f..-20f,
                            )
                        }
                    }
                },
            )
        }
    }
}

@Composable
fun AutomationAndQuickTriggerTile(settings: AppSettings) {
    val scope = rememberCoroutineScope()
    val dataStore = LocalContext.current.dataStore

    Column(modifier = Modifier.fillMaxWidth()) {
        SettingsTile(
            title = stringResource(R.string.ui_settings_option_volumeKeyBookmark_title),
            description = stringResource(R.string.ui_settings_option_volumeKeyBookmark_description),
            leading = {
                Icon(
                    Icons.Default.BookmarkAdd,
                    contentDescription = null,
                )
            },
            trailing = {
                Switch(
                    checked = settings.volumeKeyBookmarkEnabled,
                    onCheckedChange = { enabled ->
                        scope.launch {
                            dataStore.updateData { it.setVolumeKeyBookmarkEnabled(enabled) }
                        }
                    },
                )
            },
        )

        SettingsTile(
            title = stringResource(R.string.ui_settings_option_lowBattery_title),
            description = stringResource(R.string.ui_settings_option_lowBattery_description),
            leading = {
                Icon(
                    Icons.Default.BatteryAlert,
                    contentDescription = null,
                )
            },
            extra = {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 56.dp, end = 16.dp, bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf(null, 5, 10, 15).forEach { threshold ->
                        FilterChip(
                            selected = settings.autoSaveLowBatteryPercent == threshold,
                            onClick = {
                                scope.launch {
                                    dataStore.updateData { it.setAutoSaveLowBatteryPercent(threshold) }
                                }
                            },
                            label = {
                                Text(
                                    if (threshold == null) {
                                        stringResource(R.string.ui_settings_option_lowBattery_off)
                                    } else {
                                        "$threshold%"
                                    }
                                )
                            },
                        )
                    }
                }
            },
        )
    }
}

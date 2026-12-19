package app.myzel394.alibi.ui.components.SettingsScreen.Tiles

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.myzel394.alibi.R
import app.myzel394.alibi.ui.components.atoms.MessageBox
import app.myzel394.alibi.ui.components.atoms.MessageType
import app.myzel394.alibi.ui.components.atoms.SettingsTile
import app.myzel394.alibi.ui.utils.PermissionHelper
import app.myzel394.alibi.ui.utils.openBatteryOptimizationSettings
import app.myzel394.alibi.ui.utils.openRomBackgroundSettings

@Composable
fun BackgroundKeepAliveTile() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var isIgnoringBattery by remember {
        mutableStateOf(PermissionHelper.isIgnoringBatteryOptimizations(context))
    }
    var showGuideDialog by remember { mutableStateOf(false) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                isIgnoringBattery = PermissionHelper.isIgnoringBatteryOptimizations(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    if (showGuideDialog) {
        val manufacturer = Build.MANUFACTURER.orEmpty()
        val isChineseRom = manufacturer.lowercase().let { m ->
            m.contains("xiaomi") ||
                m.contains("redmi") ||
                m.contains("poco") ||
                m.contains("huawei") ||
                m.contains("honor") ||
                m.contains("oppo") ||
                m.contains("realme") ||
                m.contains("oneplus") ||
                m.contains("vivo") ||
                m.contains("iqoo")
        }

        AlertDialog(
            onDismissRequest = { showGuideDialog = false },
            icon = {
                Icon(
                    if (isIgnoringBattery) Icons.Default.CheckCircle else Icons.Default.BatteryChargingFull,
                    contentDescription = null,
                )
            },
            title = {
                Text(stringResource(R.string.ui_settings_option_keepAlive_dialog_title))
            },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = stringResource(R.string.ui_settings_option_keepAlive_dialog_summary),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        text = stringResource(R.string.ui_settings_option_keepAlive_step_battery),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = stringResource(R.string.ui_settings_option_keepAlive_step_autostart),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (isChineseRom && manufacturer.isNotBlank()) {
                        MessageBox(
                            type = MessageType.INFO,
                            message = stringResource(
                                R.string.ui_settings_option_keepAlive_xiaomi_hint,
                                manufacturer,
                            ),
                        )
                    }
                    if (isIgnoringBattery) {
                        MessageBox(
                            type = MessageType.INFO,
                            message = stringResource(R.string.ui_settings_option_keepAlive_status_ok),
                        )
                    } else {
                        Button(
                            onClick = { context.openBatteryOptimizationSettings() },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.ui_settings_option_keepAlive_btn_battery))
                        }
                    }
                    OutlinedButton(
                        onClick = { context.openRomBackgroundSettings() },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.ui_settings_option_keepAlive_btn_appSettings))
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showGuideDialog = false }) {
                    Text(stringResource(R.string.dialog_close_neutral_label))
                }
            },
        )
    }

    SettingsTile(
        title = stringResource(R.string.ui_settings_option_keepAlive_title),
        description = stringResource(
            if (isIgnoringBattery) {
                R.string.ui_settings_option_keepAlive_description_unrestricted
            } else {
                R.string.ui_settings_option_keepAlive_description_restricted
            }
        ),
        leading = {
            Icon(
                if (isIgnoringBattery) Icons.Default.CheckCircle else Icons.Default.BatteryChargingFull,
                contentDescription = null,
                tint = if (isIgnoringBattery) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.error
                },
            )
        },
        trailing = {
            Button(
                onClick = { showGuideDialog = true },
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                ),
                shape = MaterialTheme.shapes.medium,
            ) {
                Text(stringResource(R.string.ui_settings_option_keepAlive_action_configure))
            }
        },
    )
}

package app.myzel394.alibi.ui.components.SettingsScreen.Tiles

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BluetoothAudio
import androidx.compose.material.icons.filled.MicExternalOn
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import app.myzel394.alibi.R
import app.myzel394.alibi.dataStore
import app.myzel394.alibi.db.AppSettings
import app.myzel394.alibi.ui.components.atoms.SettingsTile
import app.myzel394.alibi.ui.utils.PermissionHelper
import kotlinx.coroutines.launch


@Composable
fun AudioRecorderShowAllMicrophonesTile(
    settings: AppSettings,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val dataStore = context.dataStore

    var hasBluetoothPermission by remember {
        mutableStateOf(PermissionHelper.hasBluetoothConnectPermission(context))
    }
    val bluetoothLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasBluetoothPermission = granted
    }

    fun updateValue(showAllMicrophones: Boolean) {
        scope.launch {
            dataStore.updateData {
                it.setAudioRecorderSettings(
                    it.audioRecorderSettings.setShowAllMicrophones(showAllMicrophones)
                )
            }
        }
    }

    Column {
        SettingsTile(
            title = stringResource(R.string.ui_settings_option_showAllMicrophones_title),
            description = stringResource(R.string.ui_settings_option_showAllMicrophones_description),
            leading = {
                Icon(
                    Icons.Default.MicExternalOn,
                    contentDescription = null,
                )
            },
            trailing = {
                Switch(
                    checked = settings.audioRecorderSettings.showAllMicrophones,
                    onCheckedChange = ::updateValue,
                )
            },
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            SettingsTile(
                title = stringResource(R.string.ui_settings_option_bluetoothPermission_title),
                description = stringResource(
                    if (hasBluetoothPermission) {
                        R.string.ui_settings_option_bluetoothPermission_granted
                    } else {
                        R.string.ui_settings_option_bluetoothPermission_missing
                    }
                ),
                leading = {
                    Icon(
                        Icons.Default.BluetoothAudio,
                        contentDescription = null,
                    )
                },
                trailing = {
                    if (!hasBluetoothPermission) {
                        Button(
                            onClick = {
                                bluetoothLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
                            },
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = MaterialTheme.colorScheme.surfaceVariant,
                            ),
                            shape = MaterialTheme.shapes.medium,
                        ) {
                            Text(stringResource(R.string.ui_settings_option_bluetoothPermission_grant))
                        }
                    }
                },
            )
        }
    }
}
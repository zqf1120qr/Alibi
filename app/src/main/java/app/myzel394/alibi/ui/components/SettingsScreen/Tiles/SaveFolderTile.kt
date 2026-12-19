package app.myzel394.alibi.ui.components.SettingsScreen.Tiles

import android.Manifest
import android.content.Intent
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.PermMedia
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetState
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import app.myzel394.alibi.R
import app.myzel394.alibi.dataStore
import app.myzel394.alibi.db.AppSettings
import app.myzel394.alibi.helpers.AudioBatchesFolder
import app.myzel394.alibi.helpers.BatchesFolder
import app.myzel394.alibi.helpers.VideoBatchesFolder
import app.myzel394.alibi.ui.RECORDER_INTERNAL_SELECTED_VALUE
import app.myzel394.alibi.ui.RECORDER_MEDIA_SELECTED_VALUE
import app.myzel394.alibi.ui.SHEET_BOTTOM_OFFSET
import app.myzel394.alibi.ui.SUPPORTS_SCOPED_STORAGE
import app.myzel394.alibi.ui.components.SettingsScreen.atoms.FolderBreadcrumbs
import app.myzel394.alibi.ui.components.atoms.MessageBox
import app.myzel394.alibi.ui.components.atoms.MessageType
import app.myzel394.alibi.ui.components.atoms.PermissionRequester
import app.myzel394.alibi.ui.components.atoms.SettingsTile
import app.myzel394.alibi.ui.effects.rememberOpenUri
import app.myzel394.alibi.ui.utils.PermissionHelper
import app.myzel394.alibi.ui.utils.rememberFolderSelectorDialog
import kotlinx.coroutines.launch
import java.net.URLDecoder

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SaveFolderTile(
    settings: AppSettings,
    snackbarHostState: SnackbarHostState,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val dataStore = context.dataStore

    var showError by remember { mutableStateOf(false) }

    val exportMode = settings.resolveExportMode()
    val exportFolderUri = settings.resolveExportFolderUri()
    val successMessage = stringResource(R.string.ui_settings_option_exportLocation_success)

    fun updateValue(mode: AppSettings.ExportMode, path: String? = null) {
        val isCustomSafPath = mode == AppSettings.ExportMode.CUSTOM_FOLDER &&
            !path.isNullOrBlank() &&
            path != RECORDER_INTERNAL_SELECTED_VALUE &&
            path != RECORDER_MEDIA_SELECTED_VALUE

        if (isCustomSafPath) {
            val targetUri = path!!.toUri()
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    targetUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }

            if (!BatchesFolder.canAccessFolder(context, targetUri)) {
                showError = true

                runCatching {
                    context.contentResolver.releasePersistableUriPermission(
                        targetUri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    )
                }
                return
            }
        }

        runCatching {
            val grantedURIs = context.contentResolver.persistedUriPermissions
            val keepUri = if (isCustomSafPath) path?.toUri() else null

            grantedURIs.forEach { permission ->
                if (keepUri != null && permission.uri == keepUri) {
                    return@forEach
                }

                context.contentResolver.releasePersistableUriPermission(
                    permission.uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                        or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
        }

        scope.launch {
            dataStore.updateData {
                it.setExportLocation(mode, if (isCustomSafPath) path else null)
            }
            snackbarHostState.showSnackbar(
                message = successMessage,
                duration = SnackbarDuration.Short,
            )
        }
    }

    var selectionVisible by remember { mutableStateOf(false) }
    val selectionSheetState = rememberModalBottomSheetState(true)

    fun hideSheet() {
        scope.launch {
            selectionSheetState.hide()
            selectionVisible = false
        }
    }

    if (showError) {
        AlertDialog(
            onDismissRequest = {
                showError = false
            },
            icon = {
                Icon(
                    Icons.Default.Error,
                    contentDescription = null,
                )
            },
            title = {
                Text(stringResource(R.string.ui_error_occurred_title))
            },
            confirmButton = {
                Button(onClick = {
                    showError = false
                }) {
                    Text(stringResource(R.string.dialog_close_neutral_label))
                }
            },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(32.dp),
                ) {
                    Text(
                        stringResource(R.string.ui_settings_option_saveFolder_batchesFolderInaccessible_error),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        )
    }

    if (selectionVisible) {
        SelectionSheet(
            sheetState = selectionSheetState,
            updateValue = { mode, path ->
                updateValue(mode, path)
                hideSheet()
            },
            onDismiss = ::hideSheet,
        )
    }

    var showDCIMFolderHelpSheet by remember { mutableStateOf(false) }

    if (showDCIMFolderHelpSheet) {
        DCIMFolderExplanationDialog(
            onDismiss = {
                showDCIMFolderHelpSheet = false
            }
        )
    }

    var showExplanationDialog by remember { mutableStateOf(false) }

    if (showExplanationDialog) {
        InternalFolderExplanationDialog(
            onDismiss = {
                showExplanationDialog = false
            }
        )
    }

    SettingsTile(
        title = stringResource(R.string.ui_settings_option_exportLocation_title),
        description = stringResource(R.string.ui_settings_option_exportLocation_explanation),
        leading = {
            Icon(
                Icons.AutoMirrored.Filled.InsertDriveFile,
                contentDescription = null,
            )
        },
        trailing = {
            Button(
                onClick = {
                    scope.launch {
                        selectionVisible = true
                    }
                },
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                ),
                shape = MaterialTheme.shapes.medium,
            ) {
                Text(
                    text = stringResource(R.string.ui_settings_option_saveFolder_action_select_label),
                )
            }
        },
        extra = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(
                        R.string.form_value_selected,
                        when (exportMode) {
                            AppSettings.ExportMode.MEDIA_STORE -> stringResource(
                                R.string.ui_settings_option_exportLocation_mediaValue
                            )

                            AppSettings.ExportMode.ASK_EVERY_TIME -> stringResource(
                                R.string.ui_settings_option_exportLocation_askValue
                            )

                            AppSettings.ExportMode.CUSTOM_FOLDER -> exportFolderUri?.let {
                                splitPath(it).joinToString(" > ")
                            } ?: stringResource(R.string.ui_settings_option_exportLocation_customValue)
                        }
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )

                val openFolder = rememberOpenUri()

                when (exportMode) {
                    AppSettings.ExportMode.ASK_EVERY_TIME -> {
                        Button(
                            onClick = {
                                showExplanationDialog = true
                            },
                            shape = MaterialTheme.shapes.small,
                            contentPadding = ButtonDefaults.TextButtonContentPadding,
                            colors = ButtonDefaults.filledTonalButtonColors(
                                contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                                containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                            ),
                        ) {
                            Text(
                                stringResource(R.string.ui_settings_option_exportLocation_explain_label),
                                fontSize = MaterialTheme.typography.bodySmall.fontSize,
                            )
                        }
                    }

                    AppSettings.ExportMode.MEDIA_STORE -> {
                        Button(
                            onClick = {
                                showDCIMFolderHelpSheet = true
                            },
                            shape = MaterialTheme.shapes.small,
                            contentPadding = ButtonDefaults.TextButtonContentPadding,
                            colors = ButtonDefaults.filledTonalButtonColors(
                                contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                                containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                            ),
                        ) {
                            Text(
                                stringResource(R.string.ui_settings_option_exportLocation_explain_label),
                                fontSize = MaterialTheme.typography.bodySmall.fontSize,
                            )
                        }
                    }

                    AppSettings.ExportMode.CUSTOM_FOLDER -> {
                        val isAccessible = remember(exportFolderUri) {
                            exportFolderUri != null &&
                                BatchesFolder.canAccessFolder(context, exportFolderUri.toUri())
                        }
                        if (!isAccessible) {
                            MessageBox(
                                type = MessageType.WARNING,
                                message = stringResource(
                                    R.string.ui_settings_option_exportLocation_customInaccessible_warning
                                ),
                            )
                        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && exportFolderUri != null) {
                            Button(
                                onClick = {
                                    val target = DocumentFile.fromTreeUri(
                                        context,
                                        exportFolderUri.toUri(),
                                    )?.uri ?: exportFolderUri.toUri()
                                    openFolder(target, null)
                                },
                                shape = MaterialTheme.shapes.small,
                                contentPadding = ButtonDefaults.TextButtonContentPadding,
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                                    containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                                ),
                            ) {
                                Text(
                                    stringResource(R.string.ui_settings_option_saveFolder_openFolder_label),
                                    fontSize = MaterialTheme.typography.bodySmall.fontSize,
                                )
                            }
                        }
                    }
                }
            }
        }
    )
}

@Composable
fun DCIMFolderExplanationDialog(
    onDismiss: () -> Unit,
) {
    val audioFolder = if (SUPPORTS_SCOPED_STORAGE) {
        "${AudioBatchesFolder.BASE_SCOPED_STORAGE_RELATIVE_PATH}/Alibi"
    } else {
        "${AudioBatchesFolder.BASE_LEGACY_STORAGE_FOLDER}/Alibi"
    }
    val videoFolder = if (SUPPORTS_SCOPED_STORAGE) {
        "${VideoBatchesFolder.BASE_SCOPED_STORAGE_RELATIVE_PATH}/Alibi"
    } else {
        "${VideoBatchesFolder.BASE_LEGACY_STORAGE_FOLDER}/Alibi"
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                Icons.Default.PermMedia,
                contentDescription = null,
            )
        },
        title = {
            Text(stringResource(R.string.ui_settings_option_exportLocation_explain_label))
        },
        confirmButton = {
            Button(onClick = onDismiss) {
                Text(stringResource(R.string.dialog_close_neutral_label))
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                Text(
                    stringResource(
                        R.string.ui_settings_option_exportLocation_explain_media,
                        audioFolder,
                        videoFolder,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp)
                            .clip(MaterialTheme.shapes.medium)
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .padding(16.dp)
                    ) {
                        Icon(
                            Icons.Default.Mic,
                            contentDescription = null,
                        )
                        FolderBreadcrumbs(
                            folders = listOf(
                                if (SUPPORTS_SCOPED_STORAGE)
                                    AudioBatchesFolder.BASE_SCOPED_STORAGE_RELATIVE_PATH
                                else
                                    AudioBatchesFolder.BASE_LEGACY_STORAGE_FOLDER,
                                "Alibi"
                            )
                        )
                        Box {}
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp)
                            .clip(MaterialTheme.shapes.medium)
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .padding(16.dp)
                    ) {
                        Icon(
                            Icons.Default.CameraAlt,
                            contentDescription = null,
                        )
                        FolderBreadcrumbs(
                            folders = listOf(
                                if (SUPPORTS_SCOPED_STORAGE)
                                    VideoBatchesFolder.BASE_SCOPED_STORAGE_RELATIVE_PATH
                                else
                                    VideoBatchesFolder.BASE_LEGACY_STORAGE_FOLDER,
                                "Alibi"
                            )
                        )
                        Box {}
                    }
                }
            }
        }
    )
}

@Composable
fun InternalFolderExplanationDialog(
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                Icons.Default.Lock,
                contentDescription = null,
            )
        },
        title = {
            Text(stringResource(R.string.ui_settings_option_exportLocation_explain_label))
        },
        confirmButton = {
            Button(onClick = onDismiss) {
                Text(stringResource(R.string.dialog_close_neutral_label))
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(32.dp),
            ) {
                Text(
                    stringResource(R.string.ui_settings_option_exportLocation_explain_ask),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SelectionSheet(
    sheetState: SheetState,
    updateValue: (AppSettings.ExportMode, String?) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current

    val selectFolder = rememberFolderSelectorDialog { folder ->
        if (folder == null) {
            return@rememberFolderSelectorDialog
        }

        updateValue(AppSettings.ExportMode.CUSTOM_FOLDER, folder.toString())
    }

    var showExternalPermissionRequired by remember { mutableStateOf(false) }

    if (showExternalPermissionRequired) {
        ExternalPermissionRequiredDialog(
            onDismiss = {
                showExternalPermissionRequired = false
            },
            onGranted = {
                showExternalPermissionRequired = false
                updateValue(AppSettings.ExportMode.MEDIA_STORE, null)
            },
        )
    }

    ModalBottomSheet(
        sheetState = sheetState,
        onDismissRequest = onDismiss,
    ) {
        Column(
            modifier = Modifier
                .padding(horizontal = 16.dp)
                .padding(bottom = SHEET_BOTTOM_OFFSET)
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            Text(
                stringResource(R.string.ui_settings_option_exportLocation_title),
                style = MaterialTheme.typography.headlineMedium,
                textAlign = TextAlign.Center,
            )

            SelectionButton(
                label = stringResource(R.string.ui_settings_option_exportLocation_action_ask_label),
                icon = Icons.Default.Lock,
                onClick = {
                    updateValue(AppSettings.ExportMode.ASK_EVERY_TIME, null)
                },
            )

            HorizontalDivider()

            SelectionButton(
                label = stringResource(R.string.ui_settings_option_exportLocation_action_media_label),
                icon = Icons.Default.PermMedia,
                onClick = {
                    if (
                        SUPPORTS_SCOPED_STORAGE ||
                        PermissionHelper.hasGranted(
                            context,
                            Manifest.permission.WRITE_EXTERNAL_STORAGE
                        )
                    ) {
                        updateValue(AppSettings.ExportMode.MEDIA_STORE, null)
                    } else {
                        showExternalPermissionRequired = true
                    }
                },
            )

            HorizontalDivider()

            SelectionButton(
                label = stringResource(R.string.ui_settings_option_exportLocation_action_custom_label),
                icon = Icons.Default.Folder,
                onClick = selectFolder,
            )
        }
    }
}

@Composable
private fun SelectionButton(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
) {
    Row(
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .clip(MaterialTheme.shapes.medium)
            .semantics {
                contentDescription = label
            }
            .clickable {
                onClick()
            }
            .padding(horizontal = 16.dp)
    ) {
        Icon(
            icon,
            contentDescription = null,
            modifier = Modifier.size(ButtonDefaults.IconSize),
        )
        Text(label)
        Box {}
    }
}

@Composable
fun ExternalPermissionRequiredDialog(
    onDismiss: () -> Unit,
    onGranted: () -> Unit,
) {
    PermissionRequester(
        icon = Icons.Default.PermMedia,
        permission = Manifest.permission.READ_EXTERNAL_STORAGE,
        onPermissionAvailable = onGranted,
    ) { trigger ->
        AlertDialog(
            icon = {
                Icon(
                    Icons.Default.PermMedia,
                    contentDescription = null,
                )
            },
            onDismissRequest = onDismiss,
            title = {
                Text(
                    stringResource(R.string.ui_settings_option_saveFolder_externalPermissionRequired_title),
                )
            },
            text = {
                Text(
                    stringResource(R.string.ui_settings_option_saveFolder_externalPermissionRequired_text),
                )
            },
            confirmButton = {
                Button(
                    onClick = trigger,
                ) {
                    Text(
                        stringResource(R.string.ui_settings_option_saveFolder_externalPermissionRequired_action_confirm),
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = onDismiss,
                    contentPadding = ButtonDefaults.TextButtonWithIconContentPadding,
                ) {
                    Icon(
                        Icons.Default.Cancel,
                        contentDescription = null,
                        modifier = Modifier.size(ButtonDefaults.IconSize),
                    )
                    Spacer(modifier = Modifier.width(ButtonDefaults.IconSpacing))
                    Text(stringResource(R.string.dialog_close_cancel_label))
                }
            }
        )
    }
}


fun splitPath(path: String): List<String> {
    return try {
        URLDecoder
            .decode(path, "UTF-8")
            .split(":", limit = 3)[2]
            .split("/")
    } catch (e: Exception) {
        listOf(path)
    }
}

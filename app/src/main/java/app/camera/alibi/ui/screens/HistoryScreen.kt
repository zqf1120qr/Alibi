package app.camera.alibi.ui.screens

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import app.camera.alibi.R
import app.camera.alibi.db.ExportHistoryItem
import app.camera.alibi.db.ExportHistoryStore
import app.camera.alibi.ui.components.HistoryScreen.InternalMediaPlayerDialog
import app.camera.alibi.ui.effects.rememberOpenUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class HistoryFilter { ALL, AUDIO, VIDEO }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryScreen(
    onBackNavigate: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val openUri = rememberOpenUri()

    var items by remember { mutableStateOf<List<ExportHistoryItem>>(emptyList()) }
    var filter by remember { mutableStateOf(HistoryFilter.ALL) }
    var playingItem by remember { mutableStateOf<ExportHistoryItem?>(null) }
    var renamingItem by remember { mutableStateOf<ExportHistoryItem?>(null) }
    var renameText by remember { mutableStateOf("") }
    var deletingItem by remember { mutableStateOf<ExportHistoryItem?>(null) }
    var deletePhysical by remember { mutableStateOf(false) }
    var showClearAllDialog by remember { mutableStateOf(false) }
    var clearAllPhysical by remember { mutableStateOf(false) }

    val cleanedMessage = stringResource(R.string.ui_history_cleaned_message)
    val renameFailedMessage = stringResource(R.string.ui_history_rename_failed)

    LaunchedEffect(Unit) {
        items = withContext(Dispatchers.IO) {
            ExportHistoryStore.loadAll(context)
        }
    }

    val filteredItems = remember(items, filter) {
        when (filter) {
            HistoryFilter.ALL -> items
            HistoryFilter.AUDIO -> items.filter { !it.isVideo }
            HistoryFilter.VIDEO -> items.filter { it.isVideo }
        }
    }
    val totalSizeBytes = remember(items) { items.sumOf { it.sizeBytes.coerceAtLeast(0L) } }

    playingItem?.let { item ->
        InternalMediaPlayerDialog(
            item = item,
            onDismiss = { playingItem = null },
            onOpenExternally = { uri, mime -> openUri(uri, mime) },
        )
    }

    renamingItem?.let { item ->
        AlertDialog(
            onDismissRequest = { renamingItem = null },
            title = { Text(stringResource(R.string.ui_history_rename_title)) },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    singleLine = true,
                    label = { Text(stringResource(R.string.ui_history_rename_label)) },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val target = item
                    val nextName = renameText
                    renamingItem = null
                    scope.launch {
                        val res = withContext(Dispatchers.IO) {
                            ExportHistoryStore.renameEntry(context, target.id, nextName)
                        }
                        res.onSuccess { updated ->
                            items = updated
                        }.onFailure {
                            snackbarHostState.showSnackbar(renameFailedMessage)
                        }
                    }
                }) {
                    Text(stringResource(R.string.dialog_close_neutral_label))
                }
            },
            dismissButton = {
                TextButton(onClick = { renamingItem = null }) {
                    Text(stringResource(R.string.dialog_close_cancel_label))
                }
            },
        )
    }

    deletingItem?.let { item ->
        AlertDialog(
            onDismissRequest = { deletingItem = null },
            title = { Text(stringResource(R.string.ui_history_delete_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(item.fileName, style = MaterialTheme.typography.bodyMedium)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = deletePhysical,
                            onCheckedChange = { deletePhysical = it },
                        )
                        Text(stringResource(R.string.ui_history_delete_alsoFile))
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val target = item
                    val removeFile = deletePhysical
                    deletingItem = null
                    scope.launch {
                        items = withContext(Dispatchers.IO) {
                            ExportHistoryStore.removeEntry(context, target.id, removeFile)
                        }
                    }
                }) {
                    Text(stringResource(R.string.ui_recorder_action_delete_label))
                }
            },
            dismissButton = {
                TextButton(onClick = { deletingItem = null }) {
                    Text(stringResource(R.string.dialog_close_cancel_label))
                }
            },
        )
    }

    if (showClearAllDialog) {
        AlertDialog(
            onDismissRequest = { showClearAllDialog = false },
            title = { Text(stringResource(R.string.ui_history_clearAll_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.ui_history_clearAll_description))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = clearAllPhysical,
                            onCheckedChange = { clearAllPhysical = it },
                        )
                        Text(stringResource(R.string.ui_history_delete_alsoFile))
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val removeFiles = clearAllPhysical
                    showClearAllDialog = false
                    scope.launch {
                        items = withContext(Dispatchers.IO) {
                            ExportHistoryStore.clearAll(context, removeFiles)
                        }
                    }
                }) {
                    Text(stringResource(R.string.dialog_close_neutral_label))
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearAllDialog = false }) {
                    Text(stringResource(R.string.dialog_close_cancel_label))
                }
            },
        )
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.ui_history_title)) },
                navigationIcon = {
                    IconButton(onClick = onBackNavigate) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.goBack),
                        )
                    }
                },
                actions = {
                    IconButton(
                        onClick = {
                            scope.launch {
                                items = withContext(Dispatchers.IO) {
                                    ExportHistoryStore.cleanupMissingEntries(context)
                                }
                                snackbarHostState.showSnackbar(cleanedMessage)
                            }
                        },
                    ) {
                        Icon(
                            Icons.Default.CleaningServices,
                            contentDescription = stringResource(R.string.ui_history_action_cleanupMissing),
                        )
                    }
                    if (items.isNotEmpty()) {
                        IconButton(onClick = {
                            clearAllPhysical = false
                            showClearAllDialog = true
                        }) {
                            Icon(
                                Icons.Default.DeleteSweep,
                                contentDescription = stringResource(R.string.ui_history_clearAll_title),
                            )
                        }
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                ),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.ui_history_stats_count, items.size),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        text = formatFileSize(totalSizeBytes),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    selected = filter == HistoryFilter.ALL,
                    onClick = { filter = HistoryFilter.ALL },
                    label = { Text(stringResource(R.string.ui_history_filter_all)) },
                )
                FilterChip(
                    selected = filter == HistoryFilter.AUDIO,
                    onClick = { filter = HistoryFilter.AUDIO },
                    label = { Text(stringResource(R.string.ui_history_filter_audio)) },
                )
                FilterChip(
                    selected = filter == HistoryFilter.VIDEO,
                    onClick = { filter = HistoryFilter.VIDEO },
                    label = { Text(stringResource(R.string.ui_history_filter_video)) },
                )
            }

            if (filteredItems.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.ui_history_empty),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(filteredItems, key = { it.id }) { item ->
                        HistoryItemCard(
                            item = item,
                            onPlay = { playingItem = item },
                            onShare = {
                                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                    type = item.mimeType
                                    putExtra(Intent.EXTRA_STREAM, item.uriString.toUri())
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                runCatching {
                                    context.startActivity(
                                        Intent.createChooser(shareIntent, item.fileName)
                                    )
                                }
                            },
                            onRename = {
                                renameText = item.fileName
                                renamingItem = item
                            },
                            onDelete = {
                                deletePhysical = false
                                deletingItem = item
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HistoryItemCard(
    item: ExportHistoryItem,
    onPlay: () -> Unit,
    onShare: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    val dateFormat = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()) }
    Card(
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    imageVector = if (item.isVideo) Icons.Default.BookmarkBorder else Icons.Default.Description,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(24.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.fileName,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val metaParts = buildList {
                        add(dateFormat.format(Date(item.createdAtEpochMs)))
                        if (item.sizeBytes > 0L) add(formatFileSize(item.sizeBytes))
                        item.durationMs?.takeIf { it > 0L }?.let { add(formatDurationShort(it)) }
                        if (item.bookmarkCount > 0) add("★${item.bookmarkCount}")
                    }
                    Text(
                        text = metaParts.joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                IconButton(onClick = onPlay) {
                    Icon(
                        Icons.Default.PlayArrow,
                        contentDescription = stringResource(R.string.ui_history_action_play),
                    )
                }
                IconButton(onClick = onShare) {
                    Icon(
                        Icons.Default.Share,
                        contentDescription = stringResource(R.string.ui_history_action_share),
                    )
                }
                IconButton(onClick = onRename) {
                    Icon(
                        Icons.Default.Edit,
                        contentDescription = stringResource(R.string.ui_history_rename_title),
                    )
                }
                IconButton(onClick = onDelete) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = stringResource(R.string.ui_recorder_action_delete_label),
                    )
                }
            }
        }
    }
}

private fun formatFileSize(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB")
    var value = bytes.toDouble()
    var unitIdx = 0
    while (value >= 1024.0 && unitIdx < units.lastIndex) {
        value /= 1024.0
        unitIdx += 1
    }
    return String.format(Locale.US, "%.1f %s", value, units[unitIdx])
}

private fun formatDurationShort(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val m = totalSec / 60L
    val s = totalSec % 60L
    return String.format(Locale.US, "%02d:%02d", m, s)
}

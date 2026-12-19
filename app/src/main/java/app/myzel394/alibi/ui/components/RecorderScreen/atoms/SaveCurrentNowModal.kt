package app.myzel394.alibi.ui.components.RecorderScreen.atoms

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.myzel394.alibi.R
import app.myzel394.alibi.helpers.SegmentExportFilter
import app.myzel394.alibi.ui.SHEET_BOTTOM_OFFSET
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SaveCurrentNowModal(
    segments: List<SegmentExportFilter.SegmentEntry> = emptyList(),
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    onConfirmSelected: ((List<String>?) -> Unit)? = null,
) {
    val sheetState = rememberModalBottomSheetState(true)
    val sortedSegments = remember(segments) { segments.sortedBy { it.index } }
    val hasBookmarks = remember(sortedSegments) { sortedSegments.any { it.isBookmarked } }

    var selection by remember {
        mutableStateOf<SegmentExportFilter.ExportSelection>(SegmentExportFilter.ExportSelection.All)
    }
    var customRange by remember(sortedSegments.size) {
        val lastIdx = (sortedSegments.size - 1).coerceAtLeast(0).toFloat()
        mutableStateOf(0f..lastIdx)
    }

    val selectedEntries = remember(sortedSegments, selection, customRange) {
        if (sortedSegments.isEmpty()) {
            emptyList()
        } else {
            val effectiveSelection = if (selection is SegmentExportFilter.ExportSelection.CustomRange) {
                val startPos = customRange.start.roundToInt().coerceIn(0, sortedSegments.lastIndex)
                val endPos = customRange.endInclusive.roundToInt().coerceIn(startPos, sortedSegments.lastIndex)
                SegmentExportFilter.ExportSelection.CustomRange(
                    startIndex = sortedSegments[startPos].index,
                    endIndex = sortedSegments[endPos].index,
                )
            } else {
                selection
            }
            SegmentExportFilter.filterSegments(sortedSegments, effectiveSelection)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = SHEET_BOTTOM_OFFSET)
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            Text(
                stringResource(R.string.ui_recorder_action_saveCurrent),
                style = MaterialTheme.typography.headlineMedium,
                textAlign = TextAlign.Center,
            )

            Text(
                stringResource(R.string.ui_recorder_action_saveCurrent_explanation),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (sortedSegments.isNotEmpty() && onConfirmSelected != null) {
                Text(
                    text = stringResource(R.string.ui_export_trim_title),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterChip(
                        selected = selection is SegmentExportFilter.ExportSelection.All,
                        onClick = { selection = SegmentExportFilter.ExportSelection.All },
                        label = { Text(stringResource(R.string.ui_export_trim_all)) },
                    )
                    listOf(
                        1L * 60 * 1000L to R.string.ui_export_trim_1m,
                        5L * 60 * 1000L to R.string.ui_export_trim_5m,
                        10L * 60 * 1000L to R.string.ui_export_trim_10m,
                        30L * 60 * 1000L to R.string.ui_export_trim_30m,
                    ).forEach { (ms, labelRes) ->
                        FilterChip(
                            selected = (selection as? SegmentExportFilter.ExportSelection.RecentDuration)?.durationMs == ms,
                            onClick = { selection = SegmentExportFilter.ExportSelection.RecentDuration(ms) },
                            label = { Text(stringResource(labelRes)) },
                        )
                    }
                    if (hasBookmarks) {
                        FilterChip(
                            selected = selection is SegmentExportFilter.ExportSelection.BookmarkedOnly,
                            onClick = { selection = SegmentExportFilter.ExportSelection.BookmarkedOnly },
                            label = { Text(stringResource(R.string.ui_export_trim_bookmarked)) },
                        )
                    }
                    if (sortedSegments.size >= 2) {
                        FilterChip(
                            selected = selection is SegmentExportFilter.ExportSelection.CustomRange,
                            onClick = {
                                selection = SegmentExportFilter.ExportSelection.CustomRange(
                                    startIndex = sortedSegments.first().index,
                                    endIndex = sortedSegments.last().index,
                                )
                            },
                            label = { Text(stringResource(R.string.ui_export_trim_custom)) },
                        )
                    }
                }

                if (selection is SegmentExportFilter.ExportSelection.CustomRange && sortedSegments.size >= 2) {
                    RangeSlider(
                        value = customRange,
                        onValueChange = { customRange = it },
                        valueRange = 0f..sortedSegments.lastIndex.toFloat(),
                        steps = (sortedSegments.size - 2).coerceAtLeast(0),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                val totalSec = (SegmentExportFilter.totalDurationMs(selectedEntries) / 1000L).coerceAtLeast(0L)
                Text(
                    text = stringResource(
                        R.string.ui_export_trim_summary,
                        selectedEntries.size,
                        totalSec / 60L,
                        totalSec % 60L,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
            ) {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.dialog_close_cancel_label))
                }
                Button(
                    enabled = sortedSegments.isEmpty() || onConfirmSelected == null || selectedEntries.isNotEmpty(),
                    onClick = {
                        if (onConfirmSelected != null && sortedSegments.isNotEmpty()) {
                            val paths = if (selection is SegmentExportFilter.ExportSelection.All) {
                                null
                            } else {
                                selectedEntries.map { it.path }
                            }
                            onConfirmSelected(paths)
                        } else {
                            onConfirm()
                        }
                    },
                ) {
                    Text(stringResource(R.string.ui_recorder_action_save_label))
                }
            }
        }
    }
}

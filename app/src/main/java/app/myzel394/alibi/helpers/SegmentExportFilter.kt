package app.myzel394.alibi.helpers

/**
 * 裁剪导出预设范围与自定义分片筛选纯逻辑。
 */
object SegmentExportFilter {

    sealed class ExportSelection {
        data object All : ExportSelection()
        data class RecentDuration(val durationMs: Long) : ExportSelection()
        data object BookmarkedOnly : ExportSelection()
        data class CustomRange(val startIndex: Long, val endIndex: Long) : ExportSelection()
    }

    data class SegmentEntry(
        val index: Long,
        val path: String,
        val durationMs: Long,
        val isBookmarked: Boolean = false,
    )

    val PRESET_DURATIONS_MS = listOf(
        1L * 60 * 1000L,
        5L * 60 * 1000L,
        10L * 60 * 1000L,
        30L * 60 * 1000L,
    )

    /**
     * 根据导出选择模式从有序分片列表中筛选目标分片。
     * @param segments 按分片序号升序排列的分片条目列表。
     */
    fun filterSegments(
        segments: List<SegmentEntry>,
        selection: ExportSelection,
    ): List<SegmentEntry> {
        if (segments.isEmpty()) return emptyList()
        val sorted = segments.sortedBy { it.index }
        return when (selection) {
            is ExportSelection.All -> sorted

            is ExportSelection.BookmarkedOnly -> sorted.filter { it.isBookmarked }

            is ExportSelection.CustomRange -> {
                val low = minOf(selection.startIndex, selection.endIndex)
                val high = maxOf(selection.startIndex, selection.endIndex)
                sorted.filter { it.index in low..high }
            }

            is ExportSelection.RecentDuration -> {
                val targetMs = selection.durationMs
                if (targetMs <= 0L) return sorted
                var accumulatedMs = 0L
                val picked = mutableListOf<SegmentEntry>()
                for (entry in sorted.asReversed()) {
                    picked.add(entry)
                    accumulatedMs += entry.durationMs.coerceAtLeast(1L)
                    if (accumulatedMs >= targetMs) {
                        break
                    }
                }
                picked.asReversed()
            }
        }
    }

    /**
     * 计算选中分片总时长（毫秒）。
     */
    fun totalDurationMs(segments: List<SegmentEntry>): Long {
        return segments.sumOf { it.durationMs.coerceAtLeast(0L) }
    }

    /**
     * 在执行循环清理时，从候选范围内排除被用户打标保护的分片序号。
     */
    fun filterDeletableIndices(
        range: LongRange,
        protectedIndices: Set<Long>,
    ): List<Long> {
        if (range.isEmpty()) return emptyList()
        if (protectedIndices.isEmpty()) return range.toList()
        return range.filter { it !in protectedIndices }
    }
}

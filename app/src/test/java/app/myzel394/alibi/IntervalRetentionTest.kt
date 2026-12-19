package app.myzel394.alibi

import app.myzel394.alibi.services.IntervalRecorderService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class IntervalRetentionTest {

    @Test
    fun computeDeletionRange_returnsNullInsideRetentionWindow() {
        val maxDuration = 15 * 60 * 1000L
        val intervalDuration = 60 * 1000L

        assertNull(IntervalRecorderService.computeDeletionRange(1L, maxDuration, intervalDuration, null))
        assertNull(IntervalRecorderService.computeDeletionRange(15L, maxDuration, intervalDuration, null))
    }

    @Test
    fun computeDeletionRange_usesHalfOpenRangeOutsideWindow() {
        val maxDuration = 15 * 60 * 1000L
        val intervalDuration = 60 * 1000L

        // 第 16 个周期开始时（保留 15 片：1..15），应仅删除 0
        val range16 = IntervalRecorderService.computeDeletionRange(16L, maxDuration, intervalDuration, null)
        assertEquals(0L..0L, range16)

        // 第 20 个周期开始时（保留 15 片：5..19），应删除 0..4
        val range20 = IntervalRecorderService.computeDeletionRange(20L, maxDuration, intervalDuration, null)
        assertEquals(0L..4L, range20)
    }

    @Test
    fun computeDeletionRange_returnsNullWhenFilesLocked() {
        val range = IntervalRecorderService.computeDeletionRange(
            counter = 25L,
            maxDuration = 15 * 60 * 1000L,
            intervalDuration = 60 * 1000L,
            lockedIndex = 20L,
        )
        assertNull(range)
    }

    @Test
    fun computeUnlockCleanupRange_respectsFlagAndBounds() {
        assertNull(IntervalRecorderService.computeUnlockCleanupRange(lockedIndex = null, cleanupFiles = true))
        assertNull(IntervalRecorderService.computeUnlockCleanupRange(lockedIndex = 0L, cleanupFiles = true))
        assertNull(IntervalRecorderService.computeUnlockCleanupRange(lockedIndex = 5L, cleanupFiles = false))
        assertEquals(0L..4L, IntervalRecorderService.computeUnlockCleanupRange(lockedIndex = 5L, cleanupFiles = true))
    }
}

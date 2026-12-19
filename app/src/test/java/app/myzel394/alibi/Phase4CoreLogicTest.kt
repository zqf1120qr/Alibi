package app.myzel394.alibi

import app.myzel394.alibi.db.AppSettings
import app.myzel394.alibi.db.RecordingBookmark
import app.myzel394.alibi.db.RecordingInformation
import app.myzel394.alibi.helpers.MediaConverter
import app.myzel394.alibi.helpers.SegmentExportFilter
import app.myzel394.alibi.services.ZeroGapAudioEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class Phase4CoreLogicTest {

    private fun sampleSegments(): List<SegmentExportFilter.SegmentEntry> = listOf(
        SegmentExportFilter.SegmentEntry(index = 1L, path = "/tmp/1.mp4", durationMs = 60_000L, isBookmarked = false),
        SegmentExportFilter.SegmentEntry(index = 2L, path = "/tmp/2.mp4", durationMs = 60_000L, isBookmarked = true),
        SegmentExportFilter.SegmentEntry(index = 3L, path = "/tmp/3.mp4", durationMs = 60_000L, isBookmarked = false),
        SegmentExportFilter.SegmentEntry(index = 4L, path = "/tmp/4.mp4", durationMs = 60_000L, isBookmarked = true),
        SegmentExportFilter.SegmentEntry(index = 5L, path = "/tmp/5.mp4", durationMs = 60_000L, isBookmarked = false),
    )

    @Test
    fun trimFilter_recentDurationAndCustomRange() {
        val segs = sampleSegments()
        val last2m = SegmentExportFilter.filterSegments(
            segs,
            SegmentExportFilter.ExportSelection.RecentDuration(120_000L),
        )
        assertEquals(listOf(4L, 5L), last2m.map { it.index })

        val bookmarked = SegmentExportFilter.filterSegments(
            segs,
            SegmentExportFilter.ExportSelection.BookmarkedOnly,
        )
        assertEquals(listOf(2L, 4L), bookmarked.map { it.index })

        val custom = SegmentExportFilter.filterSegments(
            segs,
            SegmentExportFilter.ExportSelection.CustomRange(startIndex = 4L, endIndex = 2L),
        )
        assertEquals(listOf(2L, 3L, 4L), custom.map { it.index })
    }

    @Test
    fun deletableIndices_skipsBookmarkedSegments() {
        val deletable = SegmentExportFilter.filterDeletableIndices(
            range = 0L..5L,
            protectedIndices = setOf(2L, 4L),
        )
        assertEquals(listOf(0L, 1L, 3L, 5L), deletable)
    }

    @Test
    fun adtsSyncFinder_skipsGarbagePrefix() {
        val frame = ByteArray(10)
        ZeroGapAudioEngine.writeAdtsHeader(frame, frame.size, freqIdx = 3, chanCfg = 1)
        val corrupted = byteArrayOf(0x00, 0x12, 0x34) + frame
        val offset = MediaConverter.findAdtsSyncOffset(corrupted)
        assertEquals(3, offset)
    }

    @Test
    fun zeroGapAudio_rmsDbAndPeakCalculation() {
        val silence = ByteArray(128)
        assertEquals(0, ZeroGapAudioEngine.computePeakAmplitude(silence, silence.size))
        assertTrue(ZeroGapAudioEngine.computeRmsDb(silence, silence.size) <= -90.0)

        // 构造振幅约为 16384 (~ -6 dBFS) 的方波样本
        val loud = ByteArray(64)
        var i = 0
        while (i + 1 < loud.size) {
            val s: Short = 16384
            loud[i] = (s.toInt() and 0xFF).toByte()
            loud[i + 1] = ((s.toInt() shr 8) and 0xFF).toByte()
            i += 2
        }
        assertEquals(16384, ZeroGapAudioEngine.computePeakAmplitude(loud, loud.size))
        val db = ZeroGapAudioEngine.computeRmsDb(loud, loud.size)
        assertTrue("Expected ~ -6 dB, got $db", db in -7.0..-5.0)
    }

    @Test
    fun appSettings_phase4FieldsRoundTripAndLegacyCompat() {
        val original = AppSettings.getDefaultInstance()
            .setAutoSaveLowBatteryPercent(10)
            .setVolumeKeyBookmarkEnabled(true)
            .setAudioRecorderSettings(
                AppSettings.getDefaultInstance().audioRecorderSettings
                    .setUseZeroGapEngine(true)
                    .setVadEnabled(true)
                    .setVadThresholdDb(-45)
            )
            .setVideoRecorderSettings(
                AppSettings.getDefaultInstance().videoRecorderSettings
                    .setEnableCrashSafeFmp4(true)
            )
            .setLastRecording(
                RecordingInformation(
                    folderPath = "_'internal",
                    recordingStart = LocalDateTime.of(2026, 12, 19, 22, 0, 0),
                    batchesAmount = 3,
                    maxDuration = 900_000L,
                    intervalDuration = 60_000L,
                    fileExtension = "mp4",
                    type = RecordingInformation.Type.VIDEO,
                    bookmarkedSegments = setOf(2L),
                    bookmarks = listOf(RecordingBookmark(2L, 1000L, 60_000L)),
                )
            )
        val decoded = AppSettings.fromExportedString(original.exportToString())
        assertEquals(10, decoded.autoSaveLowBatteryPercent)
        assertTrue(decoded.volumeKeyBookmarkEnabled)
        assertTrue(decoded.audioRecorderSettings.useZeroGapEngine)
        assertTrue(decoded.audioRecorderSettings.vadEnabled)
        assertEquals(-45, decoded.audioRecorderSettings.vadThresholdDb)
        assertTrue(decoded.videoRecorderSettings.enableCrashSafeFmp4)
        assertEquals(setOf(2L), decoded.lastRecording?.bookmarkedSegments)
        assertEquals(1, decoded.lastRecording?.bookmarks?.size)
    }
}

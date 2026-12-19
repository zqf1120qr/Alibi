package app.myzel394.alibi

import app.myzel394.alibi.db.AppSettings
import app.myzel394.alibi.db.AudioRecorderSettings
import app.myzel394.alibi.db.RecordingInformation
import app.myzel394.alibi.db.VideoRecorderSettings
import app.myzel394.alibi.helpers.BatchesFolder
import app.myzel394.alibi.helpers.RecordingExporter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class StorageAndFilenameTest {

    @Test
    fun formatBatchFileName_sanitizesColonsAndDots() {
        val timestamp = LocalDateTime.of(2026, 12, 18, 18, 30, 45, 123_000_000)
        val formatted = BatchesFolder.formatBatchFileName(timestamp, "mp4")
        assertEquals("2026-12-18T18-30-45_123.mp4", formatted)
    }

    @Test
    fun resolveUniqueFileName_appendsCounterOnConflicts() {
        val existing = setOf("clip.mp4", "clip (1).mp4", "notes")
        assertEquals("fresh.mp4", RecordingExporter.resolveUniqueFileName("fresh.mp4", existing))
        assertEquals("clip (2).mp4", RecordingExporter.resolveUniqueFileName("clip.mp4", existing))
        assertEquals("notes (1)", RecordingExporter.resolveUniqueFileName("notes", existing))
    }

    @Test
    fun audioStorageEstimation_isReasonableAndMuchLowerThanLegacy350MiB() {
        val settings = AppSettings.getDefaultInstance()
        val audioBytesPerMin = BatchesFolder.requiredBytesForOneMinuteOfAudio(settings)
        // 默认 320kbps 约 ~2.86 MiB/min，应在 1 MiB ~ 5 MiB 之间，绝不会误报 350 MiB/min
        assertTrue(audioBytesPerMin in (1L * 1024 * 1024)..(5L * 1024 * 1024))

        val lowBitrateBytes = BatchesFolder.estimateAudioBytesPerMinute(16_000)
        assertEquals(1L * 1024 * 1024, lowBitrateBytes)
    }

    @Test
    fun videoStorageEstimation_scalesWithQualityAndBitrate() {
        val uhdSettings = AppSettings.getDefaultInstance().setVideoRecorderSettings(
            VideoRecorderSettings(quality = "UHD", targetedVideoBitRate = null)
        )
        val sdSettings = AppSettings.getDefaultInstance().setVideoRecorderSettings(
            VideoRecorderSettings(quality = "SD", targetedVideoBitRate = null)
        )
        val uhdBytes = BatchesFolder.requiredBytesForOneMinuteOfVideo(uhdSettings)
        val sdBytes = BatchesFolder.requiredBytesForOneMinuteOfVideo(sdSettings)
        assertTrue(uhdBytes > sdBytes)

        val explicitBitrateBytes = BatchesFolder.estimateVideoBytesPerMinute(
            targetedVideoBitRate = 8_000_000,
            qualityKey = null,
            audioBitRate = AudioRecorderSettings().bitRate,
            includeAudio = false,
        )
        // 8 Mbps * 60s / 8 * 1.15 = 69,000,000 bytes
        assertEquals(69_000_000L, explicitBitrateBytes)
    }

    @Test
    fun recordingInformation_startDateModesBehaveConsistently() {
        val start = LocalDateTime.of(2026, 12, 18, 10, 0, 0)
        val info = RecordingInformation(
            folderPath = "_'internal",
            recordingStart = start,
            batchesAmount = 4,
            maxDuration = 15 * 60 * 1000L,
            intervalDuration = 60 * 1000L,
            fileExtension = "mp4",
            type = RecordingInformation.Type.VIDEO,
        )

        assertEquals(start, info.getStartDateForFilename(AppSettings.FilenameFormat.DATETIME_ABSOLUTE_START))
        assertEquals(210_000L, info.getFullDuration())
    }
}

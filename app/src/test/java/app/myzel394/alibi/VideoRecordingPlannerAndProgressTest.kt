package app.myzel394.alibi

import app.myzel394.alibi.db.AppSettings
import app.myzel394.alibi.db.AudioRecorderSettings
import app.myzel394.alibi.db.RecordingInformation
import app.myzel394.alibi.db.VideoRecorderSettings
import app.myzel394.alibi.helpers.BatchesFolder
import app.myzel394.alibi.helpers.VideoRecordingPlanner
import app.myzel394.alibi.helpers.VideoRecordingPlanner.EngineType
import app.myzel394.alibi.helpers.VideoRecordingPlanner.FpsMatchKind
import app.myzel394.alibi.helpers.VideoRecordingPlanner.FpsRange
import app.myzel394.alibi.helpers.VideoRecordingPlanner.VideoResolution
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class VideoRecordingPlannerAndProgressTest {

    @Test
    fun selectBestFpsRange_prefersExactThenDynamicThenFallback() {
        val exactRanges = listOf(FpsRange(15, 30), FpsRange(30, 60), FpsRange(60, 60))
        val exact = VideoRecordingPlanner.selectBestFpsRange(60, exactRanges)
        assertEquals(FpsRange(60, 60), exact.selectedRange)
        assertEquals(60, exact.effectiveUpperFps)
        assertEquals(FpsMatchKind.EXACT_LOCKED, exact.kind)

        val dynamicRanges = listOf(FpsRange(15, 60), FpsRange(30, 60), FpsRange(30, 30))
        val dynamic = VideoRecordingPlanner.selectBestFpsRange(60, dynamicRanges)
        assertEquals(FpsRange(30, 60), dynamic.selectedRange)
        assertEquals(60, dynamic.effectiveUpperFps)
        assertEquals(FpsMatchKind.DYNAMIC_RANGE, dynamic.kind)

        val capped = VideoRecordingPlanner.selectBestFpsRange(60, dynamicRanges, maxResolutionFps = 30)
        assertEquals(FpsRange(30, 30), capped.selectedRange)
        assertEquals(30, capped.effectiveUpperFps)
        assertEquals(FpsMatchKind.FALLBACK_LOWER, capped.kind)

        val auto = VideoRecordingPlanner.selectBestFpsRange(null, exactRanges)
        assertNull(auto.selectedRange)
        assertEquals(FpsMatchKind.AUTO, auto.kind)
    }

    @Test
    fun planRecordingConfig_unlocks4k60ViaCamera2WhenCameraXIsRestricted() {
        val c2Res4k = VideoResolution(3840, 2160)
        val c2Res1080 = VideoResolution(1920, 1080)
        val plan = VideoRecordingPlanner.planRecordingConfig(
            requestedQualityKey = "UHD",
            requestedFps = 60,
            requestedBitRate = null,
            cameraXSupportedQualities = setOf("FHD", "HD", "SD"),
            cameraXFpsRanges = listOf(FpsRange(15, 30), FpsRange(30, 30)),
            camera2Sizes = listOf(c2Res4k, c2Res1080),
            camera2FpsRanges = listOf(FpsRange(15, 30), FpsRange(30, 30), FpsRange(30, 60)),
            camera2MaxFpsForSize = { res -> if (res == c2Res4k) 60 else 60 },
        )

        assertEquals(EngineType.CAMERA2_HIGH_SPEC, plan.engine)
        assertEquals(c2Res4k, plan.camera2Resolution)
        assertEquals(FpsRange(30, 60), plan.fpsMatch.selectedRange)
        assertEquals(60_000_000, plan.effectiveVideoBitRate)
        assertTrue(plan.usedCamera2Unlock)
        assertFalse(plan.needsFallbackNotice)
    }

    @Test
    fun planRecordingConfig_reportsFallbackNoticeWhen4kIsLimitedTo30fps() {
        val c2Res4k = VideoResolution(3840, 2160)
        val plan = VideoRecordingPlanner.planRecordingConfig(
            requestedQualityKey = "UHD",
            requestedFps = 60,
            requestedBitRate = null,
            cameraXSupportedQualities = setOf("FHD", "HD"),
            cameraXFpsRanges = listOf(FpsRange(30, 30)),
            camera2Sizes = listOf(c2Res4k, VideoResolution(1920, 1080)),
            camera2FpsRanges = listOf(FpsRange(30, 30), FpsRange(30, 60)),
            camera2MaxFpsForSize = { res -> if (res == c2Res4k) 30 else 60 },
        )

        assertEquals(EngineType.CAMERA2_HIGH_SPEC, plan.engine)
        assertEquals(c2Res4k, plan.camera2Resolution)
        assertEquals(FpsRange(30, 30), plan.fpsMatch.selectedRange)
        assertEquals(40_000_000, plan.effectiveVideoBitRate)
        assertTrue(plan.needsFallbackNotice)
    }

    @Test
    fun planRecordingConfig_keepsCameraXWhenNativelySupportedAndFallsBackIfBothLack4k() {
        val nativePlan = VideoRecordingPlanner.planRecordingConfig(
            requestedQualityKey = "UHD",
            requestedFps = 60,
            requestedBitRate = null,
            cameraXSupportedQualities = setOf("UHD", "FHD", "HD"),
            cameraXFpsRanges = listOf(FpsRange(30, 60)),
            camera2Sizes = listOf(VideoResolution(3840, 2160)),
            camera2FpsRanges = listOf(FpsRange(30, 60)),
        )
        assertEquals(EngineType.CAMERAX, nativePlan.engine)
        assertEquals(FpsRange(30, 60), nativePlan.fpsMatch.selectedRange)
        assertFalse(nativePlan.usedCamera2Unlock)
        assertFalse(nativePlan.needsFallbackNotice)

        val frontFallbackPlan = VideoRecordingPlanner.planRecordingConfig(
            requestedQualityKey = "UHD",
            requestedFps = 60,
            requestedBitRate = null,
            cameraXSupportedQualities = setOf("FHD", "HD"),
            cameraXFpsRanges = listOf(FpsRange(30, 30)),
            camera2Sizes = listOf(VideoResolution(1920, 1080), VideoResolution(1280, 720)),
            camera2FpsRanges = listOf(FpsRange(30, 30)),
        )
        assertEquals(EngineType.CAMERAX, frontFallbackPlan.engine)
        assertEquals("FHD", frontFallbackPlan.targetQualityKey)
        assertTrue(frontFallbackPlan.needsFallbackNotice)
    }

    @Test
    fun planRecordingConfig_preserves4kAt30fpsInsteadOfSilentlyDroppingTo1080p60() {
        // 小米设备典型场景：CameraX 支持 UHD 但 4K 仅 30fps，1080p 支持 60fps
        val c2Res4k = VideoResolution(3840, 2160)
        val plan = VideoRecordingPlanner.planRecordingConfig(
            requestedQualityKey = "UHD",
            requestedFps = 60,
            requestedBitRate = null,
            cameraXSupportedQualities = setOf("UHD", "FHD", "HD"),
            cameraXFpsRanges = listOf(FpsRange(15, 30), FpsRange(30, 30), FpsRange(30, 60)),
            cameraXQualityMaxFpsMap = mapOf("UHD" to 30, "FHD" to 60),
            camera2Sizes = listOf(c2Res4k, VideoResolution(1920, 1080)),
            camera2FpsRanges = listOf(FpsRange(15, 30), FpsRange(30, 30), FpsRange(30, 60)),
            camera2MaxFpsForSize = { res -> if (res == c2Res4k) 30 else 60 },
        )

        assertEquals(EngineType.CAMERAX, plan.engine)
        assertEquals("UHD", plan.targetQualityKey)
        assertEquals(30, plan.fpsMatch.effectiveUpperFps)
        assertEquals(FpsRange(30, 30), plan.fpsMatch.selectedRange)
        assertTrue(plan.needsFallbackNotice)
    }

    @Test
    fun planRecordingConfig_usesCamera2HighSpeedWhen4k60ExposedViaHighSpeed() {
        val c2Res4k = VideoResolution(3840, 2160)
        val plan = VideoRecordingPlanner.planRecordingConfig(
            requestedQualityKey = "UHD",
            requestedFps = 60,
            requestedBitRate = null,
            cameraXSupportedQualities = setOf("UHD", "FHD"),
            cameraXFpsRanges = listOf(FpsRange(15, 30), FpsRange(30, 60)),
            cameraXQualityMaxFpsMap = mapOf("UHD" to 30, "FHD" to 60),
            camera2Sizes = listOf(c2Res4k, VideoResolution(1920, 1080)),
            camera2FpsRanges = listOf(FpsRange(15, 30), FpsRange(30, 60)),
            camera2MaxFpsForSize = { res -> if (res == c2Res4k) 30 else 60 },
            camera2HighSpeedMap = mapOf(c2Res4k to listOf(FpsRange(30, 60), FpsRange(60, 60))),
        )

        assertEquals(EngineType.CAMERA2_HIGH_SPEC, plan.engine)
        assertTrue(plan.useHighSpeedSession)
        assertEquals(c2Res4k, plan.camera2Resolution)
        assertEquals(FpsRange(60, 60), plan.fpsMatch.selectedRange)
        assertFalse(plan.needsFallbackNotice)
    }

    @Test
    fun orientationHint_matchesBackAndFrontSensors() {
        assertEquals(90, VideoRecordingPlanner.computeMediaRecorderOrientationHint(90, 0))
        assertEquals(0, VideoRecordingPlanner.computeMediaRecorderOrientationHint(90, 90))
        assertEquals(270, VideoRecordingPlanner.computeMediaRecorderOrientationHint(90, 180))
        assertEquals(180, VideoRecordingPlanner.computeMediaRecorderOrientationHint(90, 270))

        assertEquals(270, VideoRecordingPlanner.computeMediaRecorderOrientationHint(270, 0))
        assertEquals(180, VideoRecordingPlanner.computeMediaRecorderOrientationHint(270, 90))
    }

    @Test
    fun recordingDurationAndConcatProgress_useMeasuredDurationOverHeuristic() {
        val info = RecordingInformation(
            folderPath = "_'internal",
            recordingStart = LocalDateTime.of(2026, 12, 18, 20, 0, 0),
            batchesAmount = 2,
            maxDuration = 30 * 60 * 1000L,
            intervalDuration = 5 * 60 * 1000L,
            fileExtension = "mp4",
            type = RecordingInformation.Type.VIDEO,
            totalDurationMs = 74_500L,
        )
        assertEquals(74_500L, info.getFullDuration())

        val parsed = AppSettings.fromExportedString(
            AppSettings.getDefaultInstance().setLastRecording(info).exportToString()
        )
        assertEquals(74_500L, parsed.lastRecording?.getFullDuration())

        assertEquals(0.5f, BatchesFolder.computeConcatProgress(37_250L, 74_500L), 0.001f)
        assertEquals(1.0f, BatchesFolder.computeConcatProgress(90_000L, 74_500L), 0.001f)
        assertEquals(0.0f, BatchesFolder.computeConcatProgress(-100L, 74_500L), 0.001f)
    }

    @Test
    fun videoStorageEstimation_scalesFor4k60fps() {
        val bytes4k30 = BatchesFolder.estimateVideoBytesPerMinute(
            targetedVideoBitRate = null,
            qualityKey = "UHD",
            audioBitRate = AudioRecorderSettings().bitRate,
            targetFrameRate = 30,
        )
        val bytes4k60 = BatchesFolder.estimateVideoBytesPerMinute(
            targetedVideoBitRate = null,
            qualityKey = "UHD",
            audioBitRate = AudioRecorderSettings().bitRate,
            targetFrameRate = 60,
        )
        assertTrue(bytes4k60 > bytes4k30)

        val settings4k60 = AppSettings.getDefaultInstance().setVideoRecorderSettings(
            VideoRecorderSettings(quality = "UHD", targetFrameRate = 60)
        )
        assertEquals(bytes4k60, BatchesFolder.requiredBytesForOneMinuteOfVideo(settings4k60))
    }
}

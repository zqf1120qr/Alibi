package app.camera.alibi.helpers

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.media.CamcorderProfile
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.core.DynamicRange
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.Quality
import androidx.camera.video.Recorder
import app.camera.alibi.db.VideoRecorderSettings
import app.camera.alibi.helpers.VideoRecordingPlanner.FpsRange
import app.camera.alibi.helpers.VideoRecordingPlanner.VideoResolution
import app.camera.alibi.ui.utils.CameraInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * 实时探测设备前后摄在 CameraX VideoCapabilities、Camera2 标准流配置
 * 及 Camera2 高速视频通道（ConstrainedHighSpeed）下的真实视频分辨率与帧率能力。
 */
object CameraCapabilitiesProbe {
    private const val TAG = "CameraCapabilitiesProbe"

    data class CameraCapabilityInfo(
        val cameraId: String,
        val lens: CameraInfo.Lens,
        val cameraXQualities: List<Quality>,
        val cameraXQualityKeys: Set<String>,
        val cameraXQualityMaxFpsMap: Map<String, Int>,
        val cameraXFpsRanges: List<FpsRange>,
        val camera2Sizes: List<VideoResolution>,
        val camera2FpsRanges: List<FpsRange>,
        val camera2SizeMaxFpsMap: Map<VideoResolution, Int>,
        val camera2HighSpeedMap: Map<VideoResolution, List<FpsRange>>,
        val encoderProfile4kMaxFps: Int?,
        val hasCameraXProbe: Boolean,
        val supportsCameraXStabilization: Boolean = false,
        val supportsCamera2VideoEis: Boolean = false,
        val supportsCamera2PreviewEis: Boolean = false,
        val supportsCamera2Ois: Boolean = false,
    ) {
        val supportsAnyEis: Boolean
            get() = supportsCameraXStabilization || supportsCamera2VideoEis || supportsCamera2PreviewEis

        val supportsAnyStabilization: Boolean
            get() = supportsAnyEis || supportsCamera2Ois
        val supportsCameraX4k: Boolean
            get() = "UHD" in cameraXQualityKeys

        val supportsCamera24k: Boolean
            get() = camera2Sizes.any { it.isAtLeast4k }

        val supportsCamera21080p: Boolean
            get() = camera2Sizes.any { it.isAtLeast1080p }

        val camera24kResolution: VideoResolution?
            get() = VideoRecordingPlanner.selectBestCamera2Size("UHD", camera2Sizes)
                ?.takeIf { it.isAtLeast4k }

        val camera24kHighSpeedMaxFps: Int?
            get() = camera2HighSpeedMap.entries
                .filter { it.key.isAtLeast4k }
                .flatMap { it.value }
                .maxOfOrNull { it.upper }

        val camera24kMaxFps: Int?
            get() {
                val res4k = camera24kResolution ?: return null
                val durationCap = camera2SizeMaxFpsMap[res4k]
                val aeCap = camera2FpsRanges.maxOfOrNull { it.upper }
                val standardCap = when {
                    durationCap != null && aeCap != null -> minOf(durationCap, aeCap)
                    durationCap != null -> durationCap
                    else -> aeCap
                }
                // 仅统计标准录像通道上限，避免把慢动作 HighSpeed 通道误报为常规录像可用帧率
                return listOfNotNull(standardCap, encoderProfile4kMaxFps).maxOrNull()
            }

        val camera21080pMaxFps: Int?
            get() {
                val res1080 = VideoRecordingPlanner.selectBestCamera2Size("FHD", camera2Sizes)
                    ?.takeIf { it.isAtLeast1080p } ?: return null
                val durationCap = camera2SizeMaxFpsMap[res1080]
                val aeCap = camera2FpsRanges.maxOfOrNull { it.upper }
                return when {
                    durationCap != null && aeCap != null -> minOf(durationCap, aeCap)
                    durationCap != null -> durationCap
                    else -> aeCap
                }
            }

        val cameraXMaxFps: Int
            get() = cameraXFpsRanges.maxOfOrNull { it.upper } ?: 30

        val camera2MaxFps: Int
            get() = camera2FpsRanges.maxOfOrNull { it.upper } ?: 30

        val supportsCamera24k60: Boolean
            get() = supportsCamera24k && (camera24kMaxFps ?: 0) >= 60

        val supportsCamera21080p60: Boolean
            get() = supportsCamera21080p && (camera21080pMaxFps ?: 0) >= 60

        val needsCamera2UnlockFor4k: Boolean
            get() = hasCameraXProbe && !supportsCameraX4k && supportsCamera24k

        val needsCamera2UnlockFor60fps: Boolean
            get() {
                if (!hasCameraXProbe) return false
                val cx4kFps = cameraXQualityMaxFpsMap["UHD"] ?: 0
                val c24kFps = camera24kMaxFps ?: 0
                return (supportsCamera24k60 && cx4kFps < 60) ||
                    (cameraXMaxFps < 60 && (supportsCamera24k60 || supportsCamera21080p60)) ||
                    (c24kFps > cx4kFps && c24kFps >= 60)
            }

        fun maxFpsForResolution(resolution: VideoResolution): Int? {
            val durationCap = camera2SizeMaxFpsMap[resolution]
            val aeCap = camera2FpsRanges.maxOfOrNull { it.upper }
            val standardCap = when {
                durationCap != null && aeCap != null -> minOf(durationCap, aeCap)
                durationCap != null -> durationCap
                else -> aeCap
            }
            if (resolution.isAtLeast4k && encoderProfile4kMaxFps != null) {
                val profileCap = if (aeCap != null) minOf(encoderProfile4kMaxFps, aeCap) else encoderProfile4kMaxFps
                return listOfNotNull(standardCap, profileCap).maxOrNull()
            }
            return standardCap
        }

        fun effectiveMaxResolutionShortLabel(): String = when {
            supportsCameraX4k || supportsCamera24k -> "4K (2160p)"
            "FHD" in cameraXQualityKeys || supportsCamera21080p -> "1080p"
            "HD" in cameraXQualityKeys || camera2Sizes.any { it.isAtLeast720p } -> "720p"
            else -> "480p"
        }

        fun effectiveMaxFpsForMaxResolution(): Int = when {
            supportsCameraX4k || supportsCamera24k -> camera24kMaxFps ?: maxOf(cameraXQualityMaxFpsMap["UHD"] ?: 30, 30)
            "FHD" in cameraXQualityKeys || supportsCamera21080p -> camera21080pMaxFps ?: maxOf(cameraXMaxFps, 30)
            else -> maxOf(cameraXMaxFps, camera2MaxFps)
        }
    }

    private fun mapLensFacing(lensFacing: Int?): CameraInfo.Lens = when (lensFacing) {
        CameraCharacteristics.LENS_FACING_BACK -> CameraInfo.Lens.BACK
        CameraCharacteristics.LENS_FACING_FRONT -> CameraInfo.Lens.FRONT
        CameraCharacteristics.LENS_FACING_EXTERNAL -> CameraInfo.Lens.EXTERNAL
        else -> CameraInfo.Lens.UNKNOWN
    }

    private fun qualityToKey(quality: Quality): String? =
        VideoRecorderSettings.QUALITY_NAME_QUALITY_MAP.entries
            .firstOrNull { it.value == quality }
            ?.key

    fun probeCamera2Only(context: Context): List<CameraCapabilityInfo> {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return emptyList()
        return runCatching {
            manager.cameraIdList.mapNotNull { id ->
                buildCamera2Capability(
                    manager = manager,
                    cameraId = id,
                    cameraXQualities = emptyList(),
                    cameraXQualityMaxFpsMap = emptyMap(),
                    cameraXFpsRanges = emptyList(),
                    hasCameraXProbe = false,
                )
            }
        }.getOrElse { error ->
            Log.w(TAG, "Failed to probe Camera2 capabilities", error)
            emptyList()
        }
    }

    private data class CameraXProbeData(
        val qualities: List<Quality>,
        val qualityMaxFpsMap: Map<String, Int>,
        val fpsRanges: List<FpsRange>,
        val supportsStabilization: Boolean,
    )

    @OptIn(ExperimentalCamera2Interop::class)
    suspend fun probeAll(context: Context): List<CameraCapabilityInfo> {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return emptyList()
        val provider = withContext(Dispatchers.IO) {
            runCatching { ProcessCameraProvider.getInstance(context).get() }.getOrNull()
        }

        val cxMap = mutableMapOf<String, CameraXProbeData>()
        if (provider != null) {
            for (camInfo in provider.availableCameraInfos) {
                runCatching {
                    val cam2Id = Camera2CameraInfo.from(camInfo).cameraId
                    val videoCaps = Recorder.getVideoCapabilities(camInfo)
                    val qualities = videoCaps.getSupportedQualities(DynamicRange.SDR)
                    val supportsStabilization = runCatching { videoCaps.isStabilizationSupported }.getOrDefault(false)
                    val qualityFpsMap = mutableMapOf<String, Int>()
                    for (quality in qualities) {
                        val key = qualityToKey(quality) ?: continue
                        val profileFps = runCatching {
                            videoCaps.getProfiles(quality, DynamicRange.SDR)?.defaultVideoProfile?.frameRate
                        }.getOrNull()
                        if (profileFps != null && profileFps > 0) {
                            qualityFpsMap[key] = profileFps
                        }
                    }
                    val fpsRanges = camInfo.supportedFrameRateRanges
                        .map { FpsRange(it.lower, it.upper) }
                        .sorted()
                    cxMap[cam2Id] = CameraXProbeData(qualities, qualityFpsMap, fpsRanges, supportsStabilization)
                }
            }
        }

        return runCatching {
            manager.cameraIdList.mapNotNull { id ->
                val cxEntry = cxMap[id]
                buildCamera2Capability(
                    manager = manager,
                    cameraId = id,
                    cameraXQualities = cxEntry?.qualities ?: emptyList(),
                    cameraXQualityMaxFpsMap = cxEntry?.qualityMaxFpsMap ?: emptyMap(),
                    cameraXFpsRanges = cxEntry?.fpsRanges ?: emptyList(),
                    hasCameraXProbe = cxEntry != null,
                    supportsCameraXStabilization = cxEntry?.supportsStabilization ?: false,
                )
            }
        }.getOrElse { error ->
            Log.w(TAG, "Failed to probe all camera capabilities", error)
            emptyList()
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun probeForSelector(
        context: Context,
        cameraProvider: ProcessCameraProvider?,
        selector: CameraSelector,
        requestedLensFacing: Int,
    ): CameraCapabilityInfo? {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return null

        var targetCameraId: String? = null
        var cxQualities: List<Quality> = emptyList()
        var cxQualityMaxFpsMap: Map<String, Int> = emptyMap()
        var cxFpsRanges: List<FpsRange> = emptyList()
        var hasCameraXProbe = false
        var supportsCameraXStabilization = false

        if (cameraProvider != null) {
            runCatching {
                val matched = selector.filter(cameraProvider.availableCameraInfos).firstOrNull()
                if (matched != null) {
                    targetCameraId = Camera2CameraInfo.from(matched).cameraId
                    val videoCaps = Recorder.getVideoCapabilities(matched)
                    cxQualities = videoCaps.getSupportedQualities(DynamicRange.SDR)
                    supportsCameraXStabilization = runCatching { videoCaps.isStabilizationSupported }.getOrDefault(false)
                    val qFps = mutableMapOf<String, Int>()
                    for (quality in cxQualities) {
                        val key = qualityToKey(quality) ?: continue
                        val fps = runCatching {
                            videoCaps.getProfiles(quality, DynamicRange.SDR)?.defaultVideoProfile?.frameRate
                        }.getOrNull()
                        if (fps != null && fps > 0) {
                            qFps[key] = fps
                        }
                    }
                    cxQualityMaxFpsMap = qFps
                    cxFpsRanges = matched.supportedFrameRateRanges
                        .map { FpsRange(it.lower, it.upper) }
                        .sorted()
                    hasCameraXProbe = true
                }
            }
        }

        if (targetCameraId == null) {
            targetCameraId = runCatching {
                manager.cameraIdList.firstOrNull { id ->
                    val facing = manager.getCameraCharacteristics(id)
                        .get(CameraCharacteristics.LENS_FACING)
                    facing == requestedLensFacing
                } ?: manager.cameraIdList.firstOrNull { it == requestedLensFacing.toString() }
                    ?: manager.cameraIdList.firstOrNull()
            }.getOrNull()
        }

        val resolvedId = targetCameraId ?: return null
        return buildCamera2Capability(
            manager = manager,
            cameraId = resolvedId,
            cameraXQualities = cxQualities,
            cameraXQualityMaxFpsMap = cxQualityMaxFpsMap,
            cameraXFpsRanges = cxFpsRanges,
            hasCameraXProbe = hasCameraXProbe,
            supportsCameraXStabilization = supportsCameraXStabilization,
        )
    }

    private fun probeEncoderProfile4kMaxFps(cameraId: String): Int? {
        val numericId = cameraId.toIntOrNull()
        var bestFps: Int? = null
        // 仅查询标准 QUALITY_2160P，不包含慢动作专用 QUALITY_HIGH_SPEED_2160P
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                CamcorderProfile.getAll(cameraId, CamcorderProfile.QUALITY_2160P)
                    ?.videoProfiles?.forEach { profile ->
                        val fps = profile.frameRate
                        if (fps > 0 && (bestFps == null || fps > bestFps!!)) {
                            bestFps = fps
                        }
                    }
            }
        } else if (numericId != null) {
            @Suppress("DEPRECATION")
            runCatching {
                if (CamcorderProfile.hasProfile(numericId, CamcorderProfile.QUALITY_2160P)) {
                    val fps = CamcorderProfile.get(numericId, CamcorderProfile.QUALITY_2160P).videoFrameRate
                    if (fps > 0 && (bestFps == null || fps > bestFps!!)) {
                        bestFps = fps
                    }
                }
            }
        }
        return bestFps
    }

    private fun buildCamera2Capability(
        manager: CameraManager,
        cameraId: String,
        cameraXQualities: List<Quality>,
        cameraXQualityMaxFpsMap: Map<String, Int>,
        cameraXFpsRanges: List<FpsRange>,
        hasCameraXProbe: Boolean,
        supportsCameraXStabilization: Boolean = false,
    ): CameraCapabilityInfo? {
        return runCatching {
            val characteristics = manager.getCameraCharacteristics(cameraId)
            val lens = mapLensFacing(characteristics.get(CameraCharacteristics.LENS_FACING))
            val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val rawSizes = map?.getOutputSizes(MediaRecorder::class.java)?.toList().orEmpty()

            val sizeMaxFpsMap = LinkedHashMap<VideoResolution, Int>()
            val resolutions = rawSizes
                .map { size ->
                    val res = VideoResolution(size.width, size.height)
                    val minDurationNs = runCatching {
                        map?.getOutputMinFrameDuration(MediaRecorder::class.java, size) ?: 0L
                    }.getOrDefault(0L)
                    if (minDurationNs > 0L) {
                        val maxFps = (1_000_000_000.0 / minDurationNs).roundToInt().coerceAtLeast(1)
                        sizeMaxFpsMap[res] = maxFps
                    }
                    res
                }
                .distinct()
                .sortedByDescending { it.pixelCount }

            val fpsRanges = characteristics
                .get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                ?.map { FpsRange(it.lower, it.upper) }
                ?.distinct()
                ?.sorted()
                .orEmpty()

            val highSpeedMap = LinkedHashMap<VideoResolution, List<FpsRange>>()
            runCatching {
                map?.highSpeedVideoSizes?.forEach { size ->
                    val ranges = map.getHighSpeedVideoFpsRangesFor(size)
                        ?.map { FpsRange(it.lower, it.upper) }
                        ?.distinct()
                        ?.sorted()
                        .orEmpty()
                    if (ranges.isNotEmpty()) {
                        highSpeedMap[VideoResolution(size.width, size.height)] = ranges
                    }
                }
            }

            val videoStabModes = characteristics
                .get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
                ?: IntArray(0)
            val opticalStabModes = characteristics
                .get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                ?: IntArray(0)
            val supportsVideoEis = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON in videoStabModes
            val supportsPreviewEis = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION in videoStabModes
            val supportsOis = CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON in opticalStabModes

            CameraCapabilityInfo(
                cameraId = cameraId,
                lens = lens,
                cameraXQualities = cameraXQualities,
                cameraXQualityKeys = cameraXQualities.mapNotNull(::qualityToKey).toSet(),
                cameraXQualityMaxFpsMap = cameraXQualityMaxFpsMap,
                cameraXFpsRanges = cameraXFpsRanges,
                camera2Sizes = resolutions,
                camera2FpsRanges = fpsRanges,
                camera2SizeMaxFpsMap = sizeMaxFpsMap,
                camera2HighSpeedMap = highSpeedMap,
                encoderProfile4kMaxFps = probeEncoderProfile4kMaxFps(cameraId),
                hasCameraXProbe = hasCameraXProbe,
                supportsCameraXStabilization = supportsCameraXStabilization,
                supportsCamera2VideoEis = supportsVideoEis,
                supportsCamera2PreviewEis = supportsPreviewEis,
                supportsCamera2Ois = supportsOis,
            )
        }.getOrNull()
    }
}

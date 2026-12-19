package app.myzel394.alibi.helpers

/**
 * 纯 Kotlin 视频规格与帧率规划器，用于在不依赖 Android 运行时的前提下
 * 统一决策 CameraX 与 Camera2 高规/高速录制通路、智能帧率范围匹配及推荐码率。
 */
object VideoRecordingPlanner {

    data class FpsRange(
        val lower: Int,
        val upper: Int,
    ) : Comparable<FpsRange> {
        override fun compareTo(other: FpsRange): Int {
            val upperCmp = upper.compareTo(other.upper)
            return if (upperCmp != 0) upperCmp else lower.compareTo(other.lower)
        }

        override fun toString(): String = "[$lower, $upper]"
    }

    data class VideoResolution(
        val width: Int,
        val height: Int,
    ) {
        val pixelCount: Long
            get() = width.toLong() * height.toLong()

        val isAtLeast4k: Boolean
            get() = maxOf(width, height) >= 3840 && minOf(width, height) >= 2160

        val isAtLeast1080p: Boolean
            get() = maxOf(width, height) >= 1920 && minOf(width, height) >= 1080

        val isAtLeast720p: Boolean
            get() = maxOf(width, height) >= 1280 && minOf(width, height) >= 720

        fun formatLabel(): String = "${width}×${height}"
    }

    enum class EngineType {
        CAMERAX,
        CAMERA2_HIGH_SPEC,
    }

    enum class FpsMatchKind {
        AUTO,
        EXACT_LOCKED,
        DYNAMIC_RANGE,
        CONTAINING_RANGE,
        FALLBACK_LOWER,
        UNCONSTRAINED,
    }

    data class FpsMatchResult(
        val selectedRange: FpsRange?,
        val effectiveUpperFps: Int?,
        val kind: FpsMatchKind,
    )

    data class PlannedVideoConfig(
        val engine: EngineType,
        val targetQualityKey: String?,
        val camera2Resolution: VideoResolution?,
        val fpsMatch: FpsMatchResult,
        val effectiveVideoBitRate: Int?,
        val usedCamera2Unlock: Boolean,
        val useHighSpeedSession: Boolean,
        val needsFallbackNotice: Boolean,
    )

    fun selectBestFpsRange(
        targetFps: Int?,
        supportedRanges: Collection<FpsRange>,
        maxResolutionFps: Int? = null,
    ): FpsMatchResult {
        if (targetFps == null) {
            return FpsMatchResult(
                selectedRange = null,
                effectiveUpperFps = null,
                kind = FpsMatchKind.AUTO,
            )
        }
        if (supportedRanges.isEmpty()) {
            return FpsMatchResult(
                selectedRange = null,
                effectiveUpperFps = null,
                kind = FpsMatchKind.UNCONSTRAINED,
            )
        }

        val resolutionFiltered = if (maxResolutionFps != null) {
            supportedRanges.filter { it.upper <= maxResolutionFps }.ifEmpty { supportedRanges }
        } else {
            supportedRanges
        }

        // 1. 优先精确锁定 [target, target]
        resolutionFiltered.firstOrNull { it.lower == targetFps && it.upper == targetFps }?.let {
            return FpsMatchResult(it, it.upper, FpsMatchKind.EXACT_LOCKED)
        }

        // 2. 其次动态区间上限刚好等于 targetFps（如 [30, 60]），优先更高的下限
        resolutionFiltered
            .filter { it.upper == targetFps }
            .maxByOrNull { it.lower }
            ?.let {
                return FpsMatchResult(it, it.upper, FpsMatchKind.DYNAMIC_RANGE)
            }

        // 3. 再次包含目标帧率的范围（lower <= target <= upper），优先更窄上限与更高下限
        resolutionFiltered
            .filter { it.lower <= targetFps && it.upper >= targetFps }
            .minWithOrNull(compareBy<FpsRange> { it.upper }.thenByDescending { it.lower })
            ?.let {
                return FpsMatchResult(it, targetFps, FpsMatchKind.CONTAINING_RANGE)
            }

        // 4. 硬件上限低于目标帧率时，自动回落至最高可用帧率区间（如 60 -> [30, 30]）
        resolutionFiltered
            .filter { it.upper < targetFps }
            .maxWithOrNull(compareBy<FpsRange> { it.upper }.thenBy { it.lower })
            ?.let {
                return FpsMatchResult(it, it.upper, FpsMatchKind.FALLBACK_LOWER)
            }

        // 5. 所有区间下限均高于目标帧率（例如仅支持 60fps 以上）
        val minAbove = resolutionFiltered.minWithOrNull(
            compareBy<FpsRange> { it.lower }.thenBy { it.upper }
        )
        return FpsMatchResult(
            selectedRange = minAbove,
            effectiveUpperFps = minAbove?.upper,
            kind = FpsMatchKind.CONTAINING_RANGE,
        )
    }

    fun selectBestCamera2Size(
        requestedQualityKey: String?,
        availableSizes: Collection<VideoResolution>,
    ): VideoResolution? {
        if (availableSizes.isEmpty()) return null

        val standard4k = VideoResolution(3840, 2160)
        val standard1080p = VideoResolution(1920, 1080)
        val standard720p = VideoResolution(1280, 720)

        fun pickExactOrClosest(targetW: Int, targetH: Int, maxPixelCap: Long? = null): VideoResolution? {
            availableSizes.firstOrNull {
                (it.width == targetW && it.height == targetH) ||
                    (it.width == targetH && it.height == targetW)
            }?.let { return it }

            val targetPixels = targetW.toLong() * targetH.toLong()
            val targetAspect = targetW.toDouble() / targetH.toDouble()
            val capped = if (maxPixelCap != null) {
                availableSizes.filter { it.pixelCount <= maxPixelCap }.ifEmpty { availableSizes }
            } else {
                availableSizes
            }
            return capped.minByOrNull { size ->
                val longSide = maxOf(size.width, size.height).toDouble()
                val shortSide = minOf(size.width, size.height).toDouble().coerceAtLeast(1.0)
                val aspectDiff = kotlin.math.abs((longSide / shortSide) - targetAspect)
                val pixelDiff = kotlin.math.abs(size.pixelCount - targetPixels).toDouble() / targetPixels
                aspectDiff * 10.0 + pixelDiff
            }
        }

        return when (requestedQualityKey) {
            "UHD" -> pickExactOrClosest(standard4k.width, standard4k.height, maxPixelCap = 4096L * 2160L)
            "HIGHEST", null -> {
                availableSizes.firstOrNull {
                    (it.width == 3840 && it.height == 2160) || (it.width == 2160 && it.height == 3840)
                } ?: pickExactOrClosest(3840, 2160, maxPixelCap = 4096L * 2160L)
            }
            "FHD" -> pickExactOrClosest(standard1080p.width, standard1080p.height, maxPixelCap = 2560L * 1440L)
            "HD" -> pickExactOrClosest(standard720p.width, standard720p.height, maxPixelCap = 1280L * 720L)
            "SD" -> pickExactOrClosest(720, 480, maxPixelCap = 854L * 480L)
            "LOWEST" -> availableSizes
                .filter { minOf(it.width, it.height) >= 240 }
                .minByOrNull { it.pixelCount }
                ?: availableSizes.minByOrNull { it.pixelCount }
            else -> pickExactOrClosest(1920, 1080, maxPixelCap = 2560L * 1440L)
        }
    }

    fun recommendVideoBitRate(
        width: Int,
        height: Int,
        fps: Int?,
        configuredBitRate: Int?,
    ): Int {
        if (configuredBitRate != null) {
            return configuredBitRate.coerceAtLeast(250_000)
        }
        val effectiveFps = fps ?: 30
        val longSide = maxOf(width, height)
        val shortSide = minOf(width, height)
        return when {
            longSide >= 3840 && shortSide >= 2160 -> when {
                effectiveFps >= 100 -> 90_000_000
                effectiveFps >= 50 -> 60_000_000
                else -> 40_000_000
            }
            longSide >= 1920 && shortSide >= 1080 -> when {
                effectiveFps >= 100 -> 40_000_000
                effectiveFps >= 50 -> 24_000_000
                else -> 16_000_000
            }
            longSide >= 1280 && shortSide >= 720 -> if (effectiveFps >= 50) 12_000_000 else 8_000_000
            else -> 4_000_000
        }
    }

    fun qualityKeyToResolution(qualityKey: String?): VideoResolution? = when (qualityKey) {
        "UHD" -> VideoResolution(3840, 2160)
        "FHD" -> VideoResolution(1920, 1080)
        "HD" -> VideoResolution(1280, 720)
        "SD" -> VideoResolution(720, 480)
        else -> null
    }

    fun planRecordingConfig(
        requestedQualityKey: String?,
        requestedFps: Int?,
        requestedBitRate: Int?,
        cameraXSupportedQualities: Set<String>,
        cameraXFpsRanges: Collection<FpsRange>,
        cameraXQualityMaxFpsMap: Map<String, Int> = emptyMap(),
        camera2Sizes: Collection<VideoResolution>,
        camera2FpsRanges: Collection<FpsRange>,
        camera2MaxFpsForSize: (VideoResolution) -> Int? = { null },
        camera2HighSpeedMap: Map<VideoResolution, List<FpsRange>> = emptyMap(),
    ): PlannedVideoConfig {
        val wants4k = requestedQualityKey == "UHD" || requestedQualityKey == "HIGHEST"
        val cameraXSupportsUhd = "UHD" in cameraXSupportedQualities

        val c2Size = selectBestCamera2Size(requestedQualityKey, camera2Sizes)
        val c2SizeMaxFps = c2Size?.let(camera2MaxFpsForSize)
        val c2FpsMatch = selectBestFpsRange(requestedFps, camera2FpsRanges, c2SizeMaxFps)
        val c2EffectiveMaxFps = c2FpsMatch.effectiveUpperFps ?: c2SizeMaxFps ?: 30
        val c2Has4k = c2Size != null && c2Size.isAtLeast4k
        val c2MeetsFps = requestedFps == null || c2EffectiveMaxFps >= requestedFps

        // 检查目标分辨率在 CameraX 下真实允许的最高帧率（防止 1080p 支持 60fps 时误判 4K 也支持 60fps 导致静默降到 1080p）
        val resolvedCxQualityKey = when {
            requestedQualityKey == "UHD" && !cameraXSupportsUhd -> {
                listOf("FHD", "HD", "SD").firstOrNull { it in cameraXSupportedQualities } ?: "FHD"
            }
            requestedQualityKey == "HIGHEST" || requestedQualityKey == null -> {
                listOf("UHD", "FHD", "HD", "SD").firstOrNull { it in cameraXSupportedQualities } ?: "FHD"
            }
            requestedQualityKey in cameraXSupportedQualities -> requestedQualityKey
            else -> listOf("FHD", "HD", "SD").firstOrNull { it in cameraXSupportedQualities } ?: "FHD"
        }
        val cxQualityMaxFps = cameraXQualityMaxFpsMap[resolvedCxQualityKey]
            ?: if (resolvedCxQualityKey == "UHD") c2SizeMaxFps else null

        val cxFpsMatch = selectBestFpsRange(
            targetFps = requestedFps,
            supportedRanges = cameraXFpsRanges,
            maxResolutionFps = cxQualityMaxFps,
        )
        val cxMeetsFps = requestedFps == null ||
            (cxFpsMatch.effectiveUpperFps != null && cxFpsMatch.effectiveUpperFps >= requestedFps &&
                (cxQualityMaxFps == null || cxQualityMaxFps >= requestedFps))

        // 检查 Camera2 HighSpeed (ConstrainedHighSpeedCaptureSession) 是否对目标分辨率开放更高帧率
        val highSpeedMatchEntry = if (requestedFps != null && requestedFps >= 60) {
            val targetRes = qualityKeyToResolution(requestedQualityKey) ?: c2Size
            camera2HighSpeedMap.entries
                .filter { (res, ranges) ->
                    val resMatches = when {
                        requestedQualityKey == "UHD" || requestedQualityKey == "HIGHEST" -> res.isAtLeast4k
                        requestedQualityKey == "FHD" -> res.isAtLeast1080p && !res.isAtLeast4k
                        targetRes != null -> res.width == targetRes.width && res.height == targetRes.height
                        else -> res.isAtLeast1080p
                    }
                    resMatches && ranges.any { it.upper >= requestedFps }
                }
                .maxByOrNull { it.key.pixelCount }
        } else {
            null
        }

        if (highSpeedMatchEntry != null && !cxMeetsFps && !c2MeetsFps) {
            val hsRes = highSpeedMatchEntry.key
            val hsFpsMatch = selectBestFpsRange(requestedFps, highSpeedMatchEntry.value)
            val targetFpsVal = requestedFps ?: 60
            val hsUpper = hsFpsMatch.effectiveUpperFps ?: targetFpsVal
            return PlannedVideoConfig(
                engine = EngineType.CAMERA2_HIGH_SPEC,
                targetQualityKey = requestedQualityKey,
                camera2Resolution = hsRes,
                fpsMatch = hsFpsMatch,
                effectiveVideoBitRate = recommendVideoBitRate(
                    width = hsRes.width,
                    height = hsRes.height,
                    fps = hsUpper,
                    configuredBitRate = requestedBitRate,
                ),
                usedCamera2Unlock = true,
                useHighSpeedSession = true,
                needsFallbackNotice = hsUpper < targetFpsVal,
            )
        }

        val shouldUnlock4kViaCamera2 = wants4k && !cameraXSupportsUhd && c2Has4k
        val shouldUnlockHighFpsViaCamera2 =
            requestedFps != null && requestedFps >= 60 && !cxMeetsFps && c2Size != null && c2MeetsFps
        val validC2SizeForAutoFps = c2Size != null &&
            (requestedQualityKey != null || c2Size.isAtLeast1080p)

        if (c2Size != null && (shouldUnlock4kViaCamera2 || (shouldUnlockHighFpsViaCamera2 && validC2SizeForAutoFps))) {
            val targetFpsForBitrate = requestedFps?.coerceAtMost(c2EffectiveMaxFps) ?: c2SizeMaxFps?.coerceAtMost(30)
            val recommendedBitRate = recommendVideoBitRate(
                width = c2Size.width,
                height = c2Size.height,
                fps = targetFpsForBitrate,
                configuredBitRate = requestedBitRate,
            )
            val fpsDowngraded = requestedFps != null && c2EffectiveMaxFps < requestedFps
            val qualityDowngraded = requestedQualityKey == "UHD" && !c2Has4k

            return PlannedVideoConfig(
                engine = EngineType.CAMERA2_HIGH_SPEC,
                targetQualityKey = requestedQualityKey,
                camera2Resolution = c2Size,
                fpsMatch = c2FpsMatch,
                effectiveVideoBitRate = recommendedBitRate,
                usedCamera2Unlock = true,
                useHighSpeedSession = false,
                needsFallbackNotice = fpsDowngraded || qualityDowngraded,
            )
        }

        // CameraX 通路：若用户显式要求 4K 而硬件仅支持 4K 30fps，已通过 cxQualityMaxFps 钳位至 30fps，确保保留 4K 分辨率而非静默降成 1080p
        val cxTargetQuality = when {
            requestedQualityKey == "UHD" && !cameraXSupportsUhd -> resolvedCxQualityKey
            requestedQualityKey != null -> requestedQualityKey
            else -> "HIGHEST"
        }

        val estimatedCxRes = qualityKeyToResolution(resolvedCxQualityKey)
        val effectiveBitRate = if (requestedBitRate != null) {
            requestedBitRate.coerceAtLeast(250_000)
        } else if (estimatedCxRes != null && (estimatedCxRes.isAtLeast4k || (cxFpsMatch.effectiveUpperFps ?: 30) >= 50)) {
            recommendVideoBitRate(
                width = estimatedCxRes.width,
                height = estimatedCxRes.height,
                fps = cxFpsMatch.effectiveUpperFps ?: requestedFps,
                configuredBitRate = null,
            )
        } else {
            null
        }

        val qualityDowngraded = requestedQualityKey == "UHD" && cxTargetQuality != "UHD"
        val fpsDowngraded = requestedFps != null &&
            (cxFpsMatch.effectiveUpperFps != null && cxFpsMatch.effectiveUpperFps < requestedFps)

        return PlannedVideoConfig(
            engine = EngineType.CAMERAX,
            targetQualityKey = cxTargetQuality,
            camera2Resolution = null,
            fpsMatch = cxFpsMatch,
            effectiveVideoBitRate = effectiveBitRate,
            usedCamera2Unlock = false,
            useHighSpeedSession = false,
            needsFallbackNotice = qualityDowngraded || fpsDowngraded,
        )
    }

    /**
     * 计算 Camera2 MediaRecorder 的顺时针旋转角度提示（orientationHint）。
     */
    fun computeMediaRecorderOrientationHint(
        sensorOrientation: Int,
        displayRotationDegrees: Int,
    ): Int {
        return ((sensorOrientation - displayRotationDegrees) % 360 + 360) % 360
    }
}

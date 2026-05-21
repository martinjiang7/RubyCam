package com.example.voicecamera.camera

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.CamcorderProfile
import android.util.Log
import android.util.Size
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

enum class CaptureResolutionTier(val prefValue: String) {
    HIGHEST("highest"),
    UHD("uhd"),
    FHD("fhd"),
    SD("sd"),
    ;

    companion object {
        fun fromPref(value: String?): CaptureResolutionTier =
            when (value) {
                UHD.prefValue -> UHD
                FHD.prefValue -> FHD
                SD.prefValue -> SD
                else -> HIGHEST
            }
    }
}

/**
 * Picks photo (JPEG) and video (MediaRecorder) output sizes from HAL lists for a user
 * [CaptureResolutionTier], falling back to lower tiers when the chosen size is unavailable.
 */
object CaptureResolutionResolver {

    /** Set false to test uncapped front video on device; re-enable if hangs return. */
    const val FRONT_VIDEO_CAP_ENABLED = false

    private const val TAG = "VoiceCamera"

    private const val UHD_LONG_EDGE = 3840
    private const val UHD_SHORT_EDGE = 2160
    private const val FHD_LONG_EDGE = 1920
    private const val FHD_SHORT_EDGE = 1080
    private const val SD_LONG_EDGE = 1280
    private const val SD_SHORT_EDGE = 720

    data class ResolvedVideoSize(
        val size: Size,
        val tierUsed: CaptureResolutionTier,
        val sourceLabel: String,
    )

    fun queryJpegSizes(
        manager: CameraManager,
        cameraId: String,
    ): Array<Size> {
        val map =
            manager.getCameraCharacteristics(cameraId)
                .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        return map?.getOutputSizes(ImageFormat.JPEG) ?: emptyArray()
    }

    fun resolveJpegSize(
        jpegSizes: Array<Size>,
        aspectRatio: Float,
        tier: CaptureResolutionTier,
    ): Size? {
        if (jpegSizes.isEmpty()) return null
        if (tier == CaptureResolutionTier.HIGHEST) {
            return pickMaxForAspect(jpegSizes, aspectRatio)?.also {
                Log.i(TAG, "JPEG size ${it.width}x${it.height} tier=HIGHEST aspect=$aspectRatio")
            }
        }
        return resolveWithFallback(jpegSizes, aspectRatio, tier)?.let { (size, used, label) ->
            Log.i(TAG, "JPEG size ${size.width}x${size.height} $label")
            size
        }
    }

    fun resolveVideoSize(
        recSizes: Array<Size>,
        aspectRatio: Float,
        tier: CaptureResolutionTier,
        cameraId: String,
        lensFacing: Int,
    ): ResolvedVideoSize? {
        if (recSizes.isEmpty()) return null
        if (tier == CaptureResolutionTier.HIGHEST) {
            return null
        }
        val resolved =
            resolveWithFallback(recSizes, aspectRatio, tier) ?: return null
        var size = resolved.first
        var label = resolved.third
        if (FRONT_VIDEO_CAP_ENABLED &&
            lensFacing == CameraCharacteristics.LENS_FACING_FRONT
        ) {
            val capped = capFrontSize(size, recSizes, aspectRatio)
            size = capped.first
            label = capped.second
        }
        Log.i(TAG, "Video size ${size.width}x${size.height} $label")
        return ResolvedVideoSize(size, resolved.second, label)
    }

    private fun resolveWithFallback(
        sizes: Array<Size>,
        aspectRatio: Float,
        startTier: CaptureResolutionTier,
    ): Triple<Size, CaptureResolutionTier, String>? {
        val chain = fallbackChain(startTier)
        for (attemptTier in chain) {
            val picked = pickForTier(sizes, aspectRatio, attemptTier)
            if (picked != null) {
                val fallbackNote =
                    if (attemptTier != startTier) {
                        " (requested ${startTier.name}, fallback ${attemptTier.name})"
                    } else {
                        ""
                    }
                return Triple(
                    picked,
                    attemptTier,
                    "tier=${attemptTier.name}$fallbackNote",
                )
            }
        }
        return null
    }

    private fun fallbackChain(start: CaptureResolutionTier): List<CaptureResolutionTier> {
        val order =
            listOf(
                CaptureResolutionTier.UHD,
                CaptureResolutionTier.FHD,
                CaptureResolutionTier.SD,
            )
        val idx = order.indexOf(start)
        return if (idx >= 0) order.drop(idx) else listOf(start)
    }

    private fun pickForTier(
        sizes: Array<Size>,
        aspectRatio: Float,
        tier: CaptureResolutionTier,
    ): Size? {
        val (maxLong, maxShort) = tierCaps(tier, aspectRatio)
        val aspectPool = sizes.filter { aspectClose(it, aspectRatio) }
        if (aspectPool.isEmpty()) return null

        if (tier == CaptureResolutionTier.SD) {
            val sdTarget =
                if (aspectMatches(aspectRatio, 16f / 9f)) {
                    Size(1280, 720)
                } else {
                    Size(640, 480)
                }
            aspectPool.firstOrNull { it.width == sdTarget.width && it.height == sdTarget.height }
                ?.let { return it }
        }

        val capped =
            aspectPool
                .filter { s ->
                    val longE = maxOf(s.width, s.height)
                    val shortE = minOf(s.width, s.height)
                    longE <= maxLong && shortE <= maxShort
                }
                .maxByOrNull { it.width.toLong() * it.height }

        if (capped != null) return capped

        val target = nominalTarget(aspectRatio, tier) ?: return null
        return aspectPool
            .filter { s ->
                val longE = maxOf(s.width, s.height)
                val shortE = minOf(s.width, s.height)
                longE <= maxOf(target.width, target.height) &&
                    shortE <= minOf(target.width, target.height)
            }
            .maxByOrNull { it.width.toLong() * it.height }
            ?: aspectPool.minByOrNull {
                abs(it.width - target.width) + abs(it.height - target.height)
            }
    }

    private fun pickMaxForAspect(sizes: Array<Size>, aspectRatio: Float): Size? {
        val pool = sizes.filter { aspectClose(it, aspectRatio) }
        return pool.maxByOrNull { it.width.toLong() * it.height }
            ?: Camera2VideoRecorder.pickMaxAspect(sizes, aspectRatio)
            ?: Camera2VideoRecorder.pickLargest(sizes)
    }

    private fun tierCaps(tier: CaptureResolutionTier, aspectRatio: Float): Pair<Int, Int> =
        when (tier) {
            CaptureResolutionTier.UHD -> UHD_LONG_EDGE to UHD_SHORT_EDGE
            CaptureResolutionTier.FHD -> FHD_LONG_EDGE to FHD_SHORT_EDGE
            CaptureResolutionTier.SD -> SD_LONG_EDGE to SD_SHORT_EDGE
            CaptureResolutionTier.HIGHEST ->
                Int.MAX_VALUE to Int.MAX_VALUE
        }

    private fun nominalTarget(aspectRatio: Float, tier: CaptureResolutionTier): Size? =
        when (tier) {
            CaptureResolutionTier.UHD ->
                if (aspectMatches(aspectRatio, 16f / 9f)) {
                    Size(UHD_LONG_EDGE, UHD_SHORT_EDGE)
                } else {
                    Size(UHD_LONG_EDGE, (UHD_LONG_EDGE * 3 / 4))
                }
            CaptureResolutionTier.FHD ->
                if (aspectMatches(aspectRatio, 16f / 9f)) {
                    Size(FHD_LONG_EDGE, FHD_SHORT_EDGE)
                } else {
                    Size(FHD_LONG_EDGE, (FHD_LONG_EDGE * 3 / 4))
                }
            CaptureResolutionTier.SD ->
                if (aspectMatches(aspectRatio, 16f / 9f)) {
                    Size(SD_LONG_EDGE, SD_SHORT_EDGE)
                } else {
                    Size(640, 480)
                }
            CaptureResolutionTier.HIGHEST -> null
        }

    private fun capFrontSize(
        requested: Size,
        sizes: Array<Size>,
        aspectRatio: Float,
    ): Pair<Size, String> {
        val maxLong = FHD_LONG_EDGE
        val maxShort = FHD_SHORT_EDGE
        val maxPixels = FHD_LONG_EDGE.toLong() * FHD_SHORT_EDGE
        if (requested.width.toLong() * requested.height <= maxPixels) {
            return requested to "tier capped for front"
        }
        val within =
            sizes
                .filter { aspectClose(it, aspectRatio) }
                .filter { s ->
                    val longE = maxOf(s.width, s.height)
                    val shortE = minOf(s.width, s.height)
                    longE <= maxLong &&
                        shortE <= maxShort &&
                        s.width.toLong() * s.height <= maxPixels
                }
                .maxByOrNull { it.width.toLong() * it.height }
        val picked =
            within
                ?: Camera2VideoRecorder.pickMaxAspect(sizes, aspectRatio)
                ?: Camera2VideoRecorder.pickLargest(sizes)
                ?: requested
        return picked to
            "front cap ${picked.width}x${picked.height} (was ${requested.width}x${requested.height})"
    }

    fun aspectClose(size: Size, aspect: Float, tolerance: Float = 0.03f): Boolean {
        if (size.height <= 0) return false
        val r = size.width.toFloat() / size.height
        return abs(r - aspect) <= tolerance || abs(r - 1f / aspect) <= tolerance
    }

    fun aspectMatches(a: Float, b: Float, tolerance: Float = 0.03f): Boolean =
        abs(a - b) <= tolerance

    /** Camcorder profile quality hint for a resolved video size (bitrate / frame rate). */
    fun profileQualityForSize(size: Size): Int? {
        val longE = maxOf(size.width, size.height)
        val shortE = minOf(size.width, size.height)
        return when {
            longE >= 3840 && shortE >= 2160 -> CamcorderProfile.QUALITY_2160P
            longE >= 1920 && shortE >= 1080 -> CamcorderProfile.QUALITY_1080P
            longE >= 1280 && shortE >= 720 -> CamcorderProfile.QUALITY_720P
            else -> CamcorderProfile.QUALITY_480P
        }
    }
}

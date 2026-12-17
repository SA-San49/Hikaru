package eu.kanade.tachiyomi.data.coil

import mihon.feature.airingschedule.SchedulePosterCacheManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.domain.library.model.PosterResolutionPreset
import kotlin.math.abs

class AdaptivePosterResamplerTest {

    @Test
    fun `resampleArgbPixels preserves exact colors on uniform image`() {
        val srcW = 8
        val srcH = 12
        val uniformColor = 0xFF3A7BD5.toInt()
        val src = IntArray(srcW * srcH) { uniformColor }

        val dstW = 16
        val dstH = 24
        val out = AdaptivePosterResampler.resampleArgbPixels(
            srcPixels = src,
            srcWidth = srcW,
            srcHeight = srcH,
            dstWidth = dstW,
            dstHeight = dstH,
        )

        assertEquals(dstW * dstH, out.size)
        for (pixel in out) {
            assertEquals(uniformColor, pixel)
        }
    }

    @Test
    fun `area downscale kernel has zero negative lobes and sums to 1`() {
        val axis = AdaptivePosterResampler.buildKernelAxis(srcSize = 460, dstSize = 112)
        for (weights in axis.weights) {
            var sum = 0.0
            for (w in weights) {
                assertTrue(w >= 0f, "Downscale weight must be non-negative to prevent ringing: $w")
                sum += w
            }
            assertTrue(abs(sum - 1.0) < 1e-4, "Downscale weights must sum to 1.0, got $sum")
        }
    }

    @Test
    fun `computeCenterCropRect matches target aspect ratio`() {
        val crop = AdaptivePosterResampler.computeCenterCropRect(
            srcWidth = 1000,
            srcHeight = 1000,
            targetWidth = 200,
            targetHeight = 300,
        )
        assertEquals(1000, crop.height)
        assertTrue(crop.width in 666..668)
        assertTrue(crop.left > 0)
    }

    @Test
    fun `computeSampleSize keeps 4x oversampling headroom`() {
        val normalSample = AdaptivePosterResampler.computeSampleSize(
            srcWidth = 460,
            srcHeight = 650,
            targetWidth = 112,
            targetHeight = 160,
        )
        assertEquals(1, normalSample)

        val hugeSample = AdaptivePosterResampler.computeSampleSize(
            srcWidth = 2400,
            srcHeight = 3600,
            targetWidth = 112,
            targetHeight = 160,
        )
        assertEquals(4, hugeSample)
    }

    @Test
    fun `resolveCardTargetDimensions never exceeds rendered card physical pixels on any preset`() {
        val cardW = 112
        val cardH = 160
        for (display in listOf(720, 1080, 1440)) {
            for (preset in PosterResolutionPreset.entries) {
                val (targetW, targetH) = preset.resolveCardTargetDimensions(
                    cardWidthPx = cardW,
                    cardHeightPx = cardH,
                    displayShortEdgePx = display,
                    displayWidthPx = display,
                    displayHeightPx = display * 2,
                )
                assertTrue(
                    targetW <= cardW && targetH <= cardH,
                    "Preset $preset on $display exceeded card physical pixels: ${targetW}x$targetH > ${cardW}x$cardH",
                )
                assertTrue(targetW >= 1 && targetH >= 1)
            }
        }
    }

    @Test
    fun `resolveCardTargetDimensions enforces display bounds if card exceeds display`() {
        val (targetW, targetH) = PosterResolutionPreset.P2160.resolveCardTargetDimensions(
            cardWidthPx = 800,
            cardHeightPx = 1200,
            displayShortEdgePx = 720,
            displayWidthPx = 720,
            displayHeightPx = 1600,
        )
        assertEquals(720, targetW)
        assertEquals(1080, targetH)
    }

    @Test
    fun `schedule cache keys isolate adaptive presets and raw card mode`() {
        val low = AdaptivePosterRequest(
            url = "https://example.com/a.jpg",
            targetWidthPx = 80,
            targetHeightPx = 114,
            presetKey = PosterResolutionPreset.P720.name,
            adaptiveEnabled = true,
        )
        val auto = AdaptivePosterRequest(
            url = "https://example.com/a.jpg",
            targetWidthPx = 112,
            targetHeightPx = 160,
            presetKey = PosterResolutionPreset.AUTO.name,
            adaptiveEnabled = true,
        )
        val raw = AdaptivePosterRequest(
            url = "https://example.com/a.jpg",
            targetWidthPx = 112,
            targetHeightPx = 160,
            presetKey = "RAW",
            adaptiveEnabled = false,
        )
        assertNotEquals(low.processedCacheKey(), auto.processedCacheKey())
        assertNotEquals(auto.processedCacheKey(), raw.processedCacheKey())
    }

    @Test
    fun `adaptive signature reflects toggle preset and card scale changes`() {
        val sig1 = SchedulePosterCacheManager.buildAdaptiveSignature(true, PosterResolutionPreset.AUTO, 100)
        val sig2 = SchedulePosterCacheManager.buildAdaptiveSignature(false, PosterResolutionPreset.AUTO, 100)
        val sig3 = SchedulePosterCacheManager.buildAdaptiveSignature(true, PosterResolutionPreset.P720, 100)
        val sig4 = SchedulePosterCacheManager.buildAdaptiveSignature(true, PosterResolutionPreset.AUTO, 140)
        assertNotEquals(sig1, sig2)
        assertNotEquals(sig1, sig3)
        assertNotEquals(sig1, sig4)
    }

    @Test
    fun `auto summary label displays real display resolution instead of bucket`() {
        assertEquals(
            "Auto (720×1600)",
            PosterResolutionPreset.AUTO.summaryLabel(displayWidthPx = 720, displayHeightPx = 1600),
        )
        assertEquals(
            "Auto (1080×2400)",
            PosterResolutionPreset.AUTO.summaryLabel(displayWidthPx = 1080, displayHeightPx = 2400),
        )
        assertEquals(
            "1080p",
            PosterResolutionPreset.P1080.summaryLabel(displayWidthPx = 720, displayHeightPx = 1600),
        )
    }
}

package eu.kanade.tachiyomi.data.coil

import mihon.feature.airingschedule.SchedulePreferences
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.domain.library.model.GlobalPosterQualityMode
import tachiyomi.domain.library.model.PosterResolutionPreset

class AdaptivePosterResamplerTest {

    @Test
    fun `computeSampleSize preserves oversampling on high-res posters and caps tiny targets`() {
        assertEquals(1, AdaptivePosterResampler.computeSampleSize(300, 425, 168, 240))
        assertEquals(2, AdaptivePosterResampler.computeSampleSize(900, 1280, 168, 240))
        assertEquals(4, AdaptivePosterResampler.computeSampleSize(1800, 2560, 168, 240))
    }

    @Test
    fun `computeCenterCropRect centers wide and tall posters cleanly to target ratio`() {
        val wideCrop = AdaptivePosterResampler.computeCenterCropRect(
            srcWidth = 800,
            srcHeight = 400,
            targetWidth = 100,
            targetHeight = 100,
        )
        assertEquals(AdaptivePosterResampler.CropRect(left = 200, top = 0, width = 400, height = 400), wideCrop)

        val tallCrop = AdaptivePosterResampler.computeCenterCropRect(
            srcWidth = 200,
            srcHeight = 800,
            targetWidth = 100,
            targetHeight = 100,
        )
        assertEquals(AdaptivePosterResampler.CropRect(left = 0, top = 300, width = 200, height = 200), tallCrop)
    }

    @Test
    fun `lanczos3 kernel is symmetric and bounded to support radius 3`() {
        assertEquals(1.0, AdaptivePosterResampler.lanczos3(0.0), 1e-6)
        assertEquals(
            AdaptivePosterResampler.lanczos3(1.25),
            AdaptivePosterResampler.lanczos3(-1.25),
            1e-6,
        )
        assertEquals(0.0, AdaptivePosterResampler.lanczos3(3.0), 1e-6)
        assertEquals(0.0, AdaptivePosterResampler.lanczos3(-4.5), 1e-6)
    }

    @Test
    fun `resampleArgbPixels downscales high-frequency checkerboard smoothly without blocky aliasing`() {
        val srcW = 16
        val srcH = 16
        val src = IntArray(srcW * srcH) { idx ->
            val x = idx % srcW
            val y = idx / srcW
            if ((x + y) % 2 == 0) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
        }
        var yielded = false
        val dst = AdaptivePosterResampler.resampleArgbPixels(
            srcPixels = src,
            srcWidth = srcW,
            srcHeight = srcH,
            dstWidth = 4,
            dstHeight = 4,
            onPassComplete = { yielded = true },
        )
        assertTrue(yielded)
        assertEquals(16, dst.size)
        for (pixel in dst) {
            val r = (pixel ushr 16) and 0xFF
            assertTrue(r in 96..160, "Expected anti-aliased mid-gray channel, got $r")
        }
    }

    @Test
    fun `resampleArgbPixels upscales low-res posters smoothly while preserving flat borders`() {
        val src = intArrayOf(
            0xFFFF0000.toInt(),
            0xFFFF0000.toInt(),
            0xFF0000FF.toInt(),
            0xFF0000FF.toInt(),
        )
        val dst = AdaptivePosterResampler.resampleArgbPixels(
            srcPixels = src,
            srcWidth = 2,
            srcHeight = 2,
            dstWidth = 6,
            dstHeight = 6,
        )
        assertEquals(36, dst.size)
        val topPixel = dst[1]
        val bottomPixel = dst[34]
        assertTrue(((topPixel ushr 16) and 0xFF) > 200)
        assertTrue((bottomPixel and 0xFF) > 200)
    }

    @Test
    fun `resolveCardTargetDimensions matches per-card size without cramping display resolution`() {
        assertEquals(154 to 220, PosterResolutionPreset.AUTO.resolveCardTargetDimensions(154, 220, 1080))
        assertEquals(39 to 55, PosterResolutionPreset.AUTO.resolveCardTargetDimensions(39, 55, 1080))
        assertEquals(277 to 396, PosterResolutionPreset.AUTO.resolveCardTargetDimensions(277, 396, 1080))

        // Even 4K preset on a 1080p display clamps around card dimensions instead of cramping 2160px
        val (k4W, k4H) = PosterResolutionPreset.P2160.resolveCardTargetDimensions(154, 220, 1080)
        assertTrue(k4W in 180..220, "Expected lightly supersampled width near card, got $k4W")
        assertTrue(k4H in 260..310, "Expected lightly supersampled height near card, got $k4H")

        // 720p on a 1080p screen scales proportionally below 1.0x
        val (p720W, p720H) = PosterResolutionPreset.P720.resolveCardTargetDimensions(154, 220, 1080)
        assertTrue(p720W in 95..110)
        assertTrue(p720H in 140..155)
    }

    @Test
    fun `GlobalPosterQualityMode resolves optimal 2x and 4x scales for low-end vs flagship GPUs`() {
        assertEquals(2, GlobalPosterQualityMode.AUTO.resolveScale(isLargeSurface = false, isLowEndGpu = true))
        assertEquals(4, GlobalPosterQualityMode.AUTO.resolveScale(isLargeSurface = true, isLowEndGpu = true))
        assertEquals(4, GlobalPosterQualityMode.AUTO.resolveScale(isLargeSurface = false, isLowEndGpu = false))
        assertEquals(2, GlobalPosterQualityMode.X2.resolveScale(isLargeSurface = true, isLowEndGpu = false))
        assertEquals(4, GlobalPosterQualityMode.X4.resolveScale(isLargeSurface = false, isLowEndGpu = true))
    }

    @Test
    fun `computeAiInputDimensions preserves low-res covers and caps large covers cleanly`() {
        assertEquals(220 to 330, PosterResampleExecutor.computeAiInputDimensions(220, 330, 2, isLowEndDevice = true))
        assertEquals(360 to 540, PosterResampleExecutor.computeAiInputDimensions(720, 1080, 2, isLowEndDevice = true))
        assertEquals(270 to 405, PosterResampleExecutor.computeAiInputDimensions(720, 1080, 4, isLowEndDevice = true))
        assertEquals(360 to 540, PosterResampleExecutor.computeAiInputDimensions(720, 1080, 4, isLowEndDevice = false))
    }

    @Test
    fun `clampDimensions bounds 4K safely for low-memory devices while preserving aspect ratio`() {
        val (clampedW, clampedH) = AdaptivePosterResampler.clampDimensions(1440, 2160, 1440)
        assertEquals(960, clampedW)
        assertEquals(1440, clampedH)
    }

    @Test
    fun `schedule card scale clamps cleanly between 25 and 180 percent`() {
        assertEquals(25, SchedulePreferences.clampPosterCardScalePercent(10))
        assertEquals(100, SchedulePreferences.clampPosterCardScalePercent(100))
        assertEquals(180, SchedulePreferences.clampPosterCardScalePercent(220))
    }

    @Test
    fun `AdaptivePosterRequest generates distinct cache keys per preset and AI scale`() {
        val low = AdaptivePosterRequest("https://example.com/a.jpg", 103, 147, PosterResolutionPreset.P720.name)
        val auto = AdaptivePosterRequest("https://example.com/a.jpg", 154, 220, PosterResolutionPreset.AUTO.name)
        val ai2x = AdaptivePosterRequest("https://example.com/a.jpg", 0, 0, "X2", aiScale = 2)
        val ai4x = AdaptivePosterRequest("https://example.com/a.jpg", 0, 0, "X4", aiScale = 4)
        assertNotEquals(low.processedCacheKey(), auto.processedCacheKey())
        assertNotEquals(ai2x.processedCacheKey(), ai4x.processedCacheKey())
        assertNotEquals(auto.processedCacheKey(), ai2x.processedCacheKey())
    }
}

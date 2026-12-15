package eu.kanade.tachiyomi.data.coil

import mihon.feature.airingschedule.SchedulePreferences
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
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
    fun `PosterResolutionPreset resolves display buckets and portrait or panorama target dimensions`() {
        assertEquals(PosterResolutionPreset.P720, PosterResolutionPreset.resolveForDisplay(720))
        assertEquals(PosterResolutionPreset.P1080, PosterResolutionPreset.resolveForDisplay(1080))
        assertEquals(PosterResolutionPreset.P1440, PosterResolutionPreset.resolveForDisplay(1440))
        assertEquals(PosterResolutionPreset.P2160, PosterResolutionPreset.resolveForDisplay(2160))

        assertEquals(240 to 360, PosterResolutionPreset.P360.resolveTargetDimensions(1080, 2f / 3f))
        assertEquals(720 to 1080, PosterResolutionPreset.AUTO.resolveTargetDimensions(1080, 2f / 3f))
        assertEquals(1440 to 2160, PosterResolutionPreset.P2160.resolveTargetDimensions(1080, 2f / 3f))
        assertEquals(1080 to 720, PosterResolutionPreset.P1080.resolveTargetDimensions(1080, 3f / 2f))
        assertEquals("Auto (1080p)", PosterResolutionPreset.AUTO.summaryLabel(1080))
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
    fun `AdaptivePosterRequest generates distinct cache keys per resolution preset`() {
        val low = AdaptivePosterRequest("https://example.com/a.jpg", 240, 360, PosterResolutionPreset.P360.name)
        val high = AdaptivePosterRequest("https://example.com/a.jpg", 720, 1080, PosterResolutionPreset.P1080.name)
        assertNotEquals(low.processedCacheKey(), high.processedCacheKey())
    }
}

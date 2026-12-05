package eu.kanade.tachiyomi.data.coil

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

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
        // High-frequency black/white checkerboard downsampled by 4x averages into neutral gray (~128).
        for (pixel in dst) {
            val r = (pixel ushr 16) and 0xFF
            assertTrue(r in 96..160, "Expected anti-aliased mid-gray channel, got $r")
        }
    }

    @Test
    fun `resampleArgbPixels upscales low-res posters smoothly while preserving flat borders`() {
        val src = intArrayOf(
            0xFFFF0000.toInt(), 0xFFFF0000.toInt(),
            0xFF0000FF.toInt(), 0xFF0000FF.toInt(),
        )
        val dst = AdaptivePosterResampler.resampleArgbPixels(
            srcPixels = src,
            srcWidth = 2,
            srcHeight = 2,
            dstWidth = 6,
            dstHeight = 6,
        )
        assertEquals(36, dst.size)
        // Top row should stay strongly red; bottom row should stay strongly blue.
        val topPixel = dst[1]
        val bottomPixel = dst[34]
        assertTrue(((topPixel ushr 16) and 0xFF) > 200)
        assertTrue((bottomPixel and 0xFF) > 200)
    }
}

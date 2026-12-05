package eu.kanade.tachiyomi.data.coil

import android.graphics.Bitmap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

object AdaptivePosterResampler {

    private const val LANCZOS_RADIUS = 3.0
    private const val OVERSAMPLE_FACTOR = 2
    private const val POWER_OF_TWO_STEP = 2
    private const val ZERO_EPSILON = 1e-6
    private const val CENTER_DIVISOR = 2.0
    private const val CHANNEL_MAX = 255.0
    private const val CHANNEL_MAX_INT = 255
    private const val BYTE_MASK = 0xFF
    private const val SHIFT_ALPHA = 24
    private const val SHIFT_RED = 16
    private const val SHIFT_GREEN = 8
    private const val ROUNDING_HALF = 0.5
    private const val MIN_PIXELS = 1
    private const val HALF_OFFSET = 0.5

    data class CropRect(
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int,
    )

    private class KernelAxis(
        val startIndices: IntArray,
        val weights: Array<DoubleArray>,
    )

    /**
     * Picks the largest power-of-two sub-sampling factor that still preserves at least
     * [OVERSAMPLE_FACTOR]x pixels relative to [targetWidth] x [targetHeight], giving
     * Lanczos-3 clean high-frequency information while keeping decoded RAM usage small.
     */
    fun computeSampleSize(
        srcWidth: Int,
        srcHeight: Int,
        targetWidth: Int,
        targetHeight: Int,
    ): Int {
        if (srcWidth <= 0 || srcHeight <= 0 || targetWidth <= 0 || targetHeight <= 0) {
            return MIN_PIXELS
        }
        val minW = targetWidth * OVERSAMPLE_FACTOR
        val minH = targetHeight * OVERSAMPLE_FACTOR
        var sampleSize = MIN_PIXELS
        while ((srcWidth / (sampleSize * POWER_OF_TWO_STEP)) >= minW &&
            (srcHeight / (sampleSize * POWER_OF_TWO_STEP)) >= minH
        ) {
            sampleSize *= POWER_OF_TWO_STEP
        }
        return sampleSize
    }

    /**
     * Computes a center-crop rectangle inside [srcWidth] x [srcHeight] whose aspect ratio
     * matches [targetWidth] : [targetHeight].
     */
    fun computeCenterCropRect(
        srcWidth: Int,
        srcHeight: Int,
        targetWidth: Int,
        targetHeight: Int,
    ): CropRect {
        val safeSrcW = max(srcWidth, MIN_PIXELS)
        val safeSrcH = max(srcHeight, MIN_PIXELS)
        val safeTargetW = max(targetWidth, MIN_PIXELS)
        val safeTargetH = max(targetHeight, MIN_PIXELS)

        val srcAspect = safeSrcW.toDouble() / safeSrcH.toDouble()
        val dstAspect = safeTargetW.toDouble() / safeTargetH.toDouble()
        return if (srcAspect > dstAspect) {
            val cropW = (safeSrcH * dstAspect).roundToInt().coerceIn(MIN_PIXELS, safeSrcW)
            val left = (safeSrcW - cropW) / 2
            CropRect(left = left, top = 0, width = cropW, height = safeSrcH)
        } else if (srcAspect < dstAspect) {
            val cropH = (safeSrcW / dstAspect).roundToInt().coerceIn(MIN_PIXELS, safeSrcH)
            val top = (safeSrcH - cropH) / 2
            CropRect(left = 0, top = top, width = safeSrcW, height = cropH)
        } else {
            CropRect(left = 0, top = 0, width = safeSrcW, height = safeSrcH)
        }
    }

    fun lanczos3(x: Double): Double {
        val ax = abs(x)
        if (ax < ZERO_EPSILON) return 1.0
        if (ax >= LANCZOS_RADIUS) return 0.0
        val piX = PI * ax
        val piXOverA = piX / LANCZOS_RADIUS
        return (LANCZOS_RADIUS * sin(piX) * sin(piXOverA)) / (piX * piX)
    }

    /**
     * Resamples [source] (center-cropped to target aspect ratio) into an exact
     * [targetWidth] x [targetHeight] [Bitmap] using two-pass separable Lanczos-3 convolution.
     */
    fun resampleBitmap(
        source: Bitmap,
        targetWidth: Int,
        targetHeight: Int,
        yieldHook: () -> Unit = {},
    ): Bitmap {
        val dstW = targetWidth.coerceAtLeast(MIN_PIXELS)
        val dstH = targetHeight.coerceAtLeast(MIN_PIXELS)
        val crop = computeCenterCropRect(source.width, source.height, dstW, dstH)

        var temporarySoftwareBitmap: Bitmap? = null
        val readableBitmap = if (source.config != Bitmap.Config.ARGB_8888) {
            source.copy(Bitmap.Config.ARGB_8888, false)?.also {
                temporarySoftwareBitmap = it
            } ?: source
        } else {
            source
        }

        try {
            if (readableBitmap.width == dstW && readableBitmap.height == dstH &&
                crop.width == dstW && crop.height == dstH
            ) {
                val outPixels = IntArray(dstW * dstH)
                readableBitmap.getPixels(outPixels, 0, dstW, 0, 0, dstW, dstH)
                return Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888).apply {
                    setPixels(outPixels, 0, dstW, 0, 0, dstW, dstH)
                }
            }

            val srcPixels = IntArray(crop.width * crop.height)
            readableBitmap.getPixels(
                srcPixels,
                0,
                crop.width,
                crop.left,
                crop.top,
                crop.width,
                crop.height,
            )

            val dstPixels = resampleArgbPixels(
                srcPixels = srcPixels,
                srcWidth = crop.width,
                srcHeight = crop.height,
                dstWidth = dstW,
                dstHeight = dstH,
                onPassComplete = yieldHook,
            )

            return Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888).apply {
                setPixels(dstPixels, 0, dstW, 0, 0, dstW, dstH)
            }
        } finally {
            temporarySoftwareBitmap?.let { temp ->
                if (!temp.isRecycled) temp.recycle()
            }
        }
    }

    /**
     * Pure Kotlin 2-pass separable Lanczos-3 ARGB pixel resampler.
     * Supports both high-ratio downscaling (anti-aliased support expansion) and smooth upscaling.
     */
    internal fun resampleArgbPixels(
        srcPixels: IntArray,
        srcWidth: Int,
        srcHeight: Int,
        dstWidth: Int,
        dstHeight: Int,
        onPassComplete: () -> Unit = {},
    ): IntArray {
        val safeSrcW = max(srcWidth, MIN_PIXELS)
        val safeSrcH = max(srcHeight, MIN_PIXELS)
        val safeDstW = max(dstWidth, MIN_PIXELS)
        val safeDstH = max(dstHeight, MIN_PIXELS)

        if (safeSrcW == safeDstW && safeSrcH == safeDstH) {
            return srcPixels.copyOf()
        }

        val xAxis = buildKernelAxis(srcSize = safeSrcW, dstSize = safeDstW)
        val yAxis = buildKernelAxis(srcSize = safeSrcH, dstSize = safeDstH)

        val midCount = safeDstW * safeSrcH
        val midA = DoubleArray(midCount)
        val midR = DoubleArray(midCount)
        val midG = DoubleArray(midCount)
        val midB = DoubleArray(midCount)

        // Horizontal pass: srcWidth x srcHeight -> dstWidth x srcHeight
        for (y in 0 until safeSrcH) {
            val srcRowOffset = y * safeSrcW
            val midRowOffset = y * safeDstW
            for (dx in 0 until safeDstW) {
                val startX = xAxis.startIndices[dx]
                val weights = xAxis.weights[dx]
                var accA = 0.0
                var accR = 0.0
                var accG = 0.0
                var accB = 0.0
                for (k in weights.indices) {
                    val w = weights[k]
                    val pixel = srcPixels[srcRowOffset + startX + k]
                    val a = ((pixel ushr SHIFT_ALPHA) and BYTE_MASK) / CHANNEL_MAX
                    accA += a * w
                    accR += (((pixel ushr SHIFT_RED) and BYTE_MASK) * a) * w
                    accG += (((pixel ushr SHIFT_GREEN) and BYTE_MASK) * a) * w
                    accB += ((pixel and BYTE_MASK) * a) * w
                }
                val outIdx = midRowOffset + dx
                midA[outIdx] = accA
                midR[outIdx] = accR
                midG[outIdx] = accG
                midB[outIdx] = accB
            }
        }

        onPassComplete()

        // Vertical pass: dstWidth x srcHeight -> dstWidth x dstHeight
        val outPixels = IntArray(safeDstW * safeDstH)
        for (dy in 0 until safeDstH) {
            val startY = yAxis.startIndices[dy]
            val weights = yAxis.weights[dy]
            val dstRowOffset = dy * safeDstW
            for (dx in 0 until safeDstW) {
                var accA = 0.0
                var accR = 0.0
                var accG = 0.0
                var accB = 0.0
                for (k in weights.indices) {
                    val w = weights[k]
                    val midIdx = (startY + k) * safeDstW + dx
                    accA += midA[midIdx] * w
                    accR += midR[midIdx] * w
                    accG += midG[midIdx] * w
                    accB += midB[midIdx] * w
                }
                val alphaClamped = accA.coerceIn(0.0, 1.0)
                val outA = (alphaClamped * CHANNEL_MAX + ROUNDING_HALF).toInt().coerceIn(0, CHANNEL_MAX_INT)
                val invAlpha = if (alphaClamped > ZERO_EPSILON) 1.0 / alphaClamped else 0.0
                val outR = if (outA == 0) 0 else (accR * invAlpha + ROUNDING_HALF).toInt().coerceIn(0, CHANNEL_MAX_INT)
                val outG = if (outA == 0) 0 else (accG * invAlpha + ROUNDING_HALF).toInt().coerceIn(0, CHANNEL_MAX_INT)
                val outB = if (outA == 0) 0 else (accB * invAlpha + ROUNDING_HALF).toInt().coerceIn(0, CHANNEL_MAX_INT)
                outPixels[dstRowOffset + dx] = (outA shl SHIFT_ALPHA) or
                    (outR shl SHIFT_RED) or
                    (outG shl SHIFT_GREEN) or
                    outB
            }
        }
        return outPixels
    }

    private fun buildKernelAxis(srcSize: Int, dstSize: Int): KernelAxis {
        val scale = dstSize.toDouble() / srcSize.toDouble()
        val filterScale = if (scale < 1.0) scale else 1.0
        val support = LANCZOS_RADIUS / filterScale
        val startIndices = IntArray(dstSize)
        val weights = Array(dstSize) { DoubleArray(0) }

        for (dstPos in 0 until dstSize) {
            val center = (dstPos + HALF_OFFSET) / scale - HALF_OFFSET
            val start = max(0, floor(center - support).toInt())
            val end = min(srcSize - 1, ceil(center + support).toInt())
            val count = (end - start + 1).coerceAtLeast(MIN_PIXELS)
            val rowWeights = DoubleArray(count)
            var sum = 0.0
            for (k in 0 until count) {
                val srcPos = start + k
                val w = lanczos3((srcPos - center) * filterScale)
                rowWeights[k] = w
                sum += w
            }
            if (abs(sum) > ZERO_EPSILON) {
                for (k in 0 until count) {
                    rowWeights[k] /= sum
                }
            } else {
                rowWeights[0] = 1.0
            }
            startIndices[dstPos] = start
            weights[dstPos] = rowWeights
        }
        return KernelAxis(startIndices = startIndices, weights = weights)
    }
}

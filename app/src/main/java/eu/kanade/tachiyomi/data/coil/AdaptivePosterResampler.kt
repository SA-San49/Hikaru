package eu.kanade.tachiyomi.data.coil

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure-Kotlin row-streaming poster resampler:
 * - Downscaling uses a strictly non-negative smooth cubic B-spline (B=1, C=0) filter,
 *   eliminating Lanczos negative-lobe ringing, oversharpening halos, and high-frequency crowding/moire.
 * - Upscaling uses gentle Mitchell-Netravali (B=0.5, C=0.25) cubic reconstruction.
 */
object AdaptivePosterResampler {

    private const val CUBIC_RADIUS = 2.0
    private const val MITCHELL_B = 0.5
    private const val MITCHELL_C = 0.25
    private const val ONE_SIXTH = 1.0 / 6.0
    private const val HALF_OFFSET = 0.5
    private const val ZERO_EPSILON = 1e-9
    private const val FLOAT_ZERO_EPSILON = 1e-6f
    private const val CHANNEL_MAX_FLOAT = 255f
    private const val CHANNEL_MAX_INT = 255
    private const val ROUNDING_HALF_FLOAT = 0.5f
    private const val SHIFT_ALPHA = 24
    private const val SHIFT_RED = 16
    private const val SHIFT_GREEN = 8
    private const val BYTE_MASK = 0xFF
    private const val CHANNELS_PER_PIXEL = 4
    private const val CHANNEL_ALPHA_OFFSET = 0
    private const val CHANNEL_RED_OFFSET = 1
    private const val CHANNEL_GREEN_OFFSET = 2
    private const val CHANNEL_BLUE_OFFSET = 3
    private const val OVERSAMPLE_FACTOR = 4
    private const val MAX_FULL_DECODE_EDGE = 2048
    private const val IMAGE_MIME_JPEG = "image/jpeg"
    private const val MIN_PIXELS = 1
    private const val HIGH_RES_EDGE_THRESHOLD = 720
    private const val WEBP_QUALITY_STANDARD = 90
    private const val WEBP_QUALITY_HIGH_RES = 94
    private const val INITIAL_OUTPUT_BUFFER_BYTES = 24 * 1024
    private const val IMAGE_MIME_WEBP = "image/webp"
    private const val IMAGE_MIME_PNG = "image/png"

    private const val ONE = 1.0
    private const val TWO = 2.0
    private const val THREE = 3.0
    private const val FOUR = 4.0
    private const val FIVE = 5.0
    private const val SIX = 6.0
    private const val EIGHT = 8.0
    private const val NINE = 9.0
    private const val TEN = 10.0
    private const val TWELVE = 12.0
    private const val EIGHTEEN = 18.0

    data class CropRect(
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int,
    )

    internal class KernelAxis(
        val startIndices: IntArray,
        val weights: Array<FloatArray>,
    )

    fun processedMimeType(): String = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        IMAGE_MIME_WEBP
    } else {
        IMAGE_MIME_PNG
    }

    /**
     * Scales down [targetWidth] x [targetHeight] proportionally if either dimension exceeds
     * [maxLongEdgePx], preserving exact aspect ratio.
     */
    fun clampDimensions(
        targetWidth: Int,
        targetHeight: Int,
        maxLongEdgePx: Int,
    ): Pair<Int, Int> {
        val safeW = targetWidth.coerceAtLeast(MIN_PIXELS)
        val safeH = targetHeight.coerceAtLeast(MIN_PIXELS)
        val safeMax = maxLongEdgePx.coerceAtLeast(MIN_PIXELS)
        val longest = max(safeW, safeH)
        if (longest <= safeMax) return safeW to safeH
        val scale = safeMax.toDouble() / longest.toDouble()
        val clampedW = (safeW * scale).roundToInt().coerceAtLeast(MIN_PIXELS)
        val clampedH = (safeH * scale).roundToInt().coerceAtLeast(MIN_PIXELS)
        return clampedW to clampedH
    }

    /**
     * Computes a power-of-two BitmapFactory.Options.inSampleSize that keeps at least 4x
     * oversampling above [targetWidth] x [targetHeight] so normal posters decode cleanly without
     * nearest-neighbor pre-subsampling aliasing.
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
        val minRequiredWidth = targetWidth * OVERSAMPLE_FACTOR
        val minRequiredHeight = targetHeight * OVERSAMPLE_FACTOR
        var sampleSize = MIN_PIXELS
        while ((srcWidth / (sampleSize * 2)) >= minRequiredWidth &&
            (srcHeight / (sampleSize * 2)) >= minRequiredHeight
        ) {
            sampleSize *= 2
        }
        return sampleSize
    }

    /**
     * Computes a centered crop rectangle inside [srcWidth] x [srcHeight] matching
     * [targetWidth] / [targetHeight] aspect ratio (identical to ContentScale.Crop).
     */
    fun computeCenterCropRect(
        srcWidth: Int,
        srcHeight: Int,
        targetWidth: Int,
        targetHeight: Int,
    ): CropRect {
        val safeSrcW = max(srcWidth, MIN_PIXELS)
        val safeSrcH = max(srcHeight, MIN_PIXELS)
        val safeDstW = max(targetWidth, MIN_PIXELS)
        val safeDstH = max(targetHeight, MIN_PIXELS)

        val srcAspect = safeSrcW.toDouble() / safeSrcH.toDouble()
        val dstAspect = safeDstW.toDouble() / safeDstH.toDouble()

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

    fun gentleMitchellCubic(x: Double): Double {
        val ax = abs(x)
        if (ax >= CUBIC_RADIUS) return 0.0
        val b = MITCHELL_B
        val c = MITCHELL_C
        val ax2 = ax * ax
        val ax3 = ax2 * ax
        return if (ax < ONE) {
            ((TWELVE - NINE * b - SIX * c) * ax3 +
                (-EIGHTEEN + TWELVE * b + SIX * c) * ax2 +
                (SIX - TWO * b)) * ONE_SIXTH
        } else {
            ((-b - SIX * c) * ax3 +
                (SIX * b + TEN * THREE * c) * ax2 +
                (-TWELVE * b - EIGHT * SIX * c) * ax +
                (EIGHT * b + FOUR * SIX * c)) * ONE_SIXTH
        }
    }

    /**
     * Decodes [rawBytes], resamples to exact [targetWidth] x [targetHeight],
     * and encodes to high-quality WebP/PNG bytes. Returns null if bytes cannot be decoded.
     */
    private fun decodeForResampling(
        rawBytes: ByteArray,
        targetWidth: Int,
        targetHeight: Int,
    ): Bitmap? {
        val boundsOpts = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, boundsOpts)
        val srcW = boundsOpts.outWidth
        val srcH = boundsOpts.outHeight
        if (srcW <= 0 || srcH <= 0) return null
        val isJpeg = boundsOpts.outMimeType.equals(IMAGE_MIME_JPEG, ignoreCase = true)
        val sampleSize = if (!isJpeg && max(srcW, srcH) <= MAX_FULL_DECODE_EDGE) {
            MIN_PIXELS
        } else {
            computeSampleSize(
                srcWidth = srcW,
                srcHeight = srcH,
                targetWidth = targetWidth,
                targetHeight = targetHeight,
            )
        }
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = false
        }
        return BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOpts)
    }

    /**
     * Fast stepped 2x hardware-filtered downscaler for standard (non-adaptive) card display.
     * Prevents high-res covers (e.g. AniList extraLarge) from cramming 2x-8x pixels onto
     * small schedule cards while preserving natural aspect-matched sharpness.
     */
    fun fitRawBytesToCardBitmap(
        rawBytes: ByteArray,
        targetWidth: Int,
        targetHeight: Int,
    ): Bitmap? {
        val decoded = decodeForResampling(
            rawBytes = rawBytes,
            targetWidth = targetWidth,
            targetHeight = targetHeight,
        ) ?: return null
        val dstW = targetWidth.coerceAtLeast(MIN_PIXELS)
        val dstH = targetHeight.coerceAtLeast(MIN_PIXELS)
        val crop = computeCenterCropRect(decoded.width, decoded.height, dstW, dstH)
        val isFullFrame = crop.width == decoded.width && crop.height == decoded.height
        var current: Bitmap = if (isFullFrame) {
            decoded
        } else {
            Bitmap.createBitmap(decoded, crop.left, crop.top, crop.width, crop.height).also {
                if (it !== decoded && !decoded.isRecycled) decoded.recycle()
            }
        }
        if (current.width <= dstW && current.height <= dstH) {
            return current
        }
        while (current.width / 2 > dstW && current.height / 2 > dstH) {
            val nextW = (current.width / 2).coerceAtLeast(dstW)
            val nextH = (current.height / 2).coerceAtLeast(dstH)
            val stepped = Bitmap.createScaledBitmap(current, nextW, nextH, true)
            if (stepped !== current && !current.isRecycled) {
                current.recycle()
            }
            current = stepped
        }
        if (current.width != dstW || current.height != dstH) {
            val finalBitmap = Bitmap.createScaledBitmap(current, dstW, dstH, true)
            if (finalBitmap !== current && !current.isRecycled) {
                current.recycle()
            }
            current = finalBitmap
        }
        return current
    }

    fun resampleBytesToBitmap(
        rawBytes: ByteArray,
        targetWidth: Int,
        targetHeight: Int,
        yieldHook: () -> Unit = {},
    ): Bitmap? {
        val decoded = decodeForResampling(
            rawBytes = rawBytes,
            targetWidth = targetWidth,
            targetHeight = targetHeight,
        ) ?: return null
        return try {
            resampleBitmap(
                source = decoded,
                targetWidth = targetWidth,
                targetHeight = targetHeight,
                yieldHook = yieldHook,
            )
        } finally {
            if (!decoded.isRecycled) decoded.recycle()
        }
    }

    fun resampleBytesToCompressedBytes(
        rawBytes: ByteArray,
        targetWidth: Int,
        targetHeight: Int,
        yieldHook: () -> Unit = {},
    ): ByteArray? {
        val resampled = resampleBytesToBitmap(
            rawBytes = rawBytes,
            targetWidth = targetWidth,
            targetHeight = targetHeight,
            yieldHook = yieldHook,
        ) ?: return null
        return try {
            encodeCompressedBitmap(resampled, max(targetWidth, targetHeight))
        } finally {
            if (!resampled.isRecycled) resampled.recycle()
        }
    }

    internal fun encodeCompressedBitmap(bitmap: Bitmap, longestEdgePx: Int): ByteArray? {
        val quality = if (longestEdgePx >= HIGH_RES_EDGE_THRESHOLD) {
            WEBP_QUALITY_HIGH_RES
        } else {
            WEBP_QUALITY_STANDARD
        }
        val out = ByteArrayOutputStream(INITIAL_OUTPUT_BUFFER_BYTES)
        val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            Bitmap.CompressFormat.PNG
        }
        val ok = bitmap.compress(format, quality, out)
        return if (ok) out.toByteArray() else null
    }

    /**
     * Resamples [source] (center-cropped to target aspect ratio) into an exact
     * [targetWidth] x [targetHeight] [Bitmap].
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
            val matchesExactSize = readableBitmap.width == dstW &&
                readableBitmap.height == dstH &&
                crop.width == dstW &&
                crop.height == dstH
            if (matchesExactSize) {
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
            onPassComplete()
            return srcPixels.copyOf()
        }

        val xAxis = buildKernelAxis(srcSize = safeSrcW, dstSize = safeDstW)
        val yAxis = buildKernelAxis(srcSize = safeSrcH, dstSize = safeDstH)
        val outPixels = IntArray(safeDstW * safeDstH)
        var maxSpan = MIN_PIXELS
        for (dy in 0 until safeDstH) {
            val span = yAxis.weights[dy].size
            if (span > maxSpan) maxSpan = span
        }
        val ringRows = arrayOfNulls<FloatArray>(maxSpan)
        val ringSrcY = IntArray(maxSpan) { -1 }
        val halfwayRow = safeDstH / 2

        for (dy in 0 until safeDstH) {
            val startY = yAxis.startIndices[dy]
            val yWeights = yAxis.weights[dy]
            val endY = startY + yWeights.size - 1

            for (sy in startY..endY) {
                val slot = sy % maxSpan
                if (ringSrcY[slot] != sy || ringRows[slot] == null) {
                    ringRows[slot] = resampleHorizontalRow(
                        srcPixels = srcPixels,
                        srcRowOffset = sy * safeSrcW,
                        dstWidth = safeDstW,
                        xAxis = xAxis,
                    )
                    ringSrcY[slot] = sy
                }
            }

            val dstRowOffset = dy * safeDstW
            for (dx in 0 until safeDstW) {
                val baseIdx = dx * CHANNELS_PER_PIXEL
                var accA = 0f
                var accR = 0f
                var accG = 0f
                var accB = 0f
                for (k in yWeights.indices) {
                    val w = yWeights[k]
                    val sy = startY + k
                    val row = ringRows[sy % maxSpan] ?: continue
                    accA += row[baseIdx + CHANNEL_ALPHA_OFFSET] * w
                    accR += row[baseIdx + CHANNEL_RED_OFFSET] * w
                    accG += row[baseIdx + CHANNEL_GREEN_OFFSET] * w
                    accB += row[baseIdx + CHANNEL_BLUE_OFFSET] * w
                }
                outPixels[dstRowOffset + dx] = packPremultipliedArgb(accA, accR, accG, accB)
            }

            if (dy == halfwayRow) {
                onPassComplete()
            }
        }
        return outPixels
    }

    private fun resampleHorizontalRow(
        srcPixels: IntArray,
        srcRowOffset: Int,
        dstWidth: Int,
        xAxis: KernelAxis,
    ): FloatArray {
        val row = FloatArray(dstWidth * CHANNELS_PER_PIXEL)
        for (dx in 0 until dstWidth) {
            val startX = xAxis.startIndices[dx]
            val xWeights = xAxis.weights[dx]
            var accA = 0f
            var accR = 0f
            var accG = 0f
            var accB = 0f
            for (k in xWeights.indices) {
                val w = xWeights[k]
                val pixel = srcPixels[srcRowOffset + startX + k]
                val a = ((pixel ushr SHIFT_ALPHA) and BYTE_MASK) / CHANNEL_MAX_FLOAT
                val aw = a * w
                accA += aw
                accR += ((pixel ushr SHIFT_RED) and BYTE_MASK) * aw
                accG += ((pixel ushr SHIFT_GREEN) and BYTE_MASK) * aw
                accB += (pixel and BYTE_MASK) * aw
            }
            val baseIdx = dx * CHANNELS_PER_PIXEL
            row[baseIdx + CHANNEL_ALPHA_OFFSET] = accA
            row[baseIdx + CHANNEL_RED_OFFSET] = accR
            row[baseIdx + CHANNEL_GREEN_OFFSET] = accG
            row[baseIdx + CHANNEL_BLUE_OFFSET] = accB
        }
        return row
    }

    private fun packPremultipliedArgb(
        accA: Float,
        accR: Float,
        accG: Float,
        accB: Float,
    ): Int {
        val alphaClamped = accA.coerceIn(0f, 1f)
        val outA = (alphaClamped * CHANNEL_MAX_FLOAT + ROUNDING_HALF_FLOAT)
            .toInt()
            .coerceIn(0, CHANNEL_MAX_INT)
        if (outA == 0) return 0
        val invAlpha = if (alphaClamped > FLOAT_ZERO_EPSILON) 1f / alphaClamped else 0f
        val outR = (accR * invAlpha + ROUNDING_HALF_FLOAT).toInt().coerceIn(0, CHANNEL_MAX_INT)
        val outG = (accG * invAlpha + ROUNDING_HALF_FLOAT).toInt().coerceIn(0, CHANNEL_MAX_INT)
        val outB = (accB * invAlpha + ROUNDING_HALF_FLOAT).toInt().coerceIn(0, CHANNEL_MAX_INT)
        return (outA shl SHIFT_ALPHA) or
            (outR shl SHIFT_RED) or
            (outG shl SHIFT_GREEN) or
            outB
    }

    internal fun buildKernelAxis(srcSize: Int, dstSize: Int): KernelAxis {
        val scale = dstSize.toDouble() / srcSize.toDouble()
        return if (scale < ONE) {
            buildAreaDownscaleAxis(srcSize = srcSize, dstSize = dstSize, scale = scale)
        } else {
            buildCubicUpscaleAxis(srcSize = srcSize, dstSize = dstSize, scale = scale)
        }
    }

    /**
     * Exact continuous box-coverage area integration for downscaling.
     * Every weight is >= 0, preventing ringing halos, over-sharpening, and diagonal wave moire.
     */
    private fun buildAreaDownscaleAxis(
        srcSize: Int,
        dstSize: Int,
        scale: Double,
    ): KernelAxis {
        val startIndices = IntArray(dstSize)
        val weights = Array(dstSize) { FloatArray(0) }
        val supportRadius = CUBIC_RADIUS / scale
        for (dstPos in 0 until dstSize) {
            val center = (dstPos + HALF_OFFSET) / scale - HALF_OFFSET
            val start = max(0, floor(center - supportRadius).toInt())
            val end = min(srcSize - 1, ceil(center + supportRadius).toInt())
            val count = (end - start + 1).coerceAtLeast(MIN_PIXELS)
            val rowWeights = FloatArray(count)
            var sum = 0.0
            for (k in 0 until count) {
                val srcPos = start + k
                val w = cubicBSpline((srcPos - center) * scale)
                rowWeights[k] = w.toFloat()
                sum += w
            }
            normalizeWeights(rowWeights, sum)
            startIndices[dstPos] = start
            weights[dstPos] = rowWeights
        }
        return KernelAxis(startIndices = startIndices, weights = weights)
    }

    private fun cubicBSpline(x: Double): Double {
        val ax = abs(x)
        if (ax >= CUBIC_RADIUS) return 0.0
        return if (ax < ONE) {
            val ax2 = ax * ax
            val ax3 = ax2 * ax
            (FOUR - SIX * ax2 + THREE * ax3) * ONE_SIXTH
        } else {
            val rem = TWO - ax
            (rem * rem * rem) * ONE_SIXTH
        }
    }

    private fun buildCubicUpscaleAxis(
        srcSize: Int,
        dstSize: Int,
        scale: Double,
    ): KernelAxis {
        val startIndices = IntArray(dstSize)
        val weights = Array(dstSize) { FloatArray(0) }

        for (dstPos in 0 until dstSize) {
            val center = (dstPos + HALF_OFFSET) / scale - HALF_OFFSET
            val start = max(0, floor(center - CUBIC_RADIUS).toInt())
            val end = min(srcSize - 1, ceil(center + CUBIC_RADIUS).toInt())
            val count = (end - start + 1).coerceAtLeast(MIN_PIXELS)
            val rowWeights = FloatArray(count)
            var sum = 0.0
            for (k in 0 until count) {
                val srcPos = start + k
                val w = gentleMitchellCubic(srcPos - center)
                rowWeights[k] = w.toFloat()
                sum += w
            }
            normalizeWeights(rowWeights, sum)
            startIndices[dstPos] = start
            weights[dstPos] = rowWeights
        }
        return KernelAxis(startIndices = startIndices, weights = weights)
    }

    private fun normalizeWeights(rowWeights: FloatArray, sum: Double) {
        if (abs(sum) > ZERO_EPSILON) {
            val invSum = (ONE / sum).toFloat()
            for (k in rowWeights.indices) {
                rowWeights[k] *= invSum
            }
        } else if (rowWeights.isNotEmpty()) {
            rowWeights[0] = 1f
        }
    }
}

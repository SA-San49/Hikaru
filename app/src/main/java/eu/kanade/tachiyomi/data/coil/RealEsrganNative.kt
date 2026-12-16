package eu.kanade.tachiyomi.data.coil

import android.content.Context
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat

/**
 * JNI bridge and runtime verification tracker for Real-ESRGAN AnimeVideo v3 running on
 * NCNN Vulkan GPU compute.
 */
object RealEsrganNative {

    data class AiRunTelemetry(
        val usedGpuAi: Boolean = false,
        val engineName: String = "",
        val scale: Int = 0,
        val srcWidth: Int = 0,
        val srcHeight: Int = 0,
        val outWidth: Int = 0,
        val outHeight: Int = 0,
        val durationMs: Long = 0L,
        val fallbackReason: String? = null,
    ) {
        fun formatSummary(): String {
            return if (usedGpuAi) {
                "Vulkan GPU AI (${scale}x) • ${srcWidth}x$srcHeight → ${outWidth}x$outHeight in ${durationMs} ms"
            } else if (!fallbackReason.isNullOrBlank()) {
                "CPU Fallback (${scale}x) • $fallbackReason"
            } else {
                "No AI upscale executed yet"
            }
        }
    }

    data class SelfTestResult(
        val passed: Boolean,
        val gpuAvailable: Boolean,
        val gpuName: String,
        val durationMs: Long,
        val message: String,
    )

    private const val LIB_NAME = "hikaru_realesrgan"
    private const val SCALE_2X = 2
    private const val SCALE_4X = 4
    private const val LOW_END_GPU_SCORE_THRESHOLD = 30
    private const val SELF_TEST_SIZE_PX = 32
    private const val SELF_TEST_SCALE = 4
    private const val DARK_PIXEL_STEP = 4
    private const val CENTER_BAND_MIN = 8
    private const val CENTER_BAND_MAX = 24
    private const val PIXEL_DIFF_THRESHOLD = 4
    private const val DARK_R = 24
    private const val DARK_G = 24
    private const val DARK_B = 32
    private const val LIGHT_R = 220
    private const val LIGHT_G = 232
    private const val LIGHT_B = 248

    private val initLock = Any()

    @Volatile
    private var libraryLoaded: Boolean = tryLoadLibrary()

    @Volatile
    private var initialized: Boolean = false

    @Volatile
    private var vulkanReady: Boolean = false

    @Volatile
    private var gpuRoughScore: Int = 0

    @Volatile
    private var gpuName: String = ""

    @Volatile
    private var lastError: String = ""

    @Volatile
    private var warmedUp: Boolean = false

    private val _telemetry = MutableStateFlow(AiRunTelemetry())
    val telemetry: StateFlow<AiRunTelemetry> = _telemetry.asStateFlow()

    private fun tryLoadLibrary(): Boolean {
        return try {
            System.loadLibrary(LIB_NAME)
            true
        } catch (err: UnsatisfiedLinkError) {
            lastError = err.message ?: "Failed to load lib$LIB_NAME.so"
            logcat(LogPriority.WARN, err) { "Failed to load native Real-ESRGAN library" }
            false
        }
    }

    fun initialize(context: Context): Boolean {
        if (!libraryLoaded) return false
        if (initialized) return vulkanReady
        synchronized(initLock) {
            if (initialized) return vulkanReady
            val appContext = context.applicationContext
            val ok = try {
                nativeInit(appContext.assets, appContext.cacheDir.absolutePath)
            } catch (err: UnsatisfiedLinkError) {
                lastError = err.message ?: "Real-ESRGAN nativeInit UnsatisfiedLinkError"
                logcat(LogPriority.WARN, err) { "Real-ESRGAN nativeInit failed" }
                false
            }
            vulkanReady = ok && nativeIsVulkanAvailable()
            if (vulkanReady) {
                gpuRoughScore = nativeGetGpuRoughScore()
                gpuName = nativeGetGpuName()
                lastError = ""
            } else {
                val nativeErr = runCatching { nativeGetLastError() }.getOrDefault("")
                if (nativeErr.isNotBlank()) {
                    lastError = nativeErr
                }
            }
            initialized = true
            return vulkanReady
        }
    }

    fun warmup(context: Context) {
        if (!initialize(context) || warmedUp) return
        synchronized(initLock) {
            if (!vulkanReady || warmedUp) return
            warmedUp = try {
                nativeWarmup()
            } catch (ignored: UnsatisfiedLinkError) {
                false
            }
        }
    }

    fun isVulkanAvailable(): Boolean = libraryLoaded && vulkanReady

    fun getGpuRoughScore(): Int = gpuRoughScore

    fun getGpuName(): String = gpuName

    fun getLastError(): String = lastError.ifBlank {
        runCatching { if (libraryLoaded) nativeGetLastError() else "" }.getOrDefault("")
    }

    fun isLowEndGpu(): Boolean = !vulkanReady || gpuRoughScore < LOW_END_GPU_SCORE_THRESHOLD

    fun recordRunTelemetry(run: AiRunTelemetry) {
        _telemetry.value = run
    }

    fun upscaleBitmap(
        source: Bitmap,
        scale: Int,
    ): Bitmap? {
        if (!libraryLoaded || !vulkanReady) {
            if (lastError.isBlank()) {
                lastError = if (!libraryLoaded) "Native library unavailable" else "Vulkan GPU not initialized"
            }
            return null
        }
        if (scale != SCALE_2X && scale != SCALE_4X) {
            lastError = "Unsupported AI scale: $scale"
            return null
        }

        var softwareInput: Bitmap? = null
        val readableInput = if (source.config != Bitmap.Config.ARGB_8888) {
            source.copy(Bitmap.Config.ARGB_8888, false)?.also { softwareInput = it } ?: return null
        } else {
            source
        }

        val outWidth = readableInput.width * scale
        val outHeight = readableInput.height * scale
        if (outWidth <= 0 || outHeight <= 0) {
            softwareInput?.recycle()
            return null
        }

        val output = try {
            Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888)
        } catch (ignored: OutOfMemoryError) {
            lastError = "Out of memory allocating ${outWidth}x$outHeight bitmap"
            softwareInput?.recycle()
            return null
        }

        return try {
            val ok = nativeUpscaleBitmap(readableInput, output, scale)
            if (ok) {
                lastError = ""
                output
            } else {
                val nativeErr = runCatching { nativeGetLastError() }.getOrDefault("")
                lastError = nativeErr.ifBlank { "nativeUpscaleBitmap returned false" }
                output.recycle()
                null
            }
        } catch (err: UnsatisfiedLinkError) {
            lastError = err.message ?: "nativeUpscaleBitmap UnsatisfiedLinkError"
            output.recycle()
            null
        } finally {
            softwareInput?.let { temp ->
                if (!temp.isRecycled) temp.recycle()
            }
        }
    }

    /**
     * Executes a synthetic Real-ESRGAN 4x GPU inference pass and validates output dimensions and
     * pixel reconstruction so the user can verify hardware Vulkan AI vs fallback directly in-app.
     */
    fun runSelfTest(context: Context): SelfTestResult {
        val ready = initialize(context)
        val gpuLabel = gpuName.ifBlank { "Vulkan GPU" }
        if (!ready) {
            val reason = getLastError().ifBlank { "Vulkan GPU unavailable" }
            return SelfTestResult(
                passed = false,
                gpuAvailable = false,
                gpuName = gpuLabel,
                durationMs = 0L,
                message = "CPU Fallback Only • $reason",
            )
        }

        val testInput = Bitmap.createBitmap(SELF_TEST_SIZE_PX, SELF_TEST_SIZE_PX, Bitmap.Config.ARGB_8888)
        for (y in 0 until SELF_TEST_SIZE_PX) {
            for (x in 0 until SELF_TEST_SIZE_PX) {
                val isStripe = ((x + y) % DARK_PIXEL_STEP) == 0 ||
                    (x in CENTER_BAND_MIN until CENTER_BAND_MAX && y == CENTER_BAND_MIN)
                val color = if (isStripe) Color.rgb(DARK_R, DARK_G, DARK_B) else Color.rgb(LIGHT_R, LIGHT_G, LIGHT_B)
                testInput.setPixel(x, y, color)
            }
        }

        val startMs = SystemClock.elapsedRealtime()
        val output = upscaleBitmap(testInput, SELF_TEST_SCALE)
        val elapsedMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)
        testInput.recycle()

        if (output == null) {
            val reason = getLastError().ifBlank { "Inference returned null" }
            return SelfTestResult(
                passed = false,
                gpuAvailable = true,
                gpuName = gpuLabel,
                durationMs = elapsedMs,
                message = "GPU AI Failed ($reason)",
            )
        }

        val expectedEdge = SELF_TEST_SIZE_PX * SELF_TEST_SCALE
        val validDims = output.width == expectedEdge && output.height == expectedEdge
        var nonUniformPixels = false
        if (validDims) {
            val sampleA = output.getPixel(0, 0)
            val sampleB = output.getPixel(2, 0)
            val dr = kotlin.math.abs(Color.red(sampleA) - Color.red(sampleB))
            val dg = kotlin.math.abs(Color.green(sampleA) - Color.green(sampleB))
            val db = kotlin.math.abs(Color.blue(sampleA) - Color.blue(sampleB))
            nonUniformPixels = (dr + dg + db) > PIXEL_DIFF_THRESHOLD
        }
        output.recycle()

        return if (validDims && nonUniformPixels) {
            val msg = "Verified GPU AI Active • $gpuLabel • " +
                "${SELF_TEST_SIZE_PX}x$SELF_TEST_SIZE_PX → ${expectedEdge}x$expectedEdge (4x) in ${elapsedMs} ms"
            SelfTestResult(
                passed = true,
                gpuAvailable = true,
                gpuName = gpuLabel,
                durationMs = elapsedMs,
                message = msg,
            )
        } else {
            SelfTestResult(
                passed = false,
                gpuAvailable = true,
                gpuName = gpuLabel,
                durationMs = elapsedMs,
                message = "GPU returned invalid/blank output (${output.width}x${output.height})",
            )
        }
    }

    private external fun nativeInit(assetManager: AssetManager, cacheDirPath: String): Boolean

    private external fun nativeIsVulkanAvailable(): Boolean

    private external fun nativeGetGpuRoughScore(): Int

    private external fun nativeGetGpuName(): String

    private external fun nativeGetLastError(): String

    private external fun nativeWarmup(): Boolean

    private external fun nativeUpscaleBitmap(srcBitmap: Bitmap, dstBitmap: Bitmap, scale: Int): Boolean
}

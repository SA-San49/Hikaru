package eu.kanade.tachiyomi.data.coil

import android.content.Context
import android.content.res.AssetManager
import android.graphics.Bitmap
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat

/**
 * JNI bridge for Real-ESRGAN AnimeVideo v3 running on NCNN Vulkan GPU compute.
 */
object RealEsrganNative {

    private const val LIB_NAME = "hikaru_realesrgan"
    private const val SCALE_2X = 2
    private const val SCALE_4X = 4
    private const val LOW_END_GPU_SCORE_THRESHOLD = 30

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
    private var warmedUp: Boolean = false

    private fun tryLoadLibrary(): Boolean {
        return try {
            System.loadLibrary(LIB_NAME)
            true
        } catch (err: UnsatisfiedLinkError) {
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
                logcat(LogPriority.WARN, err) { "Real-ESRGAN nativeInit failed" }
                false
            }
            vulkanReady = ok && nativeIsVulkanAvailable()
            if (vulkanReady) {
                gpuRoughScore = nativeGetGpuRoughScore()
                gpuName = nativeGetGpuName()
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

    fun isLowEndGpu(): Boolean = !vulkanReady || gpuRoughScore < LOW_END_GPU_SCORE_THRESHOLD

    fun upscaleBitmap(
        source: Bitmap,
        scale: Int,
    ): Bitmap? {
        if (!libraryLoaded || !vulkanReady) return null
        if (scale != SCALE_2X && scale != SCALE_4X) return null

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
            softwareInput?.recycle()
            return null
        }

        return try {
            val ok = nativeUpscaleBitmap(readableInput, output, scale)
            if (ok) {
                output
            } else {
                output.recycle()
                null
            }
        } catch (ignored: UnsatisfiedLinkError) {
            output.recycle()
            null
        } finally {
            softwareInput?.let { temp ->
                if (!temp.isRecycled) temp.recycle()
            }
        }
    }

    private external fun nativeInit(assetManager: AssetManager, cacheDirPath: String): Boolean

    private external fun nativeIsVulkanAvailable(): Boolean

    private external fun nativeGetGpuRoughScore(): Int

    private external fun nativeGetGpuName(): String

    private external fun nativeWarmup(): Boolean

    private external fun nativeUpscaleBitmap(srcBitmap: Bitmap, dstBitmap: Bitmap, scale: Int): Boolean
}

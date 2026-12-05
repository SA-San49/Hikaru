package eu.kanade.tachiyomi.data.coil

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Looper
import android.os.MessageQueue
import android.os.Process
import coil3.ImageLoader
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.disk.DiskCache
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.memory.MemoryCache
import coil3.request.Options
import eu.kanade.tachiyomi.network.await
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.Request
import okio.Buffer
import okio.FileSystem
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/**
 * Fetches schedule posters targeted to their on-screen pixel dimensions, resamples them with
 * [AdaptivePosterResampler] on a low-priority helper thread (waiting briefly for main-thread
 * idle windows so UI scrolling stays smooth), caches the processed poster in Coil's disk & memory
 * caches, and removes the bloated raw source entry from cache.
 */
class AdaptivePosterFetcher(
    private val data: AdaptivePosterRequest,
    private val options: Options,
    private val imageLoader: ImageLoader,
    private val callFactoryLazy: Lazy<Call.Factory>,
    private val helperDispatcher: CoroutineDispatcher,
    private val resampleSemaphore: Semaphore,
    private val inFlight: ConcurrentHashMap<String, CompletableDeferred<Boolean>>,
) : Fetcher {

    private val processedKey = data.processedCacheKey()

    override suspend fun fetch(): FetchResult {
        // 1. Reuse already-processed poster from Coil DiskCache whenever available.
        readProcessedDiskSnapshot()?.let { snapshot ->
            return SourceFetchResult(
                source = snapshot.toImageSource(processedKey),
                mimeType = processedMimeType(),
                dataSource = DataSource.DISK,
            )
        }

        // 2. Deduplicate concurrent requests for the same URL + exact pixel box.
        val created = CompletableDeferred<Boolean>()
        val existing = inFlight.putIfAbsent(processedKey, created)
        if (existing != null) {
            val completed = existing.await()
            if (completed) {
                readProcessedDiskSnapshot()?.let { snapshot ->
                    return SourceFetchResult(
                        source = snapshot.toImageSource(processedKey),
                        mimeType = processedMimeType(),
                        dataSource = DataSource.DISK,
                    )
                }
            }
        }

        try {
            val result = fetchAndProcess()
            if (existing == null) {
                created.complete(true)
            }
            return result
        } catch (e: CancellationException) {
            if (existing == null) {
                created.complete(false)
            }
            throw e
        } catch (e: Exception) {
            if (existing == null) {
                created.complete(false)
            }
            throw e
        } finally {
            if (existing == null) {
                inFlight.remove(processedKey, created)
            }
        }
    }

    private suspend fun fetchAndProcess(): FetchResult {
        val rawResult = loadRawSourceBytes()
        val rawBytes = rawResult.bytes

        // Coordinate with main thread idle briefly, then perform CPU Lanczos work on helper thread.
        awaitMainThreadIdleBriefly()

        val processedBytes = resampleSemaphore.withPermit {
            withContext(helperDispatcher) {
                currentCoroutineContext().ensureActive()
                resampleToCompressedBytes(rawBytes)
            }
        }

        if (processedBytes == null) {
            // Non-raster or un-decodable payload: serve raw bytes directly without failing the load.
            return SourceFetchResult(
                source = ImageSource(
                    source = Buffer().write(rawBytes),
                    fileSystem = FileSystem.SYSTEM,
                ),
                mimeType = IMAGE_MIME_WILDCARD,
                dataSource = rawResult.dataSource,
            )
        }

        // Persist the new exact-resolution poster into DiskCache and remove raw source from cache.
        val cachedSnapshot = if (options.diskCachePolicy.writeEnabled) {
            writeProcessedSnapshot(processedBytes)?.also {
                removeSourcePosterFromCaches()
            }
        } else {
            removeSourcePosterFromCaches()
            null
        }

        return if (cachedSnapshot != null) {
            SourceFetchResult(
                source = cachedSnapshot.toImageSource(processedKey),
                mimeType = processedMimeType(),
                dataSource = rawResult.dataSource,
            )
        } else {
            SourceFetchResult(
                source = ImageSource(
                    source = Buffer().write(processedBytes),
                    fileSystem = FileSystem.SYSTEM,
                ),
                mimeType = processedMimeType(),
                dataSource = rawResult.dataSource,
            )
        }
    }

    private suspend fun loadRawSourceBytes(): RawBytesPayload {
        // Check if raw URL already exists in Coil DiskCache from before adaptive mode was used.
        if (options.diskCachePolicy.readEnabled) {
            imageLoader.diskCache?.openSnapshot(data.url)?.use { rawSnapshot ->
                val bytes = imageLoader.diskCache?.fileSystem?.read(rawSnapshot.data) {
                    readByteArray()
                }
                if (bytes != null && bytes.isNotEmpty()) {
                    return RawBytesPayload(bytes = bytes, dataSource = DataSource.DISK)
                }
            }
        }

        val request = buildOkHttpRequest()
        val response = callFactoryLazy.value.newCall(request).await()
        if (!response.isSuccessful && response.code != HTTP_NOT_MODIFIED) {
            response.close()
            throw IOException("HTTP ${response.code}: ${response.message}")
        }
        val body = response.body
        val bytes = body.use { it.bytes() }
        val origin = if (response.cacheResponse != null) DataSource.DISK else DataSource.NETWORK
        return RawBytesPayload(bytes = bytes, dataSource = origin)
    }

    private fun buildOkHttpRequest(): Request {
        val builder = Request.Builder().url(data.url)
        if (!options.networkCachePolicy.readEnabled) {
            builder.cacheControl(CacheControl.FORCE_CACHE)
        } else {
            builder.cacheControl(CACHE_CONTROL_NO_STORE)
        }
        return builder.build()
    }

    private fun resampleToCompressedBytes(rawBytes: ByteArray): ByteArray? {
        val boundsOpts = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, boundsOpts)
        val srcW = boundsOpts.outWidth
        val srcH = boundsOpts.outHeight
        if (srcW <= 0 || srcH <= 0) return null

        val sampleSize = AdaptivePosterResampler.computeSampleSize(
            srcWidth = srcW,
            srcHeight = srcH,
            targetWidth = data.targetWidthPx,
            targetHeight = data.targetHeightPx,
        )
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = false
        }
        val decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOpts)
            ?: return null

        var resampled: Bitmap? = null
        return try {
            resampled = AdaptivePosterResampler.resampleBitmap(
                source = decoded,
                targetWidth = data.targetWidthPx,
                targetHeight = data.targetHeightPx,
            )
            val output = ByteArrayOutputStream(INITIAL_BUFFER_BYTES)
            val format = processedCompressFormat()
            val ok = resampled.compress(format, LOSSLESS_QUALITY, output)
            if (ok) output.toByteArray() else null
        } finally {
            if (!decoded.isRecycled) decoded.recycle()
            if (resampled != null && !resampled.isRecycled) resampled.recycle()
        }
    }

    private suspend fun awaitMainThreadIdleBriefly() {
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull() ?: return
        if (mainLooper.thread == Thread.currentThread()) return
        withTimeoutOrNull(MAX_IDLE_WAIT_MS) {
            suspendCancellableCoroutine<Unit> { cont ->
                val queue = mainLooper.queue
                val handler = MessageQueue.IdleHandler {
                    if (cont.isActive) cont.resume(Unit)
                    false
                }
                queue.addIdleHandler(handler)
                cont.invokeOnCancellation {
                    runCatching { queue.removeIdleHandler(handler) }
                }
            }
        }
    }

    private fun readProcessedDiskSnapshot(): DiskCache.Snapshot? {
        if (!options.diskCachePolicy.readEnabled) return null
        return imageLoader.diskCache?.openSnapshot(processedKey)
    }

    private fun writeProcessedSnapshot(bytes: ByteArray): DiskCache.Snapshot? {
        val diskCache = imageLoader.diskCache ?: return null
        val editor = diskCache.openEditor(processedKey) ?: return null
        return try {
            diskCache.fileSystem.write(editor.data) {
                write(bytes)
            }
            editor.commitAndOpenSnapshot()
        } catch (e: Exception) {
            runCatching { editor.abort() }
            null
        }
    }

    private fun removeSourcePosterFromCaches() {
        imageLoader.diskCache?.remove(data.url)
        imageLoader.memoryCache?.remove(MemoryCache.Key(data.url))
    }

    private fun DiskCache.Snapshot.toImageSource(cacheKey: String): ImageSource =
        ImageSource(
            file = data,
            fileSystem = FileSystem.SYSTEM,
            diskCacheKey = cacheKey,
            closeable = this,
        )

    private fun processedCompressFormat(): Bitmap.CompressFormat =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSLESS
        } else {
            Bitmap.CompressFormat.PNG
        }

    private fun processedMimeType(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            MIME_WEBP
        } else {
            MIME_PNG
        }

    private class RawBytesPayload(
        val bytes: ByteArray,
        val dataSource: DataSource,
    )

    class Factory(
        @Suppress("UNUSED_PARAMETER") context: Context,
        private val callFactoryLazy: Lazy<Call.Factory>,
        isLowEndDevice: Boolean,
    ) : Fetcher.Factory<AdaptivePosterRequest> {

        private val concurrency = if (isLowEndDevice) LOW_END_CONCURRENCY else NORMAL_CONCURRENCY
        private val resampleSemaphore = Semaphore(concurrency)
        private val inFlight = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
        private val threadCounter = AtomicInteger(0)
        private val helperDispatcher: CoroutineDispatcher = Executors.newFixedThreadPool(
            concurrency,
        ) { runnable ->
            Thread(
                {
                    runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
                    runnable.run()
                },
                "hikaru-poster-resample-${threadCounter.incrementAndGet()}",
            ).apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY + 1
            }
        }.asCoroutineDispatcher()

        override fun create(
            data: AdaptivePosterRequest,
            options: Options,
            imageLoader: ImageLoader,
        ): Fetcher {
            return AdaptivePosterFetcher(
                data = data,
                options = options,
                imageLoader = imageLoader,
                callFactoryLazy = callFactoryLazy,
                helperDispatcher = helperDispatcher,
                resampleSemaphore = resampleSemaphore,
                inFlight = inFlight,
            )
        }
    }

    companion object {
        private const val HTTP_NOT_MODIFIED = 304
        private const val MAX_IDLE_WAIT_MS = 40L
        private const val LOSSLESS_QUALITY = 100
        private const val INITIAL_BUFFER_BYTES = 16 * 1024
        private const val LOW_END_CONCURRENCY = 1
        private const val NORMAL_CONCURRENCY = 2
        private const val MIME_WEBP = "image/webp"
        private const val MIME_PNG = "image/png"
        private const val IMAGE_MIME_WILDCARD = "image/*"
        private val CACHE_CONTROL_NO_STORE = CacheControl.Builder().noStore().build()
    }
}

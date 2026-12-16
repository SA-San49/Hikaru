package eu.kanade.tachiyomi.data.coil

import coil3.ImageLoader
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.disk.DiskCache
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import eu.kanade.tachiyomi.network.await
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.Request
import okio.Buffer
import okio.FileSystem
import java.io.IOException

/**
 * Fetches direct-URL posters (Schedule, Prequel/Sequel, Cast, Credit dialogs), processes them
 * either via Schedule per-card Lanczos-3 resampling or Real-ESRGAN Vulkan GPU upscaling when
 * [AdaptivePosterRequest.aiScale] is set, and caches the result in Coil's disk cache.
 */
class AdaptivePosterFetcher(
    private val data: AdaptivePosterRequest,
    private val options: Options,
    private val imageLoader: ImageLoader,
    private val callFactoryLazy: Lazy<Call.Factory>,
    private val executor: PosterResampleExecutor,
) : Fetcher {

    private val processedKey = data.processedCacheKey()

    override suspend fun fetch(): FetchResult {
        return executor.runDeduplicated(
            cacheKey = processedKey,
            onCacheHit = {
                readProcessedDiskSnapshot()?.let { snapshot ->
                    SourceFetchResult(
                        source = snapshot.toImageSource(processedKey),
                        mimeType = IMAGE_MIME_WILDCARD,
                        dataSource = DataSource.DISK,
                    )
                }
            },
            block = { fetchAndProcess() },
        )
    }

    private suspend fun fetchAndProcess(): FetchResult {
        val rawResult = loadRawSourceBytes()
        val processed = if (data.aiScale != null) {
            executor.upscalePosterWithAi(
                rawBytes = rawResult.bytes,
                scale = data.aiScale,
                surfaceTier = data.surfaceTier,
            )
        } else {
            executor.resampleBytes(
                rawBytes = rawResult.bytes,
                targetWidthPx = data.targetWidthPx,
                targetHeightPx = data.targetHeightPx,
            )?.let { bytes ->
                PosterResampleExecutor.ProcessedPosterPayload(
                    bytes = bytes,
                    mimeType = AdaptivePosterResampler.processedMimeType(),
                )
            }
        }

        if (processed == null) {
            return SourceFetchResult(
                source = ImageSource(
                    source = Buffer().write(rawResult.bytes),
                    fileSystem = FileSystem.SYSTEM,
                ),
                mimeType = IMAGE_MIME_WILDCARD,
                dataSource = rawResult.dataSource,
            )
        }

        val cachedSnapshot = if (options.diskCachePolicy.writeEnabled) {
            writeProcessedSnapshot(processed.bytes)
        } else {
            null
        }

        return if (cachedSnapshot != null) {
            SourceFetchResult(
                source = cachedSnapshot.toImageSource(processedKey),
                mimeType = processed.mimeType,
                dataSource = rawResult.dataSource,
            )
        } else {
            SourceFetchResult(
                source = ImageSource(
                    source = Buffer().write(processed.bytes),
                    fileSystem = FileSystem.SYSTEM,
                ),
                mimeType = processed.mimeType,
                dataSource = rawResult.dataSource,
            )
        }
    }

    private suspend fun loadRawSourceBytes(): RawBytesPayload {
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
        val bytes = response.body.use { it.bytes() }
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
        } catch (e: IOException) {
            runCatching { editor.abort() }
            null
        }
    }

    private fun DiskCache.Snapshot.toImageSource(cacheKey: String): ImageSource {
        return ImageSource(
            file = data,
            fileSystem = FileSystem.SYSTEM,
            diskCacheKey = cacheKey,
            closeable = this,
        )
    }

    private data class RawBytesPayload(
        val bytes: ByteArray,
        val dataSource: DataSource,
    )

    class Factory(
        private val callFactoryLazy: Lazy<Call.Factory>,
        private val executor: PosterResampleExecutor,
    ) : Fetcher.Factory<AdaptivePosterRequest> {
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
                executor = executor,
            )
        }
    }

    companion object {
        private val CACHE_CONTROL_NO_STORE = CacheControl.Builder().noStore().build()
        private const val HTTP_NOT_MODIFIED = 304
        private const val IMAGE_MIME_WILDCARD = "image/*"
    }
}

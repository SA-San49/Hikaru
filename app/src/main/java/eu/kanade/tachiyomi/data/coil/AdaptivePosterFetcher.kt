package eu.kanade.tachiyomi.data.coil

import coil3.ImageLoader
import coil3.asImage
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import eu.kanade.tachiyomi.network.await
import mihon.feature.airingschedule.SchedulePosterCacheManager
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.Request
import okio.Buffer
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import java.io.File
import java.io.IOException

/**
 * Fetches schedule posters cleanly using the isolated [SchedulePosterCacheManager] disk store
 * for both Adaptive Poster Resolution (ON) and standard card-bounded decoding (OFF).
 */
class AdaptivePosterFetcher(
    private val data: AdaptivePosterRequest,
    private val options: Options,
    private val imageLoader: ImageLoader,
    private val callFactoryLazy: Lazy<Call.Factory>,
    private val executor: PosterResampleExecutor,
    private val cacheManager: SchedulePosterCacheManager,
) : Fetcher {

    private val processedKey = data.processedCacheKey()

    override suspend fun fetch(): FetchResult {
        cacheManager.recordProcessedKey(url = data.url, processedKey = processedKey)

        if (data.adaptiveEnabled && options.diskCachePolicy.readEnabled) {
            cacheManager.readProcessedFile(processedKey)?.let { hitFile ->
                return hitFile.toSourceFetchResult(processedKey)
            }
        }

        return executor.runDeduplicated(
            cacheKey = processedKey,
            onCacheHit = {
                if (!data.adaptiveEnabled || !options.diskCachePolicy.readEnabled) {
                    return@runDeduplicated null
                }
                cacheManager.readProcessedFile(processedKey)?.toSourceFetchResult(processedKey)
            },
            block = { fetchAndProcess() },
        )
    }

    private suspend fun fetchAndProcess(): FetchResult {
        val rawResult = loadRawSourceBytes()
        if (!data.adaptiveEnabled) {
            val fitted = executor.fitRawToCardBitmap(
                rawBytes = rawResult.bytes,
                targetWidthPx = data.targetWidthPx,
                targetHeightPx = data.targetHeightPx,
            )
            if (fitted != null) {
                return ImageFetchResult(
                    image = fitted.asImage(),
                    isSampled = true,
                    dataSource = rawResult.dataSource,
                )
            }
            val savedFile = rawResult.cachedFile
            return if (savedFile != null) {
                savedFile.toSourceFetchResult(processedKey, rawResult.dataSource)
            } else {
                SourceFetchResult(
                    source = ImageSource(
                        source = Buffer().write(rawResult.bytes),
                        fileSystem = FileSystem.SYSTEM,
                    ),
                    mimeType = IMAGE_MIME_WILDCARD,
                    dataSource = rawResult.dataSource,
                )
            }
        }

        val resampled = executor.resampleToBitmapAndBytes(
            rawBytes = rawResult.bytes,
            targetWidthPx = data.targetWidthPx,
            targetHeightPx = data.targetHeightPx,
        )
        if (resampled == null) {
            return SourceFetchResult(
                source = ImageSource(
                    source = Buffer().write(rawResult.bytes),
                    fileSystem = FileSystem.SYSTEM,
                ),
                mimeType = IMAGE_MIME_WILDCARD,
                dataSource = rawResult.dataSource,
            )
        }

        if (options.diskCachePolicy.writeEnabled) {
            cacheManager.writeProcessedBytes(
                processedKey = processedKey,
                url = data.url,
                bytes = resampled.encodedBytes,
            )
        }

        return ImageFetchResult(
            image = resampled.bitmap.asImage(),
            isSampled = true,
            dataSource = rawResult.dataSource,
        )
    }

    private suspend fun loadRawSourceBytes(): RawBytesPayload {
        if (options.diskCachePolicy.readEnabled) {
            cacheManager.readRawFile(data.url)?.let { rawFile ->
                val bytes = runCatching { rawFile.readBytes() }.getOrNull()
                if (bytes != null && bytes.isNotEmpty()) {
                    return RawBytesPayload(bytes = bytes, dataSource = DataSource.DISK, cachedFile = rawFile)
                }
            }
            imageLoader.diskCache?.openSnapshot(data.url)?.use { rawSnapshot ->
                val bytes = imageLoader.diskCache?.fileSystem?.read(rawSnapshot.data) {
                    readByteArray()
                }
                if (bytes != null && bytes.isNotEmpty()) {
                    val savedFile = if (options.diskCachePolicy.writeEnabled) {
                        cacheManager.writeRawBytes(url = data.url, bytes = bytes)
                    } else {
                        null
                    }
                    return RawBytesPayload(bytes = bytes, dataSource = DataSource.DISK, cachedFile = savedFile)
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
        val savedFile = if (options.diskCachePolicy.writeEnabled && bytes.isNotEmpty()) {
            cacheManager.writeRawBytes(url = data.url, bytes = bytes)
        } else {
            null
        }
        return RawBytesPayload(bytes = bytes, dataSource = origin, cachedFile = savedFile)
    }

    private fun buildOkHttpRequest(): Request {
        val builder = Request.Builder().url(data.url)
        if (!options.networkCachePolicy.readEnabled) {
            builder.cacheControl(CacheControl.FORCE_CACHE)
        }
        return builder.build()
    }

    private fun File.toSourceFetchResult(
        cacheKey: String,
        dataSource: DataSource = DataSource.DISK,
    ): SourceFetchResult {
        return SourceFetchResult(
            source = ImageSource(
                file = toOkioPath(),
                fileSystem = FileSystem.SYSTEM,
                diskCacheKey = cacheKey,
            ),
            mimeType = IMAGE_MIME_WILDCARD,
            dataSource = dataSource,
        )
    }

    private class RawBytesPayload(
        val bytes: ByteArray,
        val dataSource: DataSource,
        val cachedFile: File? = null,
    )

    class Factory(
        private val callFactoryLazy: Lazy<Call.Factory>,
        private val executor: PosterResampleExecutor,
        private val cacheManager: SchedulePosterCacheManager,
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
                cacheManager = cacheManager,
            )
        }
    }

    companion object {
        private const val HTTP_NOT_MODIFIED = 304
        private const val IMAGE_MIME_WILDCARD = "image/*"
    }
}

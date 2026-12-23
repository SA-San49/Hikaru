package mihon.feature.announcements

import coil3.ImageLoader
import coil3.asImage
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.fetch.SourceFetchResult
import coil3.key.Keyer
import coil3.request.Options
import eu.kanade.tachiyomi.data.coil.PosterResampleExecutor
import eu.kanade.tachiyomi.network.await
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.Request
import okio.Buffer
import okio.FileSystem
import java.io.IOException

/**
 * Isolated Coil request for Announcements posters and banners.
 * Reuses the exact same density-matched stepped-2x high-quality downscaler as Schedule
 * (AdaptivePosterResampler.fitRawBytesToCardBitmap / Adaptive Poster Resolution OFF mode)
 * WITHOUT touching SchedulePosterCacheManager's disk cache.
 */
data class AnnouncementImageRequest(
    val url: String,
    val targetWidthPx: Int,
    val targetHeightPx: Int,
    val backdrop: Boolean = false,
) {
    fun cacheKey(): String = "$KEY_PREFIX:${if (backdrop) "bg" else "fg"}:${targetWidthPx}x${targetHeightPx}:$url"

    companion object {
        const val KEY_PREFIX = "announcement_img_v1"
    }
}

class AnnouncementImageKeyer : Keyer<AnnouncementImageRequest> {
    override fun key(data: AnnouncementImageRequest, options: Options): String = data.cacheKey()
}

class AnnouncementImageFetcher(
    private val data: AnnouncementImageRequest,
    private val options: Options,
    private val imageLoader: ImageLoader,
    private val callFactoryLazy: Lazy<Call.Factory>,
    private val executor: PosterResampleExecutor,
) : Fetcher {

    private val requestKey = data.cacheKey()

    override suspend fun fetch(): FetchResult {
        return executor.runDeduplicated(
            cacheKey = requestKey,
            onCacheHit = { null },
            block = { fetchAndDecode() },
        )
    }

    private suspend fun fetchAndDecode(): FetchResult {
        val raw = loadRawBytes()
        val fitted = executor.fitRawToCardBitmap(
            rawBytes = raw.bytes,
            targetWidthPx = data.targetWidthPx,
            targetHeightPx = data.targetHeightPx,
        )
        if (fitted != null) {
            return ImageFetchResult(
                image = fitted.asImage(),
                isSampled = true,
                dataSource = raw.dataSource,
            )
        }
        return SourceFetchResult(
            source = ImageSource(
                source = Buffer().write(raw.bytes),
                fileSystem = FileSystem.SYSTEM,
            ),
            mimeType = IMAGE_MIME_WILDCARD,
            dataSource = raw.dataSource,
        )
    }

    private suspend fun loadRawBytes(): RawPayload {
        // Check Coil's standard disk cache first (strictly isolated from SchedulePosterCacheManager).
        if (options.diskCachePolicy.readEnabled) {
            imageLoader.diskCache?.openSnapshot(data.url)?.use { snapshot ->
                val bytes = runCatching {
                    imageLoader.diskCache?.fileSystem?.read(snapshot.data) { readByteArray() }
                }.getOrNull()
                if (bytes != null && bytes.isNotEmpty()) {
                    return RawPayload(bytes = bytes, dataSource = DataSource.DISK)
                }
            }
        }

        val reqBuilder = Request.Builder().url(data.url)
        if (!options.networkCachePolicy.readEnabled) {
            reqBuilder.cacheControl(CacheControl.FORCE_CACHE)
        }
        val response = callFactoryLazy.value.newCall(reqBuilder.build()).await()
        if (!response.isSuccessful && response.code != HTTP_NOT_MODIFIED) {
            response.close()
            throw IOException("HTTP ${response.code}: ${response.message}")
        }
        val bytes = response.body.use { it.bytes() }
        val origin = if (response.cacheResponse != null) DataSource.DISK else DataSource.NETWORK

        // Store raw bytes in Coil's standard disk cache under URL key so poster + backdrop share 1 download.
        if (options.diskCachePolicy.writeEnabled && bytes.isNotEmpty()) {
            runCatching {
                val editor = imageLoader.diskCache?.openEditor(data.url)
                if (editor != null) {
                    try {
                        imageLoader.diskCache?.fileSystem?.write(editor.data) {
                            write(bytes)
                        }
                        editor.commit()
                    } catch (_: Exception) {
                        editor.abort()
                    }
                }
            }
        }
        return RawPayload(bytes = bytes, dataSource = origin)
    }

    private class RawPayload(
        val bytes: ByteArray,
        val dataSource: DataSource,
    )

    class Factory(
        private val callFactoryLazy: Lazy<Call.Factory>,
        private val executor: PosterResampleExecutor,
    ) : Fetcher.Factory<AnnouncementImageRequest> {
        override fun create(
            data: AnnouncementImageRequest,
            options: Options,
            imageLoader: ImageLoader,
        ): Fetcher = AnnouncementImageFetcher(
            data = data,
            options = options,
            imageLoader = imageLoader,
            callFactoryLazy = callFactoryLazy,
            executor = executor,
        )
    }

    companion object {
        private const val HTTP_NOT_MODIFIED = 304
        private const val IMAGE_MIME_WILDCARD = "image/*"
    }
}

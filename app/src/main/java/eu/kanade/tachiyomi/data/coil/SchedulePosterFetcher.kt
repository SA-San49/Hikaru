package eu.kanade.tachiyomi.data.coil

import coil3.ImageLoader
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.key.Keyer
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
 * Coil model representing an airing schedule poster stored in the dedicated schedule poster disk cache.
 */
data class SchedulePosterRequest(
    val url: String,
)

class SchedulePosterKeyer : Keyer<SchedulePosterRequest> {
    override fun key(data: SchedulePosterRequest, options: Options): String =
        "$KEY_PREFIX:${data.url}"

    companion object {
        const val KEY_PREFIX = "schedule_poster"
    }
}

/**
 * Fetches schedule posters from the isolated [SchedulePosterCacheManager] disk store so cached
 * schedule covers stay available regardless of Coil's global LRU eviction.
 */
class SchedulePosterFetcher(
    private val data: SchedulePosterRequest,
    private val options: Options,
    private val imageLoader: ImageLoader,
    private val callFactoryLazy: Lazy<Call.Factory>,
    private val cacheManager: SchedulePosterCacheManager,
) : Fetcher {

    override suspend fun fetch(): FetchResult {
        if (options.diskCachePolicy.readEnabled) {
            cacheManager.readRawFile(data.url)?.let { hitFile ->
                return hitFile.toSourceFetchResult()
            }
            cacheManager.awaitInFlightDownload(data.url)
            cacheManager.readRawFile(data.url)?.let { hitFile ->
                return hitFile.toSourceFetchResult()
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
                    return if (savedFile != null) {
                        savedFile.toSourceFetchResult(DataSource.DISK)
                    } else {
                        SourceFetchResult(
                            source = ImageSource(
                                source = Buffer().write(bytes),
                                fileSystem = FileSystem.SYSTEM,
                            ),
                            mimeType = IMAGE_MIME_WILDCARD,
                            dataSource = DataSource.DISK,
                        )
                    }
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
        return if (savedFile != null) {
            savedFile.toSourceFetchResult(origin)
        } else {
            SourceFetchResult(
                source = ImageSource(
                    source = Buffer().write(bytes),
                    fileSystem = FileSystem.SYSTEM,
                ),
                mimeType = IMAGE_MIME_WILDCARD,
                dataSource = origin,
            )
        }
    }

    private fun buildOkHttpRequest(): Request {
        val builder = Request.Builder().url(data.url)
        if (!options.networkCachePolicy.readEnabled) {
            builder.cacheControl(CacheControl.FORCE_CACHE)
        }
        return builder.build()
    }

    private fun File.toSourceFetchResult(
        dataSource: DataSource = DataSource.DISK,
    ): SourceFetchResult {
        return SourceFetchResult(
            source = ImageSource(
                file = toOkioPath(),
                fileSystem = FileSystem.SYSTEM,
            ),
            mimeType = IMAGE_MIME_WILDCARD,
            dataSource = dataSource,
        )
    }

    class Factory(
        private val callFactoryLazy: Lazy<Call.Factory>,
        private val cacheManager: SchedulePosterCacheManager,
    ) : Fetcher.Factory<SchedulePosterRequest> {
        override fun create(
            data: SchedulePosterRequest,
            options: Options,
            imageLoader: ImageLoader,
        ): Fetcher {
            return SchedulePosterFetcher(
                data = data,
                options = options,
                imageLoader = imageLoader,
                callFactoryLazy = callFactoryLazy,
                cacheManager = cacheManager,
            )
        }
    }

    companion object {
        private const val HTTP_NOT_MODIFIED = 304
        private const val IMAGE_MIME_WILDCARD = "image/*"
    }
}

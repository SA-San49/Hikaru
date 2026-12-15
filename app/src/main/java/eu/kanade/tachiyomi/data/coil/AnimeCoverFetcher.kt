package eu.kanade.tachiyomi.data.coil

import androidx.core.net.toUri
import coil3.Extras
import coil3.ImageLoader
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.disk.DiskCache
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.getOrDefault
import coil3.request.Options
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.coil.AnimeCoverFetcher.Companion.USE_CUSTOM_COVER_KEY
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.source.online.HttpSource
import logcat.LogPriority
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import okio.Source
import okio.buffer
import okio.sink
import okio.source
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.anime.model.Anime
import tachiyomi.domain.anime.model.AnimeCover
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.injectLazy
import java.io.File
import java.io.IOException

/**
 * A [Fetcher] that fetches cover images for [Anime] and [AnimeCover] objects.
 *
 * Uses [Anime.thumbnailUrl] if no custom cover is set by the user. Disk caching for library
 * items is handled by [CoverCache], otherwise by Coil's [DiskCache]. When Global Poster
 * Resolution is enabled via [GlobalPosterResolutionExtras], resamples the original cover on
 * [resampleExecutor] and caches the processed variant under a preset-scoped Coil DiskCache key
 * without modifying the original [CoverCache] file.
 *
 * Available request parameter:
 * - [USE_CUSTOM_COVER_KEY]: Use custom cover if set by user, default is true
 */
class AnimeCoverFetcher(
    private val url: String?,
    private val isLibraryAnime: Boolean,
    private val options: Options,
    private val coverFileLazy: Lazy<File?>,
    private val customCoverFileLazy: Lazy<File>,
    private val diskCacheKeyLazy: Lazy<String>,
    private val sourceLazy: Lazy<HttpSource?>,
    private val callFactoryLazy: Lazy<Call.Factory>,
    private val imageLoader: ImageLoader,
) : Fetcher {

    private val diskCacheKey: String
        get() = diskCacheKeyLazy.value

    private val rawDiskCacheKey: String
        get() = diskCacheKey.substringBefore(GLOBAL_KEY_DELIMITER)

    /**
     * Called each time a cover is displayed.
     */
    override suspend fun fetch(): FetchResult {
        val globalEnabled = options.extras.getOrDefault(GlobalPosterResolutionExtras.ENABLED_KEY)
        val targetWidth = options.extras.getOrDefault(GlobalPosterResolutionExtras.TARGET_WIDTH_KEY)
        val targetHeight = options.extras.getOrDefault(GlobalPosterResolutionExtras.TARGET_HEIGHT_KEY)
        val executor = PosterResampleExecutor.shared
        if (globalEnabled && executor != null && targetWidth > 0 && targetHeight > 0) {
            return fetchWithGlobalResolution(executor, targetWidth, targetHeight)
        }
        return fetchOriginal()
    }

    private suspend fun fetchWithGlobalResolution(
        executor: PosterResampleExecutor,
        targetWidth: Int,
        targetHeight: Int,
    ): FetchResult {
        val processedKey = "$PROCESSED_KEY_PREFIX:$diskCacheKey"
        return executor.runDeduplicated(
            cacheKey = processedKey,
            onCacheHit = {
                readProcessedSnapshot(processedKey)?.let { snapshot ->
                    SourceFetchResult(
                        source = snapshot.toImageSource(processedKey),
                        mimeType = AdaptivePosterResampler.processedMimeType(),
                        dataSource = DataSource.DISK,
                    )
                }
            },
            block = {
                val original = fetchOriginal() as? SourceFetchResult ?: return@runDeduplicated fetchOriginal()
                val rawBytes = original.source.use { imageSource ->
                    imageSource.source().readByteArray()
                }
                val processedBytes = executor.resampleBytes(
                    rawBytes = rawBytes,
                    targetWidthPx = targetWidth,
                    targetHeightPx = targetHeight,
                )
                if (processedBytes == null) {
                    return@runDeduplicated SourceFetchResult(
                        source = ImageSource(
                            source = Buffer().write(rawBytes),
                            fileSystem = FileSystem.SYSTEM,
                        ),
                        mimeType = original.mimeType,
                        dataSource = original.dataSource,
                    )
                }
                val cachedSnapshot = if (options.diskCachePolicy.writeEnabled) {
                    writeProcessedSnapshot(processedKey, processedBytes)
                } else {
                    null
                }
                if (cachedSnapshot != null) {
                    SourceFetchResult(
                        source = cachedSnapshot.toImageSource(processedKey),
                        mimeType = AdaptivePosterResampler.processedMimeType(),
                        dataSource = original.dataSource,
                    )
                } else {
                    SourceFetchResult(
                        source = ImageSource(
                            source = Buffer().write(processedBytes),
                            fileSystem = FileSystem.SYSTEM,
                        ),
                        mimeType = AdaptivePosterResampler.processedMimeType(),
                        dataSource = original.dataSource,
                    )
                }
            },
        )
    }

    private suspend fun fetchOriginal(): FetchResult {
        // Use custom cover if exists
        val useCustomCover = options.extras.getOrDefault(USE_CUSTOM_COVER_KEY)
        if (useCustomCover) {
            val customCoverFile = customCoverFileLazy.value
            if (customCoverFile.exists()) {
                return fileLoader(customCoverFile)
            }
        }

        // diskCacheKey is thumbnail_url
        if (url == null) error("No cover specified")
        return when (getResourceType(url)) {
            Type.File -> fileLoader(File(url.substringAfter("file://")))
            Type.URI -> fileUriLoader(url)
            Type.URL -> httpLoader()
            null -> error("Invalid image")
        }
    }

    private fun fileLoader(file: File): FetchResult {
        return SourceFetchResult(
            source = ImageSource(
                file = file.toOkioPath(),
                fileSystem = FileSystem.SYSTEM,
                diskCacheKey = rawDiskCacheKey,
            ),
            mimeType = "image/*",
            dataSource = DataSource.DISK,
        )
    }

    private fun fileUriLoader(uri: String): FetchResult {
        val source = UniFile.fromUri(options.context, uri.toUri())!!
            .openInputStream()
            .source()
            .buffer()
        return SourceFetchResult(
            source = ImageSource(source = source, fileSystem = FileSystem.SYSTEM),
            mimeType = "image/*",
            dataSource = DataSource.DISK,
        )
    }

    private suspend fun httpLoader(): FetchResult {
        // Only cache separately if it's a library item
        val libraryCoverCacheFile = if (isLibraryAnime) {
            coverFileLazy.value ?: error("No cover specified")
        } else {
            null
        }
        if (libraryCoverCacheFile?.exists() == true && options.diskCachePolicy.readEnabled) {
            return fileLoader(libraryCoverCacheFile)
        }

        var snapshot = readFromDiskCache()
        try {
            // Fetch from disk cache
            if (snapshot != null) {
                val snapshotCoverCache = moveSnapshotToCoverCache(snapshot, libraryCoverCacheFile)
                if (snapshotCoverCache != null) {
                    // Read from cover cache after added to library
                    return fileLoader(snapshotCoverCache)
                }

                // Read from snapshot
                return SourceFetchResult(
                    source = snapshot.toImageSource(rawDiskCacheKey),
                    mimeType = "image/*",
                    dataSource = DataSource.DISK,
                )
            }

            // Fetch from network
            val response = executeNetworkRequest()
            val responseBody = checkNotNull(response.body) { "Null response source" }
            try {
                // Read from cover cache after library manga cover updated
                val responseCoverCache = writeResponseToCoverCache(response, libraryCoverCacheFile)
                if (responseCoverCache != null) {
                    return fileLoader(responseCoverCache)
                }

                // Read from disk cache
                snapshot = writeToDiskCache(response)
                if (snapshot != null) {
                    return SourceFetchResult(
                        source = snapshot.toImageSource(rawDiskCacheKey),
                        mimeType = "image/*",
                        dataSource = DataSource.NETWORK,
                    )
                }

                // Read from response if cache is unused or unusable
                return SourceFetchResult(
                    source = ImageSource(source = responseBody.source(), fileSystem = FileSystem.SYSTEM),
                    mimeType = "image/*",
                    dataSource = if (response.cacheResponse != null) DataSource.DISK else DataSource.NETWORK,
                )
            } catch (e: Exception) {
                responseBody.close()
                throw e
            }
        } catch (e: Exception) {
            snapshot?.close()
            throw e
        }
    }

    private suspend fun executeNetworkRequest(): Response {
        val client = sourceLazy.value?.client ?: callFactoryLazy.value
        val response = client.newCall(newRequest()).await()
        if (!response.isSuccessful && response.code != HTTP_NOT_MODIFIED) {
            response.close()
            throw IOException(response.message)
        }
        return response
    }

    private fun newRequest(): Request {
        val request = Request.Builder().apply {
            url(url!!)
            val sourceHeaders = sourceLazy.value?.headers
            if (sourceHeaders != null) {
                headers(sourceHeaders)
            }
        }

        when {
            options.networkCachePolicy.readEnabled -> {
                // don't take up okhttp cache
                request.cacheControl(CACHE_CONTROL_NO_STORE)
            }
            else -> {
                // This causes the request to fail with a 504 Unsatisfiable Request.
                request.cacheControl(CACHE_CONTROL_NO_NETWORK_NO_CACHE)
            }
        }

        return request.build()
    }

    private fun moveSnapshotToCoverCache(snapshot: DiskCache.Snapshot, cacheFile: File?): File? {
        if (cacheFile == null) return null
        return try {
            imageLoader.diskCache?.run {
                fileSystem.source(snapshot.data).use { input ->
                    writeSourceToCoverCache(input, cacheFile)
                }
                remove(rawDiskCacheKey)
            }
            cacheFile.takeIf { it.exists() }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to write snapshot data to cover cache ${cacheFile.name}" }
            null
        }
    }

    private fun writeResponseToCoverCache(response: Response, cacheFile: File?): File? {
        if (cacheFile == null || !options.diskCachePolicy.writeEnabled) return null
        return try {
            response.peekBody(Long.MAX_VALUE).source().use { input ->
                writeSourceToCoverCache(input, cacheFile)
            }
            cacheFile.takeIf { it.exists() }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to write response data to cover cache ${cacheFile.name}" }
            null
        }
    }

    private fun writeSourceToCoverCache(input: Source, cacheFile: File) {
        cacheFile.parentFile?.mkdirs()
        cacheFile.delete()
        try {
            cacheFile.sink().buffer().use { output ->
                output.writeAll(input)
            }
        } catch (e: Exception) {
            cacheFile.delete()
            throw e
        }
    }

    private fun readFromDiskCache(): DiskCache.Snapshot? {
        return if (options.diskCachePolicy.readEnabled) {
            imageLoader.diskCache?.openSnapshot(rawDiskCacheKey)
        } else {
            null
        }
    }

    private fun readProcessedSnapshot(processedKey: String): DiskCache.Snapshot? {
        if (!options.diskCachePolicy.readEnabled) return null
        return imageLoader.diskCache?.openSnapshot(processedKey)
    }

    private fun writeProcessedSnapshot(processedKey: String, bytes: ByteArray): DiskCache.Snapshot? {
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

    private fun writeToDiskCache(
        response: Response,
    ): DiskCache.Snapshot? {
        val diskCache = imageLoader.diskCache
        val editor = diskCache?.openEditor(rawDiskCacheKey) ?: return null
        try {
            diskCache.fileSystem.write(editor.data) {
                response.body.source().readAll(this)
            }
            return editor.commitAndOpenSnapshot()
        } catch (e: Exception) {
            try {
                editor.abort()
            } catch (ignored: Exception) {
            }
            throw e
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

    private fun getResourceType(cover: String?): Type? {
        return when {
            cover.isNullOrEmpty() -> null
            cover.startsWith("http", true) || cover.startsWith("Custom-", true) -> Type.URL
            cover.startsWith("/") || cover.startsWith("file://") -> Type.File
            cover.startsWith("content") -> Type.URI
            else -> null
        }
    }

    private enum class Type {
        File,
        URL,
        URI,
    }

    class AnimeFactory(
        private val callFactoryLazy: Lazy<Call.Factory>,
    ) : Fetcher.Factory<Anime> {

        private val coverCache: CoverCache by injectLazy()
        private val sourceManager: SourceManager by injectLazy()

        override fun create(data: Anime, options: Options, imageLoader: ImageLoader): Fetcher {
            return AnimeCoverFetcher(
                url = data.thumbnailUrl,
                isLibraryAnime = data.favorite,
                options = options,
                coverFileLazy = lazy { coverCache.getCoverFile(data.thumbnailUrl) },
                customCoverFileLazy = lazy { coverCache.getCustomCoverFile(data.id) },
                diskCacheKeyLazy = lazy { imageLoader.components.key(data, options)!! },
                sourceLazy = lazy { sourceManager.get(data.source) as? HttpSource },
                callFactoryLazy = callFactoryLazy,
                imageLoader = imageLoader,
            )
        }
    }

    class AnimeCoverFactory(
        private val callFactoryLazy: Lazy<Call.Factory>,
    ) : Fetcher.Factory<AnimeCover> {

        private val coverCache: CoverCache by injectLazy()
        private val sourceManager: SourceManager by injectLazy()

        override fun create(data: AnimeCover, options: Options, imageLoader: ImageLoader): Fetcher {
            return AnimeCoverFetcher(
                url = data.url,
                isLibraryAnime = data.isAnimeFavorite,
                options = options,
                coverFileLazy = lazy { coverCache.getCoverFile(data.url) },
                customCoverFileLazy = lazy { coverCache.getCustomCoverFile(data.animeId) },
                diskCacheKeyLazy = lazy { imageLoader.components.key(data, options)!! },
                sourceLazy = lazy { sourceManager.get(data.sourceId) as? HttpSource },
                callFactoryLazy = callFactoryLazy,
                imageLoader = imageLoader,
            )
        }
    }

    companion object {
        val USE_CUSTOM_COVER_KEY = Extras.Key(true)

        private val CACHE_CONTROL_NO_STORE = CacheControl.Builder().noStore().build()
        private val CACHE_CONTROL_NO_NETWORK_NO_CACHE = CacheControl.Builder().noCache().onlyIfCached().build()

        private const val HTTP_NOT_MODIFIED = 304
        private const val GLOBAL_KEY_DELIMITER = ";gpr="
        private const val PROCESSED_KEY_PREFIX = "global_poster_v2"
    }
}

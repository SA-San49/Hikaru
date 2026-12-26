package eu.kanade.tachiyomi.data.iptv

import android.content.Context
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.await
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import logcat.LogPriority
import okhttp3.Headers
import tachiyomi.core.common.util.system.logcat
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.StringReader
import java.util.Locale

class IptvRepository(
    context: Context,
    private val networkHelper: NetworkHelper,
    private val json: Json,
) {

    private val storageDir = File(context.filesDir, "iptv")
    private val stateFile = File(storageDir, "iptv_state.json")
    private val stateMutex = Mutex()
    private val refreshMutex = Mutex()

    private val _repos = MutableStateFlow<List<IptvRepo>>(emptyList())
    val repos: StateFlow<List<IptvRepo>> = _repos.asStateFlow()

    private val _channels = MutableStateFlow<List<IptvChannel>>(emptyList())
    val channels: StateFlow<List<IptvChannel>> = _channels.asStateFlow()

    private val _favoriteIds = MutableStateFlow<Set<String>>(emptySet())
    val favoriteIds: StateFlow<Set<String>> = _favoriteIds.asStateFlow()

    private val _recentIds = MutableStateFlow<List<String>>(emptyList())
    val recentIds: StateFlow<List<String>> = _recentIds.asStateFlow()

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    @Volatile
    private var loaded = false

    suspend fun ensureLoaded() {
        if (loaded) return
        stateMutex.withLock {
            if (loaded) return
            withContext(Dispatchers.IO) {
                storageDir.mkdirs()
                val userState = readStateLocked()
                _repos.value = userState.repos
                _favoriteIds.value = userState.favoriteChannelIds
                _recentIds.value = userState.recentChannelIds
                _channels.value = loadCachedChannelsLocked(userState.repos)
                loaded = true
            }
        }
    }

    suspend fun addM3uOrJsonRepo(
        rawUrl: String,
        customName: String? = null,
        userAgent: String? = null,
    ): AddResult {
        ensureLoaded()
        val normalized = IptvRepoUrlHelper.normalizeHttpUrl(rawUrl) ?: return AddResult.InvalidUrl
        val repoId = IptvRepoUrlHelper.stableId("iptv", normalized)
        val type = IptvRepoUrlHelper.detectRepoType(normalized)
        val name = customName?.trim()?.takeIf { it.isNotBlank() } ?: IptvRepoUrlHelper.deriveRepoName(normalized)
        val cleanUa = IptvRepoUrlHelper.sanitizeHeaderValue(userAgent)

        val repo = IptvRepo(
            id = repoId,
            name = name,
            url = normalized,
            type = type,
            userAgent = cleanUa,
        )
        val added = stateMutex.withLock {
            if (_repos.value.any { it.id == repoId || it.url.equals(normalized, ignoreCase = true) }) {
                return AddResult.AlreadyExists
            }
            val updated = _repos.value + repo
            _repos.value = updated
            persistStateLocked()
            repo
        }
        refreshRepo(added.id)
        return AddResult.Success(added)
    }

    suspend fun addXtreamRepo(
        name: String,
        serverUrl: String,
        username: String,
        password: String,
        streamFormat: String = "m3u8",
        userAgent: String? = null,
    ): AddResult {
        ensureLoaded()
        val playlistUrl = IptvRepoUrlHelper.buildXtreamPlaylistUrl(
            serverUrl = serverUrl,
            username = username,
            password = password,
            streamFormat = streamFormat,
        ) ?: return AddResult.InvalidUrl
        val normalizedServer = serverUrl.trim().trimEnd('/').lowercase(Locale.US)
        val repoId = IptvRepoUrlHelper.stableId("xtream", "$normalizedServer|${username.trim()}")
        val displayName = name.trim().ifBlank { IptvRepoUrlHelper.deriveRepoName(serverUrl.trim()) }
        val repo = IptvRepo(
            id = repoId,
            name = displayName,
            url = playlistUrl,
            type = IptvRepoType.XTREAM,
            userAgent = IptvRepoUrlHelper.sanitizeHeaderValue(userAgent),
            username = username.trim(),
            password = password.trim(),
            streamFormat = if (streamFormat.equals("ts", ignoreCase = true)) "ts" else "m3u8",
        )
        val added = stateMutex.withLock {
            if (_repos.value.any { it.id == repoId }) {
                return AddResult.AlreadyExists
            }
            val updated = _repos.value + repo
            _repos.value = updated
            persistStateLocked()
            repo
        }
        refreshRepo(added.id)
        return AddResult.Success(added)
    }

    suspend fun deleteRepo(repoId: String) {
        ensureLoaded()
        stateMutex.withLock {
            val updatedRepos = _repos.value.filterNot { it.id == repoId }
            _repos.value = updatedRepos
            withContext(Dispatchers.IO) {
                cacheFileFor(repoId).delete()
            }
            _channels.value = _channels.value.filterNot { it.repoId == repoId }
            persistStateLocked()
        }
    }

    suspend fun toggleRepoVisibility(repoId: String, isVisible: Boolean) {
        ensureLoaded()
        stateMutex.withLock {
            val updated = _repos.value.map { if (it.id == repoId) it.copy(isVisible = isVisible) else it }
            _repos.value = updated
            _channels.value = loadCachedChannelsLocked(updated)
            persistStateLocked()
        }
    }

    suspend fun toggleFavorite(channelId: String) {
        ensureLoaded()
        stateMutex.withLock {
            val current = _favoriteIds.value
            _favoriteIds.value = if (channelId in current) current - channelId else current + channelId
            persistStateLocked()
        }
    }

    suspend fun recordRecent(channelId: String) {
        ensureLoaded()
        stateMutex.withLock {
            val updated = (listOf(channelId) + _recentIds.value.filterNot { it == channelId }).take(MAX_RECENTS)
            _recentIds.value = updated
            persistStateLocked()
        }
    }

    suspend fun refreshAll() {
        ensureLoaded()
        refreshMutex.withLock {
            _isRefreshing.value = true
            try {
                val snapshot = _repos.value.filter { it.isVisible }
                snapshot.forEach { repo ->
                    refreshRepoInternal(repo)
                }
            } finally {
                _isRefreshing.value = false
            }
        }
    }

    suspend fun refreshRepo(repoId: String) {
        ensureLoaded()
        refreshMutex.withLock {
            val repo = _repos.value.firstOrNull { it.id == repoId } ?: return
            _isRefreshing.value = true
            try {
                refreshRepoInternal(repo)
            } finally {
                _isRefreshing.value = false
            }
        }
    }

    private suspend fun refreshRepoInternal(repo: IptvRepo) {
        try {
            val fetchResult = withContext(Dispatchers.IO) {
                when (repo.type) {
                    IptvRepoType.JSON_REPO -> fetchJsonRepo(repo)
                    IptvRepoType.M3U, IptvRepoType.XTREAM -> {
                        val parsed = fetchM3u(repo.url, repo.id, repo.name, repo.userAgent)
                        FetchResult(channels = parsed)
                    }
                }
            }
            stateMutex.withLock {
                // Only apply if the repo wasn't deleted during the network fetch.
                val currentRepo = _repos.value.firstOrNull { it.id == repo.id } ?: return
                withContext(Dispatchers.IO) {
                    writeAtomic(cacheFileFor(repo.id), json.encodeToString(fetchResult.channels))
                }
                val updatedRepos = _repos.value.map {
                    if (it.id == currentRepo.id) {
                        it.copy(
                            name = fetchResult.resolvedName?.takeIf { n -> n.isNotBlank() } ?: it.name,
                            author = fetchResult.author ?: it.author,
                            website = fetchResult.website ?: it.website,
                            lastUpdatedMs = System.currentTimeMillis(),
                            channelCount = fetchResult.channels.size,
                            lastError = null,
                        )
                    } else {
                        it
                    }
                }
                _repos.value = updatedRepos
                _channels.value = loadCachedChannelsLocked(updatedRepos)
                persistStateLocked()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val safeMessage = (e.message ?: "Failed to refresh playlist")
                .let { msg ->
                    val pass = repo.password
                    if (!pass.isNullOrBlank()) msg.replace(pass, "***") else msg
                }
            val errType = e::class.simpleName ?: "Exception"
            logcat(LogPriority.ERROR) { "IPTV refresh failed for ${repo.name} ($errType): $safeMessage" }
            stateMutex.withLock {
                if (_repos.value.none { it.id == repo.id }) return
                _repos.value = _repos.value.map {
                    if (it.id == repo.id) it.copy(lastError = safeMessage) else it
                }
                persistStateLocked()
            }
        }
    }

    private suspend fun fetchJsonRepo(repo: IptvRepo): FetchResult {
        val rawJson = downloadBoundedText(repo.url, repo.userAgent, MAX_JSON_BYTES)
        val catalog = json.decodeFromString<IptvCatalogJson>(rawJson)
        val playlists = catalog.playlists.take(MAX_CATALOG_PLAYLISTS)
        val merged = ArrayList<IptvChannel>()
        val seenUrls = HashSet<String>()
        var nextNumber = 1
        playlists.forEach { entry ->
            if (merged.size >= IptvM3uParser.DEFAULT_MAX_CHANNELS) return@forEach
            val playlistUrl = entry.url?.let { IptvRepoUrlHelper.normalizeHttpUrl(it) } ?: return@forEach
            val parsed = fetchM3u(
                url = playlistUrl,
                repoId = repo.id,
                repoName = catalog.name?.takeIf { it.isNotBlank() } ?: repo.name,
                userAgent = entry.userAgent ?: repo.userAgent,
                startingNumber = nextNumber,
                maxChannels = (IptvM3uParser.DEFAULT_MAX_CHANNELS - merged.size).coerceAtLeast(0),
            )
            parsed.forEach { channel ->
                if (seenUrls.add(channel.streamUrl)) {
                    val grouped = if (!entry.category.isNullOrBlank() && channel.groupTitle == "General") {
                        channel.copy(groupTitle = entry.category.trim())
                    } else {
                        channel
                    }
                    merged.add(grouped)
                    nextNumber++
                }
            }
            if (merged.size >= IptvM3uParser.DEFAULT_MAX_CHANNELS) return@forEach
        }
        val safeWebsite = catalog.website?.let { IptvRepoUrlHelper.normalizeHttpUrl(it) }
        return FetchResult(
            channels = merged,
            resolvedName = catalog.name?.takeIf { it.isNotBlank() },
            author = catalog.author?.takeIf { it.isNotBlank() },
            website = safeWebsite,
        )
    }

    private suspend fun fetchM3u(
        url: String,
        repoId: String,
        repoName: String,
        userAgent: String?,
        startingNumber: Int = 1,
        maxChannels: Int = IptvM3uParser.DEFAULT_MAX_CHANNELS,
    ): List<IptvChannel> {
        val text = downloadBoundedText(url, userAgent, MAX_PLAYLIST_BYTES)
        return BufferedReader(StringReader(text)).use { reader ->
            IptvM3uParser.parse(
                reader = reader,
                repoId = repoId,
                repoName = repoName,
                defaultUserAgent = userAgent,
                startingChannelNumber = startingNumber,
                maxChannels = maxChannels,
            )
        }
    }

    private suspend fun downloadBoundedText(url: String, userAgent: String?, maxBytes: Int): String {
        val headersBuilder = Headers.Builder()
        IptvRepoUrlHelper.sanitizeHeaderValue(userAgent)?.let {
            headersBuilder.add("User-Agent", it)
        }
        val request = GET(url, headers = headersBuilder.build())
        val response = networkHelper.client.newCall(request).await()
        return response.use { res ->
            if (!res.isSuccessful) {
                throw IOException("HTTP ${res.code} while loading IPTV playlist")
            }
            val bytes = res.body.byteStream().use { readUpTo(it, maxBytes) }
            bytes.toString(Charsets.UTF_8)
        }
    }

    private fun readUpTo(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            total += read
            if (total > maxBytes) {
                throw IOException("Playlist exceeds maximum allowed size (${maxBytes / (1024 * 1024)} MiB)")
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun readStateLocked(): IptvUserState {
        if (!stateFile.exists()) return IptvUserState()
        return try {
            json.decodeFromString<IptvUserState>(stateFile.readText(Charsets.UTF_8))
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Could not read IPTV state; starting fresh" }
            IptvUserState()
        }
    }

    private suspend fun persistStateLocked() {
        val snapshot = IptvUserState(
            repos = _repos.value,
            favoriteChannelIds = _favoriteIds.value,
            recentChannelIds = _recentIds.value,
        )
        withContext(Dispatchers.IO) {
            writeAtomic(stateFile, json.encodeToString(snapshot))
        }
    }

    private fun loadCachedChannelsLocked(repos: List<IptvRepo>): List<IptvChannel> {
        val merged = ArrayList<IptvChannel>()
        repos.filter { it.isVisible }.forEach { repo ->
            val file = cacheFileFor(repo.id)
            if (!file.exists()) return@forEach
            runCatching {
                json.decodeFromString<List<IptvChannel>>(file.readText(Charsets.UTF_8))
            }.onSuccess { list ->
                merged.addAll(list)
            }.onFailure { e ->
                logcat(LogPriority.WARN, e) { "Failed to read cached channels for ${repo.name}" }
            }
        }
        return merged
    }

    private fun cacheFileFor(repoId: String): File {
        val safeId = repoId.replace(Regex("[^A-Za-z0-9_-]"), "_")
        return File(storageDir, "cache_$safeId.json")
    }

    private fun writeAtomic(target: File, content: String) {
        storageDir.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(content, Charsets.UTF_8)
            tmp.delete()
        }
    }

    private data class FetchResult(
        val channels: List<IptvChannel>,
        val resolvedName: String? = null,
        val author: String? = null,
        val website: String? = null,
    )

    sealed class AddResult {
        data class Success(val repo: IptvRepo) : AddResult()
        data object InvalidUrl : AddResult()
        data object AlreadyExists : AddResult()
    }

    companion object {
        private const val MAX_PLAYLIST_BYTES = 25 * 1024 * 1024
        private const val MAX_JSON_BYTES = 2 * 1024 * 1024
        private const val MAX_CATALOG_PLAYLISTS = 20
        private const val MAX_RECENTS = 50
    }
}

package eu.kanade.tachiyomi.data.iptv

import android.content.Context
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.network.interceptor.CloudflareInterceptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import logcat.LogPriority
import okhttp3.CacheControl
import okhttp3.CookieJar
import okhttp3.Headers
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import tachiyomi.core.common.util.system.logcat
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class IptvRepository(
    context: Context,
    networkHelper: NetworkHelper,
    private val json: Json,
) {
    private val storageDir = File(context.filesDir, "iptv")
    private val stateFile = File(storageDir, "iptv_state.json")
    private val prefsFile = File(storageDir, "iptv_prefs.json")
    private val qualityFile = File(storageDir, "iptv_quality.json")
    private val legacyHealthFile = File(storageDir, "iptv_health.json")
    private val qualityMutex = Mutex()
    private val bgScope = CoroutineScope(SupervisorJob() + IptvWorkScheduler.ioDispatcher)
    private val geoMutex = Mutex()
    @Volatile private var lastGeoFailureMs: Long = 0L
    private val stateMutex = Mutex()
    private val refreshMutex = Mutex()
    // Lock order invariant: stateMutex (outer) -> fileWriteMutex (inner). Never acquire stateMutex inside fileWriteMutex.
    private val fileWriteMutex = Mutex()
    // Lock order invariant: whenever both locks are acquired, always acquire stateMutex outer
    // and channelPublishLock inner to serialize freshness/visibility checks with _channels writes.
    private val channelPublishLock = Any()
    private val repoGenerations = HashMap<String, Long>()
    private val channelsByRepo = LinkedHashMap<String, List<IptvChannel>>()
    private val loadedFullRepoIds = HashSet<String>()
    private val channelListVersion = AtomicLong(0L)
    private val activeCacheLoadId = AtomicLong(0L)
    @Volatile private var cacheLoadJob: Job? = null
    @Volatile private var defaultsSeeded = false
    @Volatile private var stateReadFailed = false
    @Volatile private var prefsReadFailed = false

    // Isolated client: no WebView cookies/Cloudflare challenge, no shared cache, no debug logging.
    private val iptvClient: OkHttpClient = networkHelper.client.newBuilder()
        .cookieJar(CookieJar.NO_COOKIES)
        .cache(null)
        .fastFallback(true)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .apply {
            interceptors().removeAll { it is HttpLoggingInterceptor || it is CloudflareInterceptor }
            networkInterceptors().removeAll { it is HttpLoggingInterceptor }
        }
        .build()

    private val geoClient: OkHttpClient = iptvClient.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()

    // Catalog-supplied playlist client additionally blocks loopback/private-network targets & redirects.
    private val publicOnlyCatalogClient: OkHttpClient = iptvClient.newBuilder()
        .addNetworkInterceptor(
            Interceptor { chain ->
                val connection = chain.connection()
                val address = connection?.socket()?.inetAddress
                val host = chain.request().url.host
                if ((address != null && IptvRepoUrlHelper.isNonPublicAddress(address)) ||
                    IptvRepoUrlHelper.isPrivateOrLoopbackHost(host)
                ) {
                    throw IOException("Blocked private or loopback IPTV catalog playlist host")
                }
                chain.proceed(chain.request())
            },
        )
        .build()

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
    private val _isLoadingCache = MutableStateFlow(false)
    val isLoadingCache: StateFlow<Boolean> = _isLoadingCache.asStateFlow()
    private val _settings = MutableStateFlow(IptvFilterSettings())
    val settings: StateFlow<IptvFilterSettings> = _settings.asStateFlow()
    private val _geoInfo = MutableStateFlow<IpGeoCache?>(null)
    val geoInfo: StateFlow<IpGeoCache?> = _geoInfo.asStateFlow()
    private val _isDetectingLocation = MutableStateFlow(false)
    val isDetectingLocation: StateFlow<Boolean> = _isDetectingLocation.asStateFlow()
    private val _qualityMap = MutableStateFlow<Map<String, IptvMeasuredQuality>>(emptyMap())
    val qualityMap: StateFlow<Map<String, IptvMeasuredQuality>> = _qualityMap.asStateFlow()

    @Volatile
    private var loaded = false

    suspend fun ensureLoaded() {
        if (loaded) return
        stateMutex.withLock {
            if (loaded) return
            withContext(IptvWorkScheduler.ioDispatcher) {
                storageDir.mkdirs()
                if (legacyHealthFile.exists()) runCatching { legacyHealthFile.delete() }
                val (loadedState, readFailed) = readStateLocked()
                var userState = loadedState
                stateReadFailed = readFailed
                if (!readFailed && !userState.defaultsSeeded) {
                    val existingUrls = userState.repos.map { it.url.lowercase(Locale.US) }.toSet()
                    val existingIds = userState.repos.map { it.id }.toSet()
                    val additions = IptvDefaultRepos.createDefaults().filter {
                        it.id !in existingIds && it.url.lowercase(Locale.US) !in existingUrls
                    }
                    userState = userState.copy(
                        repos = userState.repos + additions,
                        defaultsSeeded = true,
                    )
                    runCatching {
                        val payload = json.encodeToString(userState)
                        writeAtomic(stateFile, payload)
                    }.onFailure { e -> logcat(LogPriority.WARN, e) { "Could not persist default IPTV playlists" } }
                }
                defaultsSeeded = if (readFailed) false else userState.defaultsSeeded
                val (prefs, prefsFailed) = readPrefsLocked()
                prefsReadFailed = prefsFailed
                val quality = readQualityLocked()
                val visible = userState.repos.filter { it.isVisible }
                val previewByRepo = loadPreviewChannelsByRepoLocked(visible)
                val loadVersion = synchronized(channelPublishLock) {
                    _repos.value = userState.repos
                    _favoriteIds.value = userState.favoriteChannelIds
                    _recentIds.value = userState.recentChannelIds
                    _settings.value = prefs.settings
                    _geoInfo.value = prefs.geoCache
                    _qualityMap.value = quality
                    userState.repos.forEach { repoGenerations[it.id] = 1L }
                    channelsByRepo.clear()
                    loadedFullRepoIds.clear()
                    if (previewByRepo.isNotEmpty()) {
                        channelsByRepo.putAll(previewByRepo)
                        _channels.value = flattenVisibleChannelsLocked(userState.repos)
                    }
                    loaded = true
                    channelListVersion.incrementAndGet()
                }
                // Launch inside the IO load block so caller cancellation after loaded = true
                // cannot drop the background full-cache decode.
                startFullCacheLoadLocked(visible, loadVersion)
            }
        }
    }

    private fun startFullCacheLoadLocked(visibleRepos: List<IptvRepo>, expectedVersion: Long) {
        val hasFullCaches = visibleRepos.any { cacheFileFor(it.id).exists() }
        val loadId = activeCacheLoadId.incrementAndGet()
        val previousJob: Job?
        synchronized(channelPublishLock) {
            previousJob = cacheLoadJob
            cacheLoadJob = null
            _isLoadingCache.value = hasFullCaches
        }
        previousJob?.cancel()
        if (!hasFullCaches) return
        val job = bgScope.launch(start = CoroutineStart.LAZY) {
            try {
                loadFullCacheProgressively(visibleRepos, expectedVersion)
            } finally {
                synchronized(channelPublishLock) {
                    if (activeCacheLoadId.get() == loadId) {
                        _isLoadingCache.value = false
                        cacheLoadJob = null
                    }
                }
            }
        }
        synchronized(channelPublishLock) {
            if (activeCacheLoadId.get() == loadId) {
                cacheLoadJob = job
                job.start()
            }
        }
    }

    private suspend fun loadFullCacheProgressively(visibleRepos: List<IptvRepo>, expectedVersion: Long) {
        for (repo in visibleRepos) {
            if (channelListVersion.get() != expectedVersion) return
            IptvWorkScheduler.awaitIdleIfLaunching()
            if (channelListVersion.get() != expectedVersion) return
            val alreadyLoaded = synchronized(channelPublishLock) { repo.id in loadedFullRepoIds }
            if (alreadyLoaded) continue
            val file = cacheFileFor(repo.id)
            if (!file.exists()) continue
            val decoded = runCatching { readChannelsStream(file) }
                .onFailure { e ->
                    logcat(LogPriority.WARN, e) { "Failed to read cached channels for ${repo.name}" }
                }.getOrNull() ?: continue
            if (channelListVersion.get() != expectedVersion) return
            // Generate preview cache once for pre-upgrade caches so future opens are instant.
            // Serialize with refresh commits and deletion so writers never share temp files or overwrite newer previews.
            if (decoded.isNotEmpty()) {
                fileWriteMutex.withLock {
                    val previewFile = previewCacheFileFor(repo.id)
                    if (!previewFile.exists() && channelListVersion.get() == expectedVersion && synchronized(channelPublishLock) { repo.id !in loadedFullRepoIds }) {
                        runCatching { writeChannelsAtomic(previewFile, decoded.take(INITIAL_CHANNEL_SLICE), syncDisk = false) }
                    }
                }
            }
            synchronized(channelPublishLock) {
                if (channelListVersion.get() == expectedVersion && repo.id !in loadedFullRepoIds && _repos.value.any { it.id == repo.id && it.isVisible }) {
                    channelsByRepo[repo.id] = decoded
                    loadedFullRepoIds.add(repo.id)
                    _channels.value = flattenVisibleChannelsLocked(_repos.value)
                }
            }
            yield()
        }
    }

    suspend fun addM3uOrJsonRepo(rawUrl: String, customName: String? = null, userAgent: String? = null): AddResult {
        ensureLoaded()
        val normalized = IptvRepoUrlHelper.normalizeHttpUrl(rawUrl) ?: return AddResult.InvalidUrl
        val repoId = IptvRepoUrlHelper.stableId("iptv", normalized)
        val hasCustomName = !customName.isNullOrBlank()
        val name = customName?.trim()?.takeIf { it.isNotBlank() } ?: IptvRepoUrlHelper.deriveRepoName(normalized)
        val repo = IptvRepo(
            id = repoId,
            name = name,
            url = normalized,
            type = IptvRepoUrlHelper.detectRepoType(normalized),
            userAgent = IptvRepoUrlHelper.sanitizeHeaderValue(userAgent),
            hasCustomName = hasCustomName,
        )
        val added = stateMutex.withLock {
            if (_repos.value.any { it.id == repoId || it.url.equals(normalized, ignoreCase = true) }) {
                return AddResult.AlreadyExists
            }
            val nextRepos = _repos.value + repo
            if (!persistStateSnapshot(nextRepos, _favoriteIds.value, _recentIds.value)) {
                return AddResult.StorageError
            }
            synchronized(channelPublishLock) {
                _repos.value = nextRepos
                bumpGenerationLocked(repo.id)
            }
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
        allowInsecureHttp: Boolean = false,
    ): AddResult {
        ensureLoaded()
        val playlistUrl = IptvRepoUrlHelper.buildXtreamPlaylistUrl(
            serverUrl = serverUrl,
            username = username,
            password = password,
            streamFormat = streamFormat,
            allowInsecureHttp = allowInsecureHttp,
        ) ?: return AddResult.InvalidUrl
        val normalizedServer = serverUrl.trim().trimEnd('/').lowercase(Locale.US)
        val cleanUser = username.trim()
        val cleanPass = password.trim()
        val cleanFormat = if (streamFormat.equals("ts", ignoreCase = true)) "ts" else "m3u8"
        val cleanUa = IptvRepoUrlHelper.sanitizeHeaderValue(userAgent)
        val repoId = IptvRepoUrlHelper.stableId("xtream", "$normalizedServer|$cleanUser")
        val hasCustomName = name.isNotBlank()
        val displayName = name.trim().ifBlank { IptvRepoUrlHelper.deriveRepoName(serverUrl.trim()) }
        val target = stateMutex.withLock {
            val existing = _repos.value.firstOrNull { it.id == repoId }
            val saved = if (existing != null) {
                existing.copy(
                    name = if (hasCustomName) displayName else existing.name,
                    url = playlistUrl,
                    password = cleanPass,
                    streamFormat = cleanFormat,
                    userAgent = cleanUa ?: existing.userAgent,
                    hasCustomName = existing.hasCustomName || hasCustomName,
                    lastError = null,
                )
            } else {
                IptvRepo(
                    id = repoId,
                    name = displayName,
                    url = playlistUrl,
                    type = IptvRepoType.XTREAM,
                    userAgent = cleanUa,
                    username = cleanUser,
                    password = cleanPass,
                    streamFormat = cleanFormat,
                    hasCustomName = hasCustomName,
                )
            }
            val nextRepos = if (existing != null) {
                _repos.value.map { if (it.id == repoId) saved else it }
            } else {
                _repos.value + saved
            }
            if (!persistStateSnapshot(nextRepos, _favoriteIds.value, _recentIds.value)) {
                return AddResult.StorageError
            }
            val hasCache = existing != null && withContext(NonCancellable + IptvWorkScheduler.ioDispatcher) { cacheFileFor(saved.id).exists() }
            synchronized(channelPublishLock) {
                _repos.value = nextRepos
                bumpGenerationLocked(saved.id)
                if (existing != null && !hasCache && saved.id !in loadedFullRepoIds && channelsByRepo.remove(saved.id) != null) {
                    _channels.value = flattenVisibleChannelsLocked(nextRepos)
                }
            }
            saved to (existing != null)
        }
        refreshRepo(target.first.id)
        return if (target.second) AddResult.Updated(target.first) else AddResult.Success(target.first)
    }

    suspend fun deleteRepo(repoId: String): Boolean {
        ensureLoaded()
        return stateMutex.withLock {
            val memoryIds = synchronized(channelPublishLock) {
                if (repoId in loadedFullRepoIds) channelsByRepo[repoId]?.mapTo(HashSet()) { it.id } else null
            }
            val cachedIds = memoryIds ?: withContext(IptvWorkScheduler.ioDispatcher) {
                val file = cacheFileFor(repoId)
                if (!file.exists()) emptySet()
                else runCatching { readChannelsStream(file) }
                    .getOrNull()?.mapTo(HashSet()) { it.id }.orEmpty()
            }
            val removedIds = synchronized(channelPublishLock) {
                channelsByRepo[repoId]?.mapTo(HashSet()) { it.id }.orEmpty()
            } + cachedIds
            val nextRepos = _repos.value.filterNot { it.id == repoId }
            val nextFavorites = _favoriteIds.value - removedIds
            val nextRecents = _recentIds.value.filterNot { it in removedIds }
            // Persist state BEFORE deleting cache so a failed save never leaves an empty restored repo.
            if (!persistStateSnapshot(nextRepos, nextFavorites, nextRecents)) {
                return@withLock false
            }
            val (nextVersion, prevCacheJob) = synchronized(channelPublishLock) {
                val activeJob = cacheLoadJob?.takeIf { it.isActive }
                val ver = channelListVersion.incrementAndGet()
                _repos.value = nextRepos
                _favoriteIds.value = nextFavorites
                _recentIds.value = nextRecents
                channelsByRepo.remove(repoId)
                loadedFullRepoIds.remove(repoId)
                _channels.value = flattenVisibleChannelsLocked(nextRepos)
                repoGenerations.remove(repoId)
                ver to activeJob
            }
            // Wait for any in-flight preview writer to stop before deleting cache/preview files.
            withContext(NonCancellable + IptvWorkScheduler.ioDispatcher) {
                prevCacheJob?.cancelAndJoin()
                fileWriteMutex.withLock {
                    cacheFileFor(repoId).delete()
                    previewCacheFileFor(repoId).delete()
                }
                if (prevCacheJob != null) {
                    val missing = synchronized(channelPublishLock) {
                        nextRepos.filter { it.isVisible && it.id !in loadedFullRepoIds && cacheFileFor(it.id).exists() }
                    }
                    if (missing.isNotEmpty()) {
                        startFullCacheLoadLocked(missing, nextVersion)
                    }
                }
            }
            if (removedIds.isNotEmpty()) {
                bgScope.launch {
                    qualityMutex.withLock {
                        val cleaned = _qualityMap.value - removedIds
                        if (cleaned.size != _qualityMap.value.size) {
                            _qualityMap.value = cleaned
                            persistQualitySnapshot(cleaned)
                        }
                    }
                }
            }
            true
        }
    }

    suspend fun toggleRepoVisibility(repoId: String, isVisible: Boolean): Boolean {
        ensureLoaded()
        val shouldRefresh = stateMutex.withLock {
            val nextRepos = _repos.value.map { if (it.id == repoId) it.copy(isVisible = isVisible) else it }
            if (!persistStateSnapshot(nextRepos, _favoriteIds.value, _recentIds.value)) {
                return@withLock null
            }
            val needDiskLoad = isVisible && synchronized(channelPublishLock) { repoId !in loadedFullRepoIds }
            val singleDecoded = if (needDiskLoad) {
                withContext(NonCancellable + IptvWorkScheduler.ioDispatcher) {
                    val file = cacheFileFor(repoId)
                    if (!file.exists()) null
                    else runCatching { readChannelsStream(file) }
                        .onFailure { e -> logcat(LogPriority.WARN, e) { "Failed to read cached channels for $repoId" } }
                        .getOrNull()
                }
            } else {
                null
            }
            val (ver, unloadedVisible) = synchronized(channelPublishLock) {
                val nextVer = channelListVersion.incrementAndGet()
                _repos.value = nextRepos
                if (!isVisible) {
                    channelsByRepo.remove(repoId)
                    loadedFullRepoIds.remove(repoId)
                } else if (singleDecoded != null) {
                    channelsByRepo[repoId] = singleDecoded
                    loadedFullRepoIds.add(repoId)
                }
                _channels.value = flattenVisibleChannelsLocked(nextRepos)
                val unloaded = nextRepos.filter { it.isVisible && it.id !in loadedFullRepoIds }
                nextVer to unloaded
            }
            withContext(NonCancellable + IptvWorkScheduler.ioDispatcher) {
                val missing = if (unloadedVisible.isEmpty()) emptyList() else {
                    unloadedVisible.filter { cacheFileFor(it.id).exists() }
                }
                if (missing.isNotEmpty()) startFullCacheLoadLocked(missing, ver)
                isVisible && !cacheFileFor(repoId).exists()
            }
        }
        if (shouldRefresh == null) return false
        if (shouldRefresh) {
            bgScope.launch { refreshRepo(repoId) }
        }
        return true
    }

    suspend fun toggleFavorite(channelId: String): Boolean {
        ensureLoaded()
        return stateMutex.withLock {
            val current = _favoriteIds.value
            val next = if (channelId in current) current - channelId else current + channelId
            if (!persistStateSnapshot(_repos.value, next, _recentIds.value)) {
                return@withLock false
            }
            _favoriteIds.value = next
            true
        }
    }

    suspend fun updateSettings(transform: (IptvFilterSettings) -> IptvFilterSettings): Boolean {
        ensureLoaded()
        return stateMutex.withLock {
            if (prefsReadFailed) {
                val (recovered, stillFailed) = withContext(IptvWorkScheduler.ioDispatcher) { readPrefsLocked() }
                if (stillFailed) {
                    logcat(LogPriority.WARN) { "Skipping IPTV settings save to preserve unreadable preferences file" }
                    return@withLock false
                }
                prefsReadFailed = false
                _settings.value = recovered.settings
                _geoInfo.value = recovered.geoCache
            }
            val next = transform(_settings.value)
            try {
                // Keep disk write + in-memory publish atomic against caller cancellation.
                withContext(NonCancellable + IptvWorkScheduler.ioDispatcher) {
                    val payload = json.encodeToString(IptvPreferencesState(next, _geoInfo.value))
                    writeAtomic(prefsFile, payload)
                    _settings.value = next
                }
                true
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "Could not save IPTV filter settings" }
                false
            }
        }
    }

    suspend fun resetFilters() = updateSettings { it.resetFiltersOnly() }

    /**
     * Stores actual decoded resolution and video bitrate measured by MPV during live playback.
     * Playback measurements override playlist metadata and name-based tags without network scans.
     */
    suspend fun recordPlaybackMetrics(channelId: String, height: Int, bitrateKbps: Int) {
        if (channelId.isBlank() || height <= 0) return
        ensureLoaded()
        qualityMutex.withLock {
            val current = _qualityMap.value
            val updated = IptvMeasuredQuality(
                height = height,
                bitrateKbps = bitrateKbps.coerceAtLeast(0),
            )
            if (current[channelId] == updated) return
            val next = HashMap(current).apply { put(channelId, updated) }
            if (persistQualitySnapshot(next)) {
                _qualityMap.value = next
            }
        }
    }

    private fun readQualityLocked(): Map<String, IptvMeasuredQuality> {
        if (!qualityFile.exists()) return emptyMap()
        return runCatching {
            json.decodeFromString<Map<String, IptvMeasuredQuality>>(qualityFile.readText(Charsets.UTF_8))
        }.getOrElse { emptyMap() }
    }

    private suspend fun persistQualitySnapshot(snapshot: Map<String, IptvMeasuredQuality>): Boolean {
        return try {
            val payload = json.encodeToString(snapshot)
            withContext(NonCancellable + IptvWorkScheduler.ioDispatcher) { writeAtomic(qualityFile, payload) }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Could not save IPTV quality cache" }
            false
        }
    }

    /**
     * Fetches approximate country code only via HTTPS using the isolated cookie-free client.
     * Never requests GPS permissions and never persists or exposes the user's raw IP address.
     */
    suspend fun refreshIpGeo(force: Boolean = false) {
        ensureLoaded()
        if (!_settings.value.ipRecommendationsEnabled && !force) return
        val now = System.currentTimeMillis()
        val existing = _geoInfo.value
        val ageMs = existing?.let { now - it.fetchedAtMs } ?: Long.MAX_VALUE
        if (!force && existing != null && ageMs in 0..GEO_CACHE_TTL_MS) return
        if (!force && lastGeoFailureMs > 0L && (now - lastGeoFailureMs) in 0..GEO_FAIL_BACKOFF_MS) return
        if (!geoMutex.tryLock()) return
        _isDetectingLocation.value = true
        try {
            val detected = withContext(IptvWorkScheduler.networkDispatcher) { fetchCountryOnlyGeo() }
            if (detected == null) {
                lastGeoFailureMs = System.currentTimeMillis()
                return
            }
            lastGeoFailureMs = 0L
            stateMutex.withLock {
                if (prefsReadFailed) {
                    logcat(LogPriority.WARN) { "Skipping IPTV region save to preserve unreadable preferences file" }
                    return@withLock
                }
                withContext(NonCancellable + IptvWorkScheduler.ioDispatcher) {
                    val payload = json.encodeToString(IptvPreferencesState(_settings.value, detected))
                    writeAtomic(prefsFile, payload)
                    _geoInfo.value = detected
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            lastGeoFailureMs = System.currentTimeMillis()
            logcat(LogPriority.WARN) { "IPTV region detection unavailable (${e::class.simpleName})" }
        } finally {
            _isDetectingLocation.value = false
            geoMutex.unlock()
        }
    }

    private suspend fun fetchCountryOnlyGeo(): IpGeoCache? {
        val candidates = listOf(
            "https://ipwho.is/" to ("country_code" to "country"),
            "https://get.geojs.io/v1/ip/country.json" to ("country" to "name"),
        )
        for ((url, keys) in candidates) {
            val result = runCatching {
                val raw = downloadBoundedText(url, null, MAX_GEO_BYTES, geoClient)
                val obj = json.parseToJsonElement(raw).jsonObject
                if (obj["success"]?.jsonPrimitive?.content == "false") return@runCatching null
                val code = obj[keys.first]?.jsonPrimitive?.content?.trim()?.uppercase(Locale.US) ?: return@runCatching null
                if (code.length != 2 || !code.all { it in 'A'..'Z' }) return@runCatching null
                val name = obj[keys.second]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
                    ?: IptvChannelMeta.formatCountryLabel(code)
                IpGeoCache(countryCode = code, countryName = name, fetchedAtMs = System.currentTimeMillis())
            }.getOrNull()
            if (result != null) return result
        }
        return null
    }

    /**
     * Records a recently opened channel after any active player-launch window finishes,
     * keeping channel opening free of disk I/O and UI recomposition spikes.
     */
    private val recentQueueLock = Any()
    private val pendingRecentIds = ArrayDeque<String>()
    private var recentDrainJob: Job? = null

    fun scheduleRecent(channelId: String) {
        if (channelId.isBlank()) return
        synchronized(recentQueueLock) {
            pendingRecentIds.addLast(channelId)
            if (recentDrainJob?.isActive == true) return
            recentDrainJob = bgScope.launch {
                try {
                    while (true) {
                        IptvWorkScheduler.awaitIdleIfLaunching()
                        val nextId = synchronized(recentQueueLock) {
                            if (pendingRecentIds.isEmpty()) {
                                recentDrainJob = null
                                return@launch
                            }
                            pendingRecentIds.removeFirst()
                        }
                        runCatching { recordRecent(nextId) }
                    }
                } finally {
                    val self = currentCoroutineContext()[Job]
                    synchronized(recentQueueLock) {
                        if (recentDrainJob === self) {
                            recentDrainJob = null
                        }
                    }
                }
            }
        }
    }

    suspend fun recordRecent(channelId: String): Boolean {
        ensureLoaded()
        return stateMutex.withLock {
            val next = (listOf(channelId) + _recentIds.value.filterNot { it == channelId }).take(MAX_RECENTS)
            if (!persistStateSnapshot(_repos.value, _favoriteIds.value, next)) {
                return@withLock false
            }
            _recentIds.value = next
            true
        }
    }

    suspend fun refreshAll() {
        ensureLoaded()
        refreshMutex.withLock {
            _isRefreshing.value = true
            try {
                val snapshot = stateMutex.withLock {
                    _repos.value.filter { it.isVisible }.map { it to (repoGenerations[it.id] ?: 0L) }
                }
                val concurrencyLimit = Semaphore(MAX_CONCURRENT_REFRESHES)
                supervisorScope {
                    snapshot.map { (repo, gen) ->
                        async(IptvWorkScheduler.ioDispatcher) {
                            concurrencyLimit.withPermit {
                                refreshRepoInternal(repo, gen)
                            }
                        }
                    }.awaitAll()
                }
            } finally {
                _isRefreshing.value = false
            }
        }
    }

    suspend fun refreshRepo(repoId: String) {
        ensureLoaded()
        refreshMutex.withLock {
            val target = stateMutex.withLock {
                _repos.value.firstOrNull { it.id == repoId }?.let { it to (repoGenerations[it.id] ?: 0L) }
            } ?: return
            _isRefreshing.value = true
            try {
                refreshRepoInternal(target.first, target.second)
            } finally {
                _isRefreshing.value = false
            }
        }
    }

    private suspend fun refreshRepoInternal(repo: IptvRepo, generation: Long) {
        val emittedInitialBatch = AtomicBoolean(false)
        var tmpFull: File? = null
        var tmpPreview: File? = null
        try {
            val hasCache = withContext(IptvWorkScheduler.ioDispatcher) { cacheFileFor(repo.id).exists() }
            val hasInMemory = synchronized(channelPublishLock) { repo.id in channelsByRepo }
            val emitProgressive = repo.isVisible && !hasCache && !hasInMemory
            val fetchResult = withContext(IptvWorkScheduler.networkDispatcher) {
                when (repo.type) {
                    IptvRepoType.JSON_REPO -> fetchJsonRepo(repo)
                    IptvRepoType.M3U, IptvRepoType.XTREAM -> {
                        val parsed = fetchM3uStreaming(
                            url = repo.url,
                            repoId = repo.id,
                            repoName = repo.name,
                            userAgent = repo.userAgent,
                            client = iptvClient,
                            onInitialBatch = if (emitProgressive) {
                                { batch ->
                                    synchronized(channelPublishLock) {
                                        val isStillVisible = _repos.value.firstOrNull { it.id == repo.id }?.isVisible == true
                                        if (isStillVisible && (repoGenerations[repo.id] ?: 0L) == generation && repo.id !in channelsByRepo) {
                                            channelsByRepo[repo.id] = batch
                                            _channels.value = flattenVisibleChannelsLocked(_repos.value)
                                            emittedInitialBatch.set(true)
                                        }
                                    }
                                }
                            } else {
                                null
                            },
                        )
                        FetchResult(channels = parsed)
                    }
                }
            }
            // Pause briefly if a channel is actively launching so parsing/serialization never drops launch frames.
            IptvWorkScheduler.awaitIdleIfLaunching()
            // Serialize large JSON caches to temp files OUTSIDE stateMutex so UI actions stay instant.
            val fullTarget = cacheFileFor(repo.id)
            val previewTarget = previewCacheFileFor(repo.id)
            withContext(IptvWorkScheduler.ioDispatcher) {
                val previewSlice = fetchResult.channels.take(INITIAL_CHANNEL_SLICE)
                tmpFull = writeChannelsToTempFile(fullTarget, fetchResult.channels)
                tmpPreview = writeChannelsToTempFile(previewTarget, previewSlice)
            }
            stateMutex.withLock {
                // Discard stale fetch results if repo was deleted or reconfigured mid-request.
                val currentRepo = _repos.value.firstOrNull { it.id == repo.id } ?: return
                if ((repoGenerations[repo.id] ?: 0L) != generation) return
                val prevRepos = _repos.value
                val nextRepos = prevRepos.map {
                    if (it.id == currentRepo.id) {
                        val resolved = if (it.hasCustomName) it.name else fetchResult.resolvedName?.takeIf { n -> n.isNotBlank() } ?: it.name
                        it.copy(
                            name = resolved,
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
                withContext(NonCancellable) {
                    if (!persistStateSnapshot(nextRepos, _favoriteIds.value, _recentIds.value)) {
                        throw IOException("Could not save IPTV state")
                    }
                    try {
                        withContext(IptvWorkScheduler.ioDispatcher) {
                            fileWriteMutex.withLock {
                                tmpFull?.let { moveFileAtomic(it, fullTarget); tmpFull = null }
                                tmpPreview?.let { previewTmp ->
                                    runCatching { moveFileAtomic(previewTmp, previewTarget) }
                                        .onSuccess { tmpPreview = null }
                                        .onFailure { e ->
                                            logcat(LogPriority.WARN, e) { "Could not update IPTV preview cache for ${repo.name}" }
                                            runCatching { previewTarget.delete() }
                                        }
                                }
                            }
                        }
                    } catch (e: Exception) {
                        persistStateSnapshot(prevRepos, _favoriteIds.value, _recentIds.value)
                        throw e
                    }
                    synchronized(channelPublishLock) {
                        _repos.value = nextRepos
                        if (currentRepo.isVisible) {
                            channelsByRepo[repo.id] = fetchResult.channels
                            loadedFullRepoIds.add(repo.id)
                        } else {
                            channelsByRepo.remove(repo.id)
                            loadedFullRepoIds.remove(repo.id)
                        }
                        _channels.value = flattenVisibleChannelsLocked(nextRepos)
                    }
                }
            }
        } catch (e: CancellationException) {
            if (emittedInitialBatch.get()) {
                removeProvisionalBatch(repo.id, generation)
            }
            throw e
        } catch (e: OutOfMemoryError) {
            recordRefreshFailure(repo, generation, emittedInitialBatch.get(), "Playlist too large for available memory", e)
        } catch (e: Exception) {
            val safeMessage = IptvRepoUrlHelper.redactTextCredentials(
                e.message ?: "Failed to refresh playlist",
                password = repo.password,
                username = repo.username,
            )
            recordRefreshFailure(repo, generation, emittedInitialBatch.get(), safeMessage, e)
        } finally {
            tmpFull?.let { runCatching { it.delete() } }
            tmpPreview?.let { runCatching { it.delete() } }
        }
    }

    private suspend fun recordRefreshFailure(
        repo: IptvRepo,
        generation: Long,
        hadProvisionalBatch: Boolean,
        safeMessage: String,
        error: Throwable,
    ) {
        logcat(LogPriority.ERROR) { "IPTV refresh failed for ${repo.name} (${error::class.simpleName}): $safeMessage" }
        stateMutex.withLock {
            val hasCache = withContext(IptvWorkScheduler.ioDispatcher) { cacheFileFor(repo.id).exists() }
            synchronized(channelPublishLock) {
                if (hadProvisionalBatch && !hasCache && (repoGenerations[repo.id] ?: 0L) == generation && repo.id !in loadedFullRepoIds) {
                    channelsByRepo.remove(repo.id)
                    _channels.value = flattenVisibleChannelsLocked(_repos.value)
                }
            }
            if (_repos.value.none { it.id == repo.id } || (repoGenerations[repo.id] ?: 0L) != generation) return
            val nextRepos = _repos.value.map { if (it.id == repo.id) it.copy(lastError = safeMessage) else it }
            val persisted = runCatching { persistStateSnapshot(nextRepos, _favoriteIds.value, _recentIds.value) }
                .getOrDefault(false)
            if (!persisted) {
                logcat(LogPriority.WARN) { "Could not persist IPTV refresh error for ${repo.name}; surfacing error in memory" }
            }
            _repos.value = nextRepos
        }
    }

    private suspend fun removeProvisionalBatch(repoId: String, generation: Long) {
        withContext(NonCancellable) {
            stateMutex.withLock {
                val hasCache = withContext(IptvWorkScheduler.ioDispatcher) { cacheFileFor(repoId).exists() }
                if (hasCache) return@withLock
                synchronized(channelPublishLock) {
                    if ((repoGenerations[repoId] ?: 0L) == generation && repoId !in loadedFullRepoIds) {
                        channelsByRepo.remove(repoId)
                        _channels.value = flattenVisibleChannelsLocked(_repos.value)
                    }
                }
            }
        }
    }

    private suspend fun fetchJsonRepo(repo: IptvRepo): FetchResult {
        val rawJson = downloadBoundedText(repo.url, repo.userAgent, MAX_JSON_BYTES, iptvClient)
        val catalog = json.decodeFromString<IptvCatalogJson>(rawJson)
        val merged = ArrayList<IptvChannel>()
        val seenUrls = HashSet<String>()
        var nextNumber = 1
        catalog.playlists.take(MAX_CATALOG_PLAYLISTS).forEach { entry ->
            if (merged.size >= IptvM3uParser.DEFAULT_MAX_CHANNELS) return@forEach
            val playlistUrl = entry.url?.let { IptvRepoUrlHelper.normalizeHttpUrl(it) } ?: return@forEach
            val parsed = fetchM3uStreaming(
                url = playlistUrl,
                repoId = repo.id,
                repoName = if (repo.hasCustomName) repo.name else catalog.name?.takeIf { it.isNotBlank() } ?: repo.name,
                userAgent = entry.userAgent ?: repo.userAgent,
                client = publicOnlyCatalogClient,
                startingNumber = nextNumber,
                maxChannels = (IptvM3uParser.DEFAULT_MAX_CHANNELS - merged.size).coerceAtLeast(0),
            )
            val fallbackGroup = entry.category?.trim()?.takeIf { it.isNotEmpty() }
                ?: entry.name?.trim()?.takeIf { it.isNotEmpty() }
            parsed.forEach { channel ->
                if (seenUrls.add(channel.streamUrl)) {
                    val grouped = if (fallbackGroup != null && channel.groupTitle == "General") {
                        channel.copy(groupTitle = fallbackGroup)
                    } else {
                        channel
                    }
                    merged.add(grouped)
                    nextNumber++
                }
            }
        }
        val safeWebsite = catalog.website?.let { IptvRepoUrlHelper.normalizeHttpUrl(it) }
        return FetchResult(merged, catalog.name?.takeIf { it.isNotBlank() }, catalog.author?.takeIf { it.isNotBlank() }, safeWebsite)
    }

    private suspend fun fetchM3uStreaming(
        url: String,
        repoId: String,
        repoName: String,
        userAgent: String?,
        client: OkHttpClient,
        startingNumber: Int = 1,
        maxChannels: Int = IptvM3uParser.DEFAULT_MAX_CHANNELS,
        onInitialBatch: ((List<IptvChannel>) -> Unit)? = null,
    ): List<IptvChannel> {
        val headersBuilder = Headers.Builder()
        IptvRepoUrlHelper.sanitizeHeaderValue(userAgent)?.let { headersBuilder.add("User-Agent", it) }
        val request = GET(url, headers = headersBuilder.build(), cache = CacheControl.FORCE_NETWORK)
        return client.newCall(request).await().use { res ->
            if (!res.isSuccessful) throw IOException("HTTP ${res.code} while loading IPTV playlist")
            val limited = LimitedInputStream(res.body.byteStream(), MAX_PLAYLIST_BYTES)
            BufferedReader(InputStreamReader(limited, Charsets.UTF_8), 64 * 1024).use { reader ->
                IptvM3uParser.parse(
                    reader = reader,
                    repoId = repoId,
                    repoName = repoName,
                    defaultUserAgent = userAgent,
                    startingChannelNumber = startingNumber,
                    maxChannels = maxChannels,
                    initialBatchSize = if (onInitialBatch != null) INITIAL_CHANNEL_SLICE else 0,
                    onInitialBatch = onInitialBatch,
                )
            }
        }
    }

    private suspend fun downloadBoundedText(url: String, userAgent: String?, maxBytes: Int, client: OkHttpClient): String {
        val headersBuilder = Headers.Builder()
        IptvRepoUrlHelper.sanitizeHeaderValue(userAgent)?.let { headersBuilder.add("User-Agent", it) }
        val request = GET(url, headers = headersBuilder.build(), cache = CacheControl.FORCE_NETWORK)
        return client.newCall(request).await().use { res ->
            if (!res.isSuccessful) throw IOException("HTTP ${res.code} while loading IPTV playlist")
            res.body.byteStream().use { readUpTo(it, maxBytes) }.toString(Charsets.UTF_8)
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
            if (total > maxBytes) throw IOException("Playlist exceeds maximum allowed size (${maxBytes / (1024 * 1024)} MiB)")
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private class LimitedInputStream(input: InputStream, private val maxBytes: Int) : FilterInputStream(input) {
        private var total = 0L

        override fun read(): Int {
            val b = super.read()
            if (b != -1 && ++total > maxBytes) {
                throw IOException("Playlist exceeds maximum allowed size (${maxBytes / (1024 * 1024)} MiB)")
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val count = super.read(b, off, len)
            if (count > 0) {
                total += count
                if (total > maxBytes) {
                    throw IOException("Playlist exceeds maximum allowed size (${maxBytes / (1024 * 1024)} MiB)")
                }
            }
            return count
        }
    }

    private fun bumpGenerationLocked(repoId: String) {
        repoGenerations[repoId] = (repoGenerations[repoId] ?: 0L) + 1L
    }

    private fun readPrefsLocked(): Pair<IptvPreferencesState, Boolean> {
        if (!prefsFile.exists()) return IptvPreferencesState() to false
        return try {
            json.decodeFromString<IptvPreferencesState>(prefsFile.readText(Charsets.UTF_8)) to false
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Could not read IPTV preferences; preserving existing file" }
            IptvPreferencesState() to true
        }
    }

    private fun readStateLocked(): Pair<IptvUserState, Boolean> {
        if (!stateFile.exists()) return IptvUserState() to false
        return try {
            json.decodeFromString<IptvUserState>(stateFile.readText(Charsets.UTF_8)) to false
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Could not read IPTV state; preserving existing file" }
            IptvUserState() to true
        }
    }

    private suspend fun persistStateSnapshot(
        repos: List<IptvRepo>,
        favorites: Set<String>,
        recents: List<String>,
    ): Boolean {
        if (stateReadFailed) {
            logcat(LogPriority.WARN) { "Skipping IPTV state save to preserve unreadable state file" }
            return false
        }
        return try {
            val payload = json.encodeToString(IptvUserState(repos, favorites, recents, defaultsSeeded = defaultsSeeded))
            withContext(IptvWorkScheduler.ioDispatcher) { writeAtomic(stateFile, payload) }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Could not save IPTV state" }
            false
        }
    }

    private fun flattenVisibleChannelsLocked(repos: List<IptvRepo>): List<IptvChannel> {
        var total = 0
        for (repo in repos) {
            if (repo.isVisible) total += channelsByRepo[repo.id]?.size ?: 0
        }
        if (total == 0) return emptyList()
        val merged = ArrayList<IptvChannel>(total)
        for (repo in repos) {
            if (!repo.isVisible) continue
            channelsByRepo[repo.id]?.let { merged.addAll(it) }
        }
        return merged
    }

    private fun loadPreviewChannelsByRepoLocked(visibleRepos: List<IptvRepo>): Map<String, List<IptvChannel>> {
        val preview = LinkedHashMap<String, List<IptvChannel>>()
        var total = 0
        for (repo in visibleRepos) {
            val previewFile = previewCacheFileFor(repo.id)
            if (!previewFile.exists()) continue
            val slice = runCatching { readChannelsStream(previewFile) }.getOrNull() ?: continue
            if (slice.isNotEmpty()) {
                preview[repo.id] = slice
                total += slice.size
            }
            if (total >= INITIAL_CHANNEL_SLICE) break
        }
        return preview
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun readChannelsStream(file: File): List<IptvChannel> =
        BufferedInputStream(FileInputStream(file), 64 * 1024).use { input ->
            json.decodeFromStream<List<IptvChannel>>(input)
        }

    @OptIn(ExperimentalSerializationApi::class)
    private fun writeChannelsToTempFile(target: File, channels: List<IptvChannel>, syncDisk: Boolean = false): File {
        storageDir.mkdirs()
        val tmp = File.createTempFile("${target.name}.", ".tmp", target.parentFile)
        try {
            FileOutputStream(tmp).use { fos ->
                BufferedOutputStream(fos, 64 * 1024).use { bos ->
                    json.encodeToStream(channels, bos)
                    bos.flush()
                }
                if (syncDisk) fos.fd.sync()
            }
            return tmp
        } catch (e: Throwable) {
            tmp.delete()
            throw e
        }
    }

    private fun moveFileAtomic(tmp: File, target: File) {
        try {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun writeChannelsAtomic(target: File, channels: List<IptvChannel>, syncDisk: Boolean) {
        val tmp = writeChannelsToTempFile(target, channels, syncDisk)
        try {
            moveFileAtomic(tmp, target)
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    private fun cacheFileFor(repoId: String): File =
        File(storageDir, "cache_${repoId.replace(Regex("[^A-Za-z0-9_-]"), "_")}.json")

    private fun previewCacheFileFor(repoId: String): File =
        File(storageDir, "cache_${repoId.replace(Regex("[^A-Za-z0-9_-]"), "_")}_preview.json")

    private fun writeAtomic(target: File, content: String) {
        storageDir.mkdirs()
        val tmp = File.createTempFile("${target.name}.", ".tmp", target.parentFile)
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(content.toByteArray(Charsets.UTF_8))
                fos.fd.sync()
            }
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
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
        data class Updated(val repo: IptvRepo) : AddResult()
        data object InvalidUrl : AddResult()
        data object AlreadyExists : AddResult()
        data object StorageError : AddResult()
    }

    companion object {
        private const val MAX_PLAYLIST_BYTES = 25 * 1024 * 1024
        private const val MAX_JSON_BYTES = 2 * 1024 * 1024
        private const val MAX_CATALOG_PLAYLISTS = 20
        private const val MAX_CONCURRENT_REFRESHES = 2
        private const val MAX_RECENTS = 50
        private const val INITIAL_CHANNEL_SLICE = 120
        private const val MAX_GEO_BYTES = 64 * 1024
        private const val GEO_CACHE_TTL_MS = 24L * 60 * 60 * 1000
        private const val GEO_FAIL_BACKOFF_MS = 15L * 60 * 1000
    }
}

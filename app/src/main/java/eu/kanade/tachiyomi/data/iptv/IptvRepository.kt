package eu.kanade.tachiyomi.data.iptv

import android.content.Context
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.await
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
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
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.StringReader
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.concurrent.TimeUnit

class IptvRepository(
    context: Context,
    networkHelper: NetworkHelper,
    private val json: Json,
) {
    private val storageDir = File(context.filesDir, "iptv")
    private val stateFile = File(storageDir, "iptv_state.json")
    private val prefsFile = File(storageDir, "iptv_prefs.json")
    private val healthFile = File(storageDir, "iptv_health.json")
    private val healthMutex = Mutex()
    private val healthScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var scanJob: Job? = null
    private val geoMutex = Mutex()
    @Volatile private var lastGeoFailureMs: Long = 0L
    private val stateMutex = Mutex()
    private val refreshMutex = Mutex()
    private val repoGenerations = HashMap<String, Long>()

    // Isolated client: no WebView cookies, no shared cache, no debug header/URL logging.
    private val iptvClient: OkHttpClient = networkHelper.client.newBuilder()
        .cookieJar(CookieJar.NO_COOKIES)
        .cache(null)
        .apply {
            interceptors().removeAll { it is HttpLoggingInterceptor }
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
    private val _settings = MutableStateFlow(IptvFilterSettings())
    val settings: StateFlow<IptvFilterSettings> = _settings.asStateFlow()
    private val _geoInfo = MutableStateFlow<IpGeoCache?>(null)
    val geoInfo: StateFlow<IpGeoCache?> = _geoInfo.asStateFlow()
    private val _isDetectingLocation = MutableStateFlow(false)
    val isDetectingLocation: StateFlow<Boolean> = _isDetectingLocation.asStateFlow()
    private val _healthMap = MutableStateFlow<Map<String, IptvChannelHealth>>(emptyMap())
    val healthMap: StateFlow<Map<String, IptvChannelHealth>> = _healthMap.asStateFlow()
    private val _scanProgress = MutableStateFlow(IptvScanProgress())
    val scanProgress: StateFlow<IptvScanProgress> = _scanProgress.asStateFlow()
    private val healthChecker: IptvHealthChecker by lazy { IptvHealthChecker(iptvClient) }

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
                val prefs = readPrefsLocked()
                _settings.value = prefs.settings
                _geoInfo.value = prefs.geoCache
                _healthMap.value = readHealthLocked()
                userState.repos.forEach { repoGenerations[it.id] = 1L }
                loaded = true
            }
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
            persistStateSnapshot(nextRepos, _favoriteIds.value, _recentIds.value)
            _repos.value = nextRepos
            bumpGenerationLocked(repo.id)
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
            persistStateSnapshot(nextRepos, _favoriteIds.value, _recentIds.value)
            _repos.value = nextRepos
            bumpGenerationLocked(saved.id)
            saved to (existing != null)
        }
        refreshRepo(target.first.id)
        return if (target.second) AddResult.Updated(target.first) else AddResult.Success(target.first)
    }

    suspend fun deleteRepo(repoId: String) {
        ensureLoaded()
        stateMutex.withLock {
            val cachedIds = withContext(Dispatchers.IO) {
                val file = cacheFileFor(repoId)
                if (!file.exists()) emptySet()
                else runCatching { json.decodeFromString<List<IptvChannel>>(file.readText(Charsets.UTF_8)) }
                    .getOrNull()?.map { it.id }?.toSet().orEmpty()
            }
            val removedIds = _channels.value.filter { it.repoId == repoId }.map { it.id }.toSet() + cachedIds
            val nextRepos = _repos.value.filterNot { it.id == repoId }
            val nextFavorites = _favoriteIds.value - removedIds
            val nextRecents = _recentIds.value.filterNot { it in removedIds }
            if (removedIds.isNotEmpty()) {
                val cleaned = _healthMap.value - removedIds
                _healthMap.value = cleaned
                healthScope.launch { persistHealthSnapshot(cleaned) }
            }
            // Persist state BEFORE deleting cache so a failed save never leaves an empty restored repo.
            persistStateSnapshot(nextRepos, nextFavorites, nextRecents)
            _repos.value = nextRepos
            _favoriteIds.value = nextFavorites
            _recentIds.value = nextRecents
            _channels.value = _channels.value.filterNot { it.repoId == repoId }
            repoGenerations.remove(repoId)
            withContext(Dispatchers.IO) { cacheFileFor(repoId).delete() }
        }
    }

    suspend fun toggleRepoVisibility(repoId: String, isVisible: Boolean) {
        ensureLoaded()
        stateMutex.withLock {
            val nextRepos = _repos.value.map { if (it.id == repoId) it.copy(isVisible = isVisible) else it }
            persistStateSnapshot(nextRepos, _favoriteIds.value, _recentIds.value)
            _repos.value = nextRepos
            _channels.value = withContext(Dispatchers.IO) { loadCachedChannelsLocked(nextRepos) }
        }
    }

    suspend fun toggleFavorite(channelId: String) {
        ensureLoaded()
        stateMutex.withLock {
            val current = _favoriteIds.value
            val next = if (channelId in current) current - channelId else current + channelId
            persistStateSnapshot(_repos.value, next, _recentIds.value)
            _favoriteIds.value = next
        }
    }

    suspend fun updateSettings(transform: (IptvFilterSettings) -> IptvFilterSettings): Boolean {
        ensureLoaded()
        return stateMutex.withLock {
            val next = transform(_settings.value)
            try {
                // Keep disk write + in-memory publish atomic against caller cancellation.
                withContext(NonCancellable + Dispatchers.IO) {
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
     * Launches a non-blocking, prioritized two-stage health & HLS resolution scan.
     * Priority channels (favorites, recents, active category/repo) run first so users see
     * working vs dead indicators within seconds even on 25,000+ channel playlists.
     */
    fun startHealthScan(orderedChannels: List<IptvChannel>, force: Boolean = false) {
        if (orderedChannels.isEmpty()) return
        if (!force && scanJob?.isActive == true) return
        scanJob?.cancel()
        scanJob = healthScope.launch {
            ensureLoaded()
            val snapshot = _healthMap.value
            val merged = HashMap(snapshot)
            var dirtyBatches = 0
            try {
                healthChecker.scanBatch(orderedChannels, snapshot, force) { updates, progress ->
                    if (updates.isNotEmpty()) {
                        merged.putAll(updates)
                        _healthMap.value = HashMap(merged)
                        dirtyBatches++
                    }
                    _scanProgress.value = progress
                    if (dirtyBatches >= 4 || (!progress.isScanning && dirtyBatches > 0)) {
                        dirtyBatches = 0
                        val toPersist = HashMap(merged)
                        healthScope.launch { persistHealthSnapshot(toPersist) }
                    }
                }
            } catch (e: CancellationException) {
                _scanProgress.value = _scanProgress.value.copy(isScanning = false)
                throw e
            } finally {
                if (dirtyBatches > 0) persistHealthSnapshot(HashMap(merged))
            }
        }
    }

    fun cancelHealthScan() {
        scanJob?.cancel()
        scanJob = null
        _scanProgress.value = _scanProgress.value.copy(isScanning = false)
    }

    /**
     * Stores actual decoded resolution and video bitrate measured by MPV during live playback.
     * Playback measurements override name-based tags and unverified manifest hints.
     */
    suspend fun recordPlaybackMetrics(channelId: String, height: Int, bitrateKbps: Int) {
        if (channelId.isBlank() || height <= 0) return
        ensureLoaded()
        healthMutex.withLock {
            val current = _healthMap.value
            val prev = current[channelId]
            val updated = IptvChannelHealth(
                status = if (prev?.status == IptvHealthStatus.SLOW) IptvHealthStatus.SLOW else IptvHealthStatus.ONLINE,
                latencyMs = prev?.latencyMs ?: 0,
                checkedAtMs = System.currentTimeMillis(),
                measuredHeight = height,
                measuredBitrateKbps = bitrateKbps.coerceAtLeast(0),
                isPlaybackVerified = true,
                httpCode = prev?.httpCode ?: 200,
            )
            val next = HashMap(current).apply { put(channelId, updated) }
            _healthMap.value = next
            persistHealthSnapshot(next)
        }
    }

    private fun readHealthLocked(): Map<String, IptvChannelHealth> {
        if (!healthFile.exists()) return emptyMap()
        return runCatching {
            json.decodeFromString<Map<String, IptvChannelHealth>>(healthFile.readText(Charsets.UTF_8))
        }.getOrElse { emptyMap() }
    }

    private suspend fun persistHealthSnapshot(snapshot: Map<String, IptvChannelHealth>) {
        healthMutex.withLock {
            runCatching {
                val payload = json.encodeToString(snapshot)
                withContext(NonCancellable + Dispatchers.IO) { writeAtomic(healthFile, payload) }
            }.onFailure { e -> logcat(LogPriority.WARN, e) { "Could not save IPTV health cache" } }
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
            val detected = withContext(Dispatchers.IO) { fetchCountryOnlyGeo() }
            if (detected == null) {
                lastGeoFailureMs = System.currentTimeMillis()
                return
            }
            lastGeoFailureMs = 0L
            stateMutex.withLock {
                withContext(NonCancellable + Dispatchers.IO) {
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

    suspend fun recordRecent(channelId: String) {
        ensureLoaded()
        stateMutex.withLock {
            val next = (listOf(channelId) + _recentIds.value.filterNot { it == channelId }).take(MAX_RECENTS)
            persistStateSnapshot(_repos.value, _favoriteIds.value, next)
            _recentIds.value = next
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
                snapshot.forEach { (repo, gen) -> refreshRepoInternal(repo, gen) }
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
        try {
            val fetchResult = withContext(Dispatchers.IO) {
                when (repo.type) {
                    IptvRepoType.JSON_REPO -> fetchJsonRepo(repo)
                    IptvRepoType.M3U, IptvRepoType.XTREAM -> {
                        val parsed = fetchM3u(repo.url, repo.id, repo.name, repo.userAgent, iptvClient)
                        FetchResult(channels = parsed)
                    }
                }
            }
            stateMutex.withLock {
                // Discard stale fetch results if repo was deleted or reconfigured mid-request.
                val currentRepo = _repos.value.firstOrNull { it.id == repo.id } ?: return
                if ((repoGenerations[repo.id] ?: 0L) != generation) return
                val nextRepos = _repos.value.map {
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
                withContext(Dispatchers.IO) {
                    writeAtomic(cacheFileFor(repo.id), json.encodeToString(fetchResult.channels))
                }
                persistStateSnapshot(nextRepos, _favoriteIds.value, _recentIds.value)
                _repos.value = nextRepos
                _channels.value = withContext(Dispatchers.IO) { loadCachedChannelsLocked(nextRepos) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val safeMessage = IptvRepoUrlHelper.redactTextCredentials(
                e.message ?: "Failed to refresh playlist",
                password = repo.password,
                username = repo.username,
            )
            logcat(LogPriority.ERROR) { "IPTV refresh failed for ${repo.name} (${e::class.simpleName}): $safeMessage" }
            stateMutex.withLock {
                if (_repos.value.none { it.id == repo.id } || (repoGenerations[repo.id] ?: 0L) != generation) return
                val nextRepos = _repos.value.map { if (it.id == repo.id) it.copy(lastError = safeMessage) else it }
                runCatching { persistStateSnapshot(nextRepos, _favoriteIds.value, _recentIds.value) }
                _repos.value = nextRepos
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
            val parsed = fetchM3u(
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

    private suspend fun fetchM3u(
        url: String,
        repoId: String,
        repoName: String,
        userAgent: String?,
        client: OkHttpClient,
        startingNumber: Int = 1,
        maxChannels: Int = IptvM3uParser.DEFAULT_MAX_CHANNELS,
    ): List<IptvChannel> {
        val text = downloadBoundedText(url, userAgent, MAX_PLAYLIST_BYTES, client)
        return BufferedReader(StringReader(text)).use { reader ->
            IptvM3uParser.parse(reader, repoId, repoName, userAgent, startingNumber, maxChannels)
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

    private fun bumpGenerationLocked(repoId: String) {
        repoGenerations[repoId] = (repoGenerations[repoId] ?: 0L) + 1L
    }

    private fun readPrefsLocked(): IptvPreferencesState {
        if (!prefsFile.exists()) return IptvPreferencesState()
        return runCatching {
            json.decodeFromString<IptvPreferencesState>(prefsFile.readText(Charsets.UTF_8))
        }.getOrElse { IptvPreferencesState() }
    }

    private suspend fun persistPrefsSnapshot(settings: IptvFilterSettings, geo: IpGeoCache?) {
        val payload = json.encodeToString(IptvPreferencesState(settings, geo))
        withContext(Dispatchers.IO) { writeAtomic(prefsFile, payload) }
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

    private suspend fun persistStateSnapshot(
        repos: List<IptvRepo>,
        favorites: Set<String>,
        recents: List<String>,
    ) {
        val payload = json.encodeToString(IptvUserState(repos, favorites, recents))
        withContext(Dispatchers.IO) { writeAtomic(stateFile, payload) }
    }

    private fun loadCachedChannelsLocked(repos: List<IptvRepo>): List<IptvChannel> {
        val merged = ArrayList<IptvChannel>()
        repos.filter { it.isVisible }.forEach { repo ->
            val file = cacheFileFor(repo.id)
            if (!file.exists()) return@forEach
            runCatching { json.decodeFromString<List<IptvChannel>>(file.readText(Charsets.UTF_8)) }
                .onSuccess { merged.addAll(it) }
                .onFailure { e -> logcat(LogPriority.WARN, e) { "Failed to read cached channels for ${repo.name}" } }
        }
        return merged
    }

    private fun cacheFileFor(repoId: String): File =
        File(storageDir, "cache_${repoId.replace(Regex("[^A-Za-z0-9_-]"), "_")}.json")

    private fun writeAtomic(target: File, content: String) {
        storageDir.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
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
    }

    companion object {
        private const val MAX_PLAYLIST_BYTES = 25 * 1024 * 1024
        private const val MAX_JSON_BYTES = 2 * 1024 * 1024
        private const val MAX_CATALOG_PLAYLISTS = 20
        private const val MAX_RECENTS = 50
        private const val MAX_GEO_BYTES = 64 * 1024
        private const val GEO_CACHE_TTL_MS = 24L * 60 * 60 * 1000
        private const val GEO_FAIL_BACKOFF_MS = 15L * 60 * 1000
    }
}

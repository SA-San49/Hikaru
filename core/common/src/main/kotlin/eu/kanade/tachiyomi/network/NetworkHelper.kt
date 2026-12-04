package eu.kanade.tachiyomi.network

import android.content.Context
import eu.kanade.tachiyomi.network.interceptor.CloudflareInterceptor
import eu.kanade.tachiyomi.network.interceptor.IgnoreGzipInterceptor
import eu.kanade.tachiyomi.network.interceptor.UncaughtExceptionInterceptor
import eu.kanade.tachiyomi.network.interceptor.UserAgentInterceptor
import okhttp3.Cache
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.brotli.BrotliInterceptor
import okhttp3.logging.HttpLoggingInterceptor
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/* SY --> */
open /* SY <-- */ class NetworkHelper(
    private val context: Context,
    private val preferences: NetworkPreferences,
    // SY -->
    val isDebugBuild: Boolean,
    // SY <--
) {

    /* SY --> */
    open /* SY <-- */val cookieJar = AndroidCookieJar()

    private val sharedCache: Cache by lazy {
        Cache(
            directory = File(context.cacheDir, "network_cache"),
            maxSize = NETWORK_CACHE_SIZE_BYTES,
        )
    }

    private val sharedConnectionPool: ConnectionPool by lazy {
        ConnectionPool(POOL_MAX_IDLE_CONNECTIONS, POOL_KEEP_ALIVE_MINUTES, TimeUnit.MINUTES)
    }

    private val sharedDispatcher: Dispatcher by lazy {
        Dispatcher().apply {
            maxRequests = DEFAULT_MAX_REQUESTS
            maxRequestsPerHost = DEFAULT_MAX_REQUESTS_PER_HOST
        }
    }

    /**
     * Dedicated bounded dispatcher for cover/image fetching (Coil).
     * Isolates image downloads from critical API/HTML/episode/hoster calls so thumbnail grids
     * cannot starve extension navigation or video startup on slow/VPN networks, and lets
     * top-row visible covers finish progressively instead of all competing at once.
     */
    val imageDispatcher: Dispatcher by lazy {
        Dispatcher().apply {
            maxRequests = IMAGE_MAX_REQUESTS
            maxRequestsPerHost = IMAGE_MAX_REQUESTS_PER_HOST
        }
    }

    private val sharedDns: CachingDns by lazy {
        val bootstrapBuilder = OkHttpClient.Builder()
            .cache(sharedCache)
            .connectionPool(sharedConnectionPool)
            .fastFallback(true)
        applyDohProvider(bootstrapBuilder)
        CachingDns(bootstrapBuilder.build().dns)
    }

    private val cloudflareInterceptor: CloudflareInterceptor by lazy {
        CloudflareInterceptor(context, cookieJar, ::defaultUserAgentProvider)
    }

    /* SY --> */
    open /* SY <-- */val client: OkHttpClient =
        // KMK -->
        clientWithTimeOut()

    /**
     * Dedicated Coil/image client sharing DNS cache, TLS/HTTP2 connection pool, and cookies
     * with [client], but using [imageDispatcher] for priority isolation.
     */
    val imageClient: OkHttpClient by lazy {
        client.newBuilder()
            .dispatcher(imageDispatcher)
            .build()
    }

    /**
     * Specialized client for high-performance downloading.
     * Mimics 1DM+/ADM by allowing many concurrent connections to the same host.
     */
    val downloadClient: OkHttpClient by lazy {
        client.newBuilder()
            .dispatcher(
                Dispatcher().apply {
                    maxRequests = DOWNLOAD_MAX_REQUESTS
                    maxRequestsPerHost = DOWNLOAD_MAX_REQUESTS_PER_HOST
                },
            )
            .connectionPool(ConnectionPool(DOWNLOAD_POOL_CONNECTIONS, POOL_KEEP_ALIVE_MINUTES, TimeUnit.MINUTES))
            .connectTimeout(DOWNLOAD_CONNECT_TIMEOUT_SECS, TimeUnit.SECONDS)
            .readTimeout(DOWNLOAD_READ_TIMEOUT_SECS, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    /**
     * Timeout in unit of seconds.
     */
    fun clientWithTimeOut(
        connectTimeout: Long = DEFAULT_CONNECT_TIMEOUT_SECS,
        readTimeout: Long = DEFAULT_READ_TIMEOUT_SECS,
        callTimeout: Long = DEFAULT_CALL_TIMEOUT_SECS,
        // KMK <--
    ): OkHttpClient = run {
        val builder = OkHttpClient.Builder()
            .fastFallback(true)
            .retryOnConnectionFailure(true)
            .dns(sharedDns)
            .dispatcher(sharedDispatcher)
            .connectionPool(sharedConnectionPool)
            .cookieJar(cookieJar)
            // KMK -->
            .connectTimeout(connectTimeout, TimeUnit.SECONDS)
            .readTimeout(readTimeout, TimeUnit.SECONDS)
            .callTimeout(callTimeout, TimeUnit.SECONDS)
            // KMK <--
            .cache(sharedCache)
            .addInterceptor(UncaughtExceptionInterceptor())
            .addInterceptor(UserAgentInterceptor(::defaultUserAgentProvider))
            .addNetworkInterceptor(IgnoreGzipInterceptor())
            .addNetworkInterceptor(BrotliInterceptor)

        if (isDebugBuild) {
            val httpLoggingInterceptor = HttpLoggingInterceptor().apply {
                level = HttpLoggingInterceptor.Level.HEADERS
            }
            builder.addNetworkInterceptor(httpLoggingInterceptor)
        }

        builder.addInterceptor(cloudflareInterceptor)
        builder.build()
    }

    private fun applyDohProvider(builder: OkHttpClient.Builder) {
        when (preferences.dohProvider().get()) {
            PREF_DOH_CLOUDFLARE -> builder.dohCloudflare()
            PREF_DOH_GOOGLE -> builder.dohGoogle()
            PREF_DOH_ADGUARD -> builder.dohAdGuard()
            PREF_DOH_QUAD9 -> builder.dohQuad9()
            PREF_DOH_ALIDNS -> builder.dohAliDNS()
            PREF_DOH_DNSPOD -> builder.dohDNSPod()
            PREF_DOH_360 -> builder.doh360()
            PREF_DOH_QUAD101 -> builder.dohQuad101()
            PREF_DOH_MULLVAD -> builder.dohMullvad()
            PREF_DOH_CONTROLD -> builder.dohControlD()
            PREF_DOH_NJALLA -> builder.dohNajalla()
            PREF_DOH_SHECAN -> builder.dohShecan()
            PREF_DOH_LIBREDNS -> builder.dohLibreDNS()
        }
    }

    // KMK <--

    /**
     * @deprecated Since extension-lib 1.5
     */
    @Deprecated("The regular client handles Cloudflare by default", ReplaceWith("client"))
    @Suppress("UNUSED")
    /* SY --> */
    open /* SY <-- */val cloudflareClient: OkHttpClient
        get() = client

    fun defaultUserAgentProvider() = preferences.defaultUserAgent().get().trim()

    /**
     * Simple download function for general use (e.g. app updates).
     * Not multi-threaded or resumable, but handles progress via listener.
     */
    fun downloadFile(url: String, outputFile: File, progressListener: ProgressListener) {
        val request = Request.Builder().url(url).build()
        client.newCachelessCallWithProgress(request, progressListener).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Unexpected response code: ${response.code}")
            val body = response.body ?: throw IOException("Empty response body")
            outputFile.outputStream().use { output ->
                body.byteStream().copyTo(output)
            }
        }
    }

    companion object {
        private const val NETWORK_CACHE_SIZE_BYTES = 25L * 1024L * 1024L // 25 MiB
        private const val POOL_MAX_IDLE_CONNECTIONS = 64
        private const val POOL_KEEP_ALIVE_MINUTES = 5L
        private const val DEFAULT_MAX_REQUESTS = 128
        private const val DEFAULT_MAX_REQUESTS_PER_HOST = 32
        private const val IMAGE_MAX_REQUESTS = 16
        private const val IMAGE_MAX_REQUESTS_PER_HOST = 4
        private const val DOWNLOAD_MAX_REQUESTS = 512
        private const val DOWNLOAD_MAX_REQUESTS_PER_HOST = 64
        private const val DOWNLOAD_POOL_CONNECTIONS = 256
        private const val DEFAULT_CONNECT_TIMEOUT_SECS = 30L
        private const val DEFAULT_READ_TIMEOUT_SECS = 30L
        private const val DEFAULT_CALL_TIMEOUT_SECS = 120L
        private const val DOWNLOAD_CONNECT_TIMEOUT_SECS = 30L
        private const val DOWNLOAD_READ_TIMEOUT_SECS = 60L
    }
}

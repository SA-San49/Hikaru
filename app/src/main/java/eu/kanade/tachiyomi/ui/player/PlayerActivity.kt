/*
 * Copyright 2024 Abdallah Mehiz
 * https://github.com/abdallahmehiz/mpvKt
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

/**
 * Code is a mix between PlayerActivity from mpvKt and the former
 * PlayerActivity from Aniyomi.
 */

package eu.kanade.tachiyomi.ui.player

import android.annotation.SuppressLint
import android.app.PictureInPictureParams
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.AssetManager
import android.content.res.Configuration
import android.graphics.Rect
import android.media.AudioManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.os.Environment
import android.os.PowerManager
import android.os.Process
import eu.kanade.tachiyomi.data.iptv.IptvWorkScheduler
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import android.util.Rational
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import androidx.activity.addCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import tachiyomi.presentation.core.util.collectAsState as collectAsStatePref
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import androidx.media.AudioAttributesCompat
import androidx.media.AudioFocusRequestCompat
import androidx.media.AudioManagerCompat
import com.hippo.unifile.UniFile
import eu.kanade.domain.connections.service.ConnectionsPreferences
import eu.kanade.domain.ui.UiPreferences
import eu.kanade.presentation.theme.DynamicTachiyomiTheme
import eu.kanade.presentation.theme.TachiyomiTheme
import eu.kanade.tachiyomi.animesource.model.ChapterType
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SerializableHoster.Companion.serialize
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.data.iptv.IptvHttpProxy
import eu.kanade.tachiyomi.data.iptv.IptvLatencyProfile
import kotlinx.coroutines.Job
import eu.kanade.tachiyomi.data.connections.discord.DiscordRPCService
import eu.kanade.tachiyomi.data.connections.discord.PlayerData
import eu.kanade.tachiyomi.data.notification.NotificationReceiver
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.data.telegram.Td
import eu.kanade.tachiyomi.data.telegram.TelegramCatalogueSource
import eu.kanade.tachiyomi.data.player.service.HttpServerService
import eu.kanade.tachiyomi.data.torrentServer.service.TorrentServerService
import eu.kanade.tachiyomi.databinding.PlayerLayoutBinding
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.NetworkPreferences
import eu.kanade.tachiyomi.source.isNsfw
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.torrentServer.TorrentServerApi
import eu.kanade.tachiyomi.torrentServer.TorrentServerUtils
import eu.kanade.tachiyomi.ui.base.activity.BaseActivity
import eu.kanade.tachiyomi.ui.player.controls.PlayerControls
import eu.kanade.tachiyomi.ui.player.settings.AdvancedPlayerPreferences
import eu.kanade.tachiyomi.ui.player.settings.AudioPreferences
import eu.kanade.tachiyomi.ui.player.settings.DecoderPreferences
import eu.kanade.tachiyomi.ui.player.settings.GesturePreferences
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import eu.kanade.tachiyomi.ui.player.utils.ChapterUtils.Companion.getStringRes
import eu.kanade.tachiyomi.util.system.powerManager
import eu.kanade.tachiyomi.util.system.toShareIntent
import eu.kanade.tachiyomi.util.system.toast
import `is`.xyz.mpv.MPVLib
import okhttp3.Headers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.Json
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import logcat.LogPriority
import tachiyomi.domain.anime.model.asAnimeCover
import tachiyomi.core.common.i18n.stringResource
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.launchNonCancellable
import tachiyomi.core.common.util.lang.launchUI
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.custombuttons.model.CustomButton
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Calendar
import kotlin.math.ceil
import kotlin.math.floor

import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.util.storage.DiskUtil
import uy.kohesive.injekt.injectLazy

class PlayerActivity : BaseActivity() {
    internal val viewModel by viewModels<PlayerViewModel>(factoryProducer = { PlayerViewModelProviderFactory(this) })
    private val downloadManager: DownloadManager by injectLazy()
    private val downloadProvider: DownloadProvider by injectLazy()
    private val binding by lazy { PlayerLayoutBinding.inflate(layoutInflater) }
    private val playerObserver by lazy { PlayerObserver(this) }
    val player by lazy { binding.player }
    val windowInsetsController by lazy { WindowCompat.getInsetsController(window, window.decorView) }
    val audioManager by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    private var lastThermalStatus: Int = -1
    private val thermalListener = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        PowerManager.OnThermalStatusChangedListener { status ->
            if (status >= 3 && status != lastThermalStatus) { // 3 = PowerManager.THERMAL_STATUS_THROTTLING
                lastThermalStatus = status
                player.checkAdaptiveScaling(Long.MAX_VALUE) // Force check on thermal event
            }
        }
    } else {
        null
    }

    private var mediaSession: MediaSession? = null
    private val gesturePreferences: GesturePreferences by lazy { viewModel.gesturePreferences }
    private val playerPreferences: PlayerPreferences by lazy { viewModel.playerPreferences }
    private val audioPreferences: AudioPreferences = Injekt.get()
    private val decoderPreferences: DecoderPreferences = Injekt.get()
    private val advancedPlayerPreferences: AdvancedPlayerPreferences = Injekt.get()
    private val networkPreferences: NetworkPreferences = Injekt.get()
    private val networkHelper: NetworkHelper = Injekt.get()
    private val storageManager: StorageManager = Injekt.get()

    // Cast -->
    val castManager: CastManager by lazy { CastManager(this, Injekt.get()) }
    // <-- Cast

    private var audioFocusRequest: AudioFocusRequestCompat? = null
    private var restoreAudioFocus: () -> Unit = {}

    private var pipRect: Rect? = null
    val isPipSupportedAndEnabled by lazy {
        packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE) &&
            playerPreferences.enablePip().get()
    }

    private var pipReceiver: BroadcastReceiver? = null
    private val httpServerLock = Any()
    private val videoLoadLock = Any()
    private val durationPollJob = AtomicReference<Job?>(null)
    private var appliedHttpOptions = false
    private val tgScaleLock = Any()
    private var tgScaleActive = false
    private var httpServerLease: HttpServerService.Lease? = null
    private var httpServerRequestVersion: Long = 0L
    private var videoLoadVersion: Long = 0L
    private var currentHttpServerVideo: Video? = null
    private var currentHttpServerOriginalVideo: Video? = null
    private var pendingHttpServerVideo: Pair<Video, Long?>? = null

    val isTv by lazy {
        packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        var initialized = false
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                viewModel.pause()
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    companion object {
        private val SAFE_METADATA_MPV_OPTIONS = setOf(
            "user-agent",
            "referrer",
            "http-header-fields",
            "network-timeout",
            "force-seekable",
            "correct-pts",
            "video-aspect-override",
            "demuxer-max-bytes",
            "demuxer-readahead-secs",
            "cache",
            "cache-secs",
            "hwdec",
            "audio-delay",
            "sub-delay",
            "volume",
            "speed",
        )
        private const val EXTRA_DIRECT_URL = "directUrl"
        private const val EXTRA_DIRECT_TITLE = "directTitle"
        private const val EXTRA_DIRECT_SOURCE = "directSource"
        private const val EXTRA_DIRECT_HEADERS = "directHeaders"
        private const val EXTRA_DIRECT_WIDTH = "directWidth"
        private const val EXTRA_DIRECT_HEIGHT = "directHeight"
        private const val EXTRA_DIRECT_IPTV = "directIptv"
        private const val EXTRA_DIRECT_LIVE = "directLive"
        private const val EXTRA_DIRECT_LATENCY = "directIptvLatency"
        private const val MAX_LIVE_RECONNECT_ATTEMPTS = 2
        private const val EXTRA_DIRECT_AUTO_RECONNECT = "directIptvReconnect"
        private const val EXTRA_DIRECT_LIVE_CATCHUP = "directIptvCatchUp"
        private const val EXTRA_DIRECT_HWDEC = "directIptvHwDec"
        private const val EXTRA_DIRECT_CHANNEL_ID = "directIptvChannelId"
        private const val DURATION_POLL_ATTEMPTS = 15
        private const val DURATION_POLL_DELAY_MS = 300L
        private const val SHORT_DURATION_RECHECK_SECS = 30.0
        private const val TG_SCALE_LABEL = "@tg_scale"
        private const val TG_PROBE_ATTEMPTS = 15
        private const val TG_PROBE_DELAY_MS = 200L
        private const val ANISKIP_DURATION_POLL_ATTEMPTS = 8
        private const val ANISKIP_DURATION_POLL_DELAY_MS = 200L
        private val IMAGE_TRACK_CODECS = setOf("mjpeg", "png", "webp", "gif", "bmp", "tiff")

        fun newIntent(
            context: Context,
            animeId: Long?,
            episodeId: Long?,
            hostList: List<Hoster>? = null,
            hostIndex: Int? = null,
            vidIndex: Int? = null,
        ): Intent {
            return Intent(context, PlayerActivity::class.java).apply {
                putExtra("animeId", animeId)
                putExtra("episodeId", episodeId)
                hostIndex?.let { putExtra("hostIndex", it) }
                vidIndex?.let { putExtra("vidIndex", it) }
                hostList?.let { putExtra("hostList", it.serialize()) }
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
        }

        fun newDirectIntent(
            context: Context,
            title: String,
            videoUrl: String,
            sourceLabel: String = "Telegram",
            headers: Map<String, String> = emptyMap(),
            width: Int = 0,
            height: Int = 0,
            isIptv: Boolean = false,
            isLiveStream: Boolean = false,
            iptvLatencyProfile: String = IptvLatencyProfile.BALANCED.name,
            iptvAutoReconnect: Boolean = true,
            iptvLiveCatchUp: Boolean = true,
            iptvPreferHwDec: Boolean = true,
            iptvChannelId: String? = null,
        ): Intent {
            return Intent(context, PlayerActivity::class.java).apply {
                putExtra(EXTRA_DIRECT_URL, videoUrl)
                putExtra(EXTRA_DIRECT_TITLE, title)
                putExtra(EXTRA_DIRECT_SOURCE, sourceLabel)
                putExtra(EXTRA_DIRECT_WIDTH, width)
                putExtra(EXTRA_DIRECT_HEIGHT, height)
                putExtra(EXTRA_DIRECT_IPTV, isIptv || isLiveStream)
                putExtra(EXTRA_DIRECT_LIVE, isLiveStream)
                putExtra(EXTRA_DIRECT_LATENCY, iptvLatencyProfile)
                putExtra(EXTRA_DIRECT_AUTO_RECONNECT, iptvAutoReconnect)
                putExtra(EXTRA_DIRECT_LIVE_CATCHUP, iptvLiveCatchUp)
                putExtra(EXTRA_DIRECT_HWDEC, iptvPreferHwDec)
                iptvChannelId?.let { putExtra(EXTRA_DIRECT_CHANNEL_ID, it) }
                if (headers.isNotEmpty()) {
                    putStringArrayListExtra(
                        EXTRA_DIRECT_HEADERS,
                        ArrayList(headers.entries.map { (k, v) -> "$k\t$v" }),
                    )
                }
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
        }
    }

    // AM (CONNECTIONS) -->
    private val connectionsPreferences: ConnectionsPreferences = Injekt.get()
    private var iptvLatencyProfile: IptvLatencyProfile = IptvLatencyProfile.BALANCED
    private var iptvAutoReconnect: Boolean = true
    private var iptvLiveCatchUp: Boolean = true
    private var iptvPreferHwDec: Boolean = true
    private var iptvChannelId: String? = null
    private val mpvControlExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(
            {
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_LESS_FAVORABLE) }
                runnable.run()
            },
            "hikaru-mpv-ctrl",
        ).apply {
            isDaemon = true
        }
    }
    private val mpvControlDispatcher = mpvControlExecutor.asCoroutineDispatcher()
    @Volatile private var lastKnownPaused: Boolean = false
    @Volatile private var iptvSessionEntered: Boolean = false
    @Volatile private var iptvMetricsJob: Job? = null
    @Volatile private var iptvCatchUpJob: Job? = null
    private val iptvCatchUpLock = Any()
    private val iptvCatchUpSeq = AtomicLong(0L)
    @Volatile private var iptvCatchingUp: Boolean = false
    @Volatile private var iptvBaseSpeed: Double = 1.0
    private var iptvSavedMpvProps: MutableMap<String, String>? = null
    @Volatile private var iptvLivePropsApplied: Boolean = false
    @Volatile private var iptvReconnectAttempts: Int = 0
    private val proxySessionLock = Any()
    @Volatile private var iptvProxySessionId: String? = null
    @Volatile private var iptvDirectFallbackUsed: Boolean = false
    @Volatile private var iptvLastVideoUrl: String? = null
    private val playerLoadSeq = AtomicLong(0L)
    @Volatile private var hasUnpausedSinceLoad: Boolean = false
    @Volatile private var lastMpvKeyEventMs: Long = 0L
    @Volatile private var iptvWatchdogJob: Job? = null
    @Volatile private var iptvStableJob: Job? = null
    // <-- AM (CONNECTIONS)


    private fun handleDirectVideoIntent(intent: Intent): Boolean {
        val directUrl = intent.getStringExtra(EXTRA_DIRECT_URL)
        if (directUrl.isNullOrBlank()) return false
        val directTitle = intent.getStringExtra(EXTRA_DIRECT_TITLE).orEmpty().ifBlank { "Video" }
        val directSource = intent.getStringExtra(EXTRA_DIRECT_SOURCE).orEmpty().ifBlank { "Telegram" }
        val directWidth = intent.getIntExtra(EXTRA_DIRECT_WIDTH, 0)
        val directHeight = intent.getIntExtra(EXTRA_DIRECT_HEIGHT, 0)
        val isLiveStream = intent.getBooleanExtra(EXTRA_DIRECT_LIVE, false)
        val isIptv = intent.getBooleanExtra(EXTRA_DIRECT_IPTV, isLiveStream)
        if (isIptv || isLiveStream) {
            IptvWorkScheduler.markPlayerLaunching()
            if (!iptvSessionEntered) {
                iptvSessionEntered = true
                IptvWorkScheduler.enterPlayerSession()
            }
        }
        val latencyName = intent.getStringExtra(EXTRA_DIRECT_LATENCY)
        iptvLatencyProfile = IptvLatencyProfile.entries.firstOrNull { it.name == latencyName } ?: IptvLatencyProfile.BALANCED
        iptvAutoReconnect = intent.getBooleanExtra(EXTRA_DIRECT_AUTO_RECONNECT, true)
        iptvLiveCatchUp = intent.getBooleanExtra(EXTRA_DIRECT_LIVE_CATCHUP, true)
        iptvPreferHwDec = intent.getBooleanExtra(EXTRA_DIRECT_HWDEC, true)
        iptvChannelId = intent.getStringExtra(EXTRA_DIRECT_CHANNEL_ID)
        val headerLines = intent.getStringArrayListExtra(EXTRA_DIRECT_HEADERS).orEmpty()
        val headersBuilder = Headers.Builder()
        headerLines.forEach { line ->
            val tab = line.indexOf("\t")
            if (tab > 0) {
                runCatching {
                    headersBuilder.add(line.substring(0, tab), line.substring(tab + 1))
                }
            }
        }
        val builtHeaders = headersBuilder.build()
        val videos = if (isIptv) {
            listOf(
                Video(
                    videoUrl = directUrl,
                    videoTitle = if (isLiveStream) "Live" else "VOD",
                    headers = builtHeaders.takeIf { it.size > 0 },
                ),
            )
        } else {
            Td.buildQualityVideos(
                baseUrl = directUrl,
                width = directWidth,
                height = directHeight,
                headers = builtHeaders,
                displayShortSide = Td.displayShortSide(this),
            )
        }
        viewModel.initDirectVideo(
            title = directTitle,
            sourceLabel = directSource,
            videos = videos,
            isIptv = isIptv,
            isLiveStream = isLiveStream,
        )
        iptvReconnectAttempts = 0
        iptvDirectFallbackUsed = false
        iptvLastVideoUrl = null
        setVideo(videos.firstOrNull { it.preferred } ?: videos.first(), 0L)
        setIntent(intent)
        return true
    }

    @SuppressLint("MissingSuperCall")
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (handleDirectVideoIntent(intent)) return

        val animeId = intent.extras?.getLong("animeId") ?: -1
        val episodeId = intent.extras?.getLong("episodeId") ?: -1
        val hostList = intent.extras?.getString("hostList") ?: ""
        val hostIndex = intent.extras?.getInt("hostIndex") ?: -1
        val vidIndex = intent.extras?.getInt("vidIndex") ?: -1
        if (animeId == -1L || episodeId == -1L) {
            finish()
            return
        }
        exitIptvModeForEpisode()
        NotificationReceiver.dismissNotification(
            this,
            animeId.hashCode(),
            Notifications.ID_NEW_EPISODES,
        )

        viewModel.saveCurrentEpisodeWatchingProgress()

        lifecycleScope.launchNonCancellable {
            try {
                viewModel.updateIsLoadingEpisode(true)
                viewModel.updateIsLoadingHosters(true)

                val initResult = viewModel.init(animeId, episodeId, hostList, hostIndex, vidIndex)
                if (!initResult.second.getOrDefault(false)) {
                    val exception = initResult.second.exceptionOrNull() ?: IllegalStateException(
                        "Unknown error",
                    )
                    withUIContext {
                        setInitialEpisodeError(exception)
                    }
                    return@launchNonCancellable
                }

                viewModel.updateIsLoadingHosters(false)

                viewModel.loadHosters(
                    source = viewModel.currentSource.value!!,
                    hosterList = initResult.first.hosterList ?: emptyList(),
                    hosterIndex = initResult.first.videoIndex.first,
                    videoIndex = initResult.first.videoIndex.second,
                )
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Error during initialization" }
                viewModel.updateIsLoadingEpisode(false)
                viewModel.updateIsLoadingHosters(false)
                viewModel.setIsStopped(true)
                withUIContext {
                    setInitialEpisodeError(e)
                }
            }
        }

        setIntent(intent)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        registerSecureActivity(this)
        setContentView(binding.root)
        setupPlayerMPV()

        player.onPlayerReady = {
            viewModel.currentVideo.value?.let { video ->
                val pos = viewModel.pos.value.takeIf { it > 0f }?.toLong()
                setVideo(video, pos)
            }
        }

        setupPlayerAudio()
        setupMediaSession()
        setupPlayerOrientation()

        onBackPressedDispatcher.addCallback(this) {
            if (viewModel.dialogShown.value != Dialogs.None) {
                viewModel.showDialog(Dialogs.None)
                return@addCallback
            }
            if (viewModel.sheetShown.value != Sheets.None) {
                viewModel.dismissSheet()
                return@addCallback
            }
            if (viewModel.panelShown.value != Panels.None) {
                viewModel.showPanel(Panels.None)
                return@addCallback
            }
            if (viewModel.controlsShown.value) {
                viewModel.hideControls()
                return@addCallback
            }
            finish()
        }

        viewModel.eventFlow
            .onEach { event ->
                when (event) {
                    is PlayerViewModel.Event.SavedImage -> {
                        onSaveImageResult(event.result)
                    }
                    is PlayerViewModel.Event.ShareImage -> {
                        onShareImageResult(event.uri, event.seconds)
                    }
                    is PlayerViewModel.Event.SetCoverResult -> {
                        onSetAsCoverResult(event.result)
                    }
                }
            }
            .launchIn(lifecycleScope)
        viewModel.viewModelScope.launchIO {
            // AM (DISCORD) -->
            updateDiscordRPC(exitingPlayer = false)

            // <-- AM (DISCORD)
        }
        // Cast -->
        castManager
        // <-- Cast

 binding.controls.setContent {
            val uiPreferences = remember { Injekt.get<UiPreferences>() }
            val dynamicPlayerTheme by uiPreferences.dynamicPlayerTheme().collectAsStatePref()
            val anime by viewModel.currentAnime.collectAsState()
            val vibrantColors by eu.kanade.tachiyomi.util.system.CoverColorObserver.vibrantColors.collectAsState()
            val vibrantColor = anime?.let { vibrantColors[it.id] ?: it.asAnimeCover().vibrantCoverColor }
            DynamicTachiyomiTheme(
                colorSeed = vibrantColor,
                enabled = dynamicPlayerTheme,
            ) {
                PlayerControls(
                    viewModel = viewModel,
                    castManager = castManager, // Pass the castManager instance
                    onBackPress = {
                        finish()
                    },
                    modifier = Modifier.onGloballyPositioned {
                        pipRect = run {
                            val boundsInWindow = it.boundsInWindow()
                            Rect(
                                boundsInWindow.left.toInt(),
                                boundsInWindow.top.toInt(),
                                boundsInWindow.right.toInt(),
                                boundsInWindow.bottom.toInt(),
                            )
                        }
                    },
                )
            }
        }

        onNewIntent(this.intent)
    }

    override fun onDestroy() {
        player.isExiting = true
        durationPollJob.getAndSet(null)?.cancel()
        stopIptvWatchdog()
        stopIptvCatchUp()
        val destroySid = synchronized(proxySessionLock) {
            playerLoadSeq.incrementAndGet()
            iptvProxySessionId.also { iptvProxySessionId = null }
        }
        if (!destroySid.isNullOrBlank()) {
            IptvWorkScheduler.runCleanupAsync { IptvHttpProxy.unregister(destroySid) }
        }
        IptvWorkScheduler.clearPlayerLaunching()
        if (iptvSessionEntered) {
            iptvSessionEntered = false
            IptvWorkScheduler.exitPlayerSession()
        }
        PlayerStats.reset()
        val leaseToRelease = synchronized(httpServerLock) {
            player.isExiting = true
            httpServerRequestVersion++
            videoLoadVersion++
            currentHttpServerVideo = null
            currentHttpServerOriginalVideo = null
            pendingHttpServerVideo = null
            httpServerLease.also { httpServerLease = null }
        }
        leaseToRelease?.let { HttpServerService.release(this, it) }

        audioFocusRequest?.let {
            AudioManagerCompat.abandonAudioFocusRequest(audioManager, it)
        }
        audioFocusRequest = null

        mediaSession?.let {
            it.isActive = false
            it.release()
        }

        if (noisyReceiver.initialized) {
            unregisterReceiver(noisyReceiver)
            noisyReceiver.initialized = false
        }

        MPVLib.removeLogObserver(playerObserver)
        MPVLib.removeObserver(playerObserver)
        val engineToClose = player.detachAndUnbindForAsyncClose()
        // Close libmpv on the serialized control thread so in-flight commands finish safely
        // and slow network teardowns can never freeze the UI thread or trigger an ANR.
        runCatching {
            mpvControlExecutor.execute {
                runCatching { engineToClose?.close() }
            }
        }.onFailure {
            if (engineToClose != null) {
                IptvWorkScheduler.runCleanupAsync { engineToClose.close() }
            }
        }
        mpvControlExecutor.shutdown()
        castManager.cleanup()

        eu.kanade.tachiyomi.data.telegram.Td.onPlaybackStopped()
        // AM (DISCORD) -->
        updateDiscordRPC(exitingPlayer = true)
        // <-- AM (DISCORD)
        super.onDestroy()
    }

    override fun onPause() {
        if (!isInPictureInPictureMode) {
            stopIptvWatchdog()
            stopIptvCatchUp()
        }
        viewModel.saveCurrentEpisodeWatchingProgress()

        if (isInPictureInPictureMode) {
            super.onPause()
            return
        }

        synchronized(httpServerLock) {
            player.isExiting = true
        }
        if (isFinishing) {
            releaseIptvProxy()
            val closingEngine = player.currentEngine
            if (closingEngine != null) {
                runCatching {
                    mpvControlExecutor.execute {
                        runCatching { closingEngine.command("stop") }
                    }
                }
            }
        } else {
            viewModel.pause(userInitiated = false)
        }

        super.onPause()
    }

    override fun onStop() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && thermalListener != null) {
            powerManager.removeThermalStatusListener(thermalListener)
        }
        window.attributes.screenBrightness.let {
            if (playerPreferences.rememberPlayerBrightness().get() && it != -1f) {
                playerPreferences.playerBrightnessValue().set(it)
            }
        }

        if (isInPictureInPictureMode) {
            finishAndRemoveTask()
        }

        player.shrinkCache()
        super.onStop()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_BACKGROUND || level == TRIM_MEMORY_RUNNING_CRITICAL) {
            player.shrinkCache()
        }
    }

    @SuppressLint("MissingSuperCall")
    override fun onUserLeaveHint() {
        if (isPipSupportedAndEnabled && player.paused == false && playerPreferences.pipOnExit().get()) {
            enterPictureInPictureMode(createPipParams())
        }
        super.onUserLeaveHint()
    }



    override fun onStart() {
        super.onStart()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && thermalListener != null) {
            powerManager.addThermalStatusListener(thermalListener)
        }
        setPictureInPictureParams(createPipParams())
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.setFlags(
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        )
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding.root.systemUiVisibility =
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_LOW_PROFILE
        windowInsetsController.hide(WindowInsetsCompat.Type.systemBars())
        windowInsetsController.hide(WindowInsetsCompat.Type.navigationBars())
        windowInsetsController.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes.layoutInDisplayCutoutMode = if (playerPreferences.playerFullscreen().get()) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER
            }
        }

        if (playerPreferences.rememberPlayerBrightness().get()) {
            playerPreferences.playerBrightnessValue().get().let {
                if (it != -1f) viewModel.changeBrightnessTo(it)
            }
        }
        updateDiscordRPC(exitingPlayer = false)

        castManager.apply {
            registerSessionListener()
            if (castState.value == CastManager.CastState.CONNECTED) {
                updateCastState(CastManager.CastState.CONNECTED)
            }
            viewModel.isCasting.value = castState.value == CastManager.CastState.CONNECTED
        }
    }

    private fun executeMPVCommand(commands: Array<String>) {
        if (!player.isExiting) {
            MPVLib.command(commands)
        }
    }

    private fun setupPlayerMPV() {
        val logLevel = if (networkPreferences.verboseLogging().get()) "info" else "warn"

        val configDir = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()) {
            storageManager.getMPVConfigDirectory()!!.filePath!!
        } else {
            applicationContext.filesDir.path
        }

        lifecycleScope.launch(Dispatchers.IO) {
            runCatching {
                val mpvConfFile = File("$configDir/mpv.conf")
                advancedPlayerPreferences.mpvConf().get().let { mpvConfFile.writeText(it) }
                val mpvInputFile = File("$configDir/input.conf")
                advancedPlayerPreferences.mpvInput().get().let { mpvInputFile.writeText(it) }

                copyScripts()
                copyAssets(configDir)
                copyFontsDirectory()
            }
        }

        // Register observers before initialize() so initial property-change events aren't dropped.
        MPVLib.addLogObserver(playerObserver)
        MPVLib.addObserver(playerObserver)
        player.initialize(
            configDir = configDir,
            cacheDir = applicationContext.cacheDir.path,
            logLvl = logLevel,
        )
    }

    private fun ensureBridgeScript() {
        val scriptsDir = File(applicationContext.filesDir, "scripts").apply { mkdirs() }
        val luaFile = File(scriptsDir, "aniyomi.lua")
        try {
            assets.open("aniyomi.lua").use { luaAsset ->
                luaFile.outputStream().use { luaOut ->
                    luaAsset.copyTo(luaOut)
                }
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to copy aniyomi.lua bridge" }
        }
    }

    private fun copyScripts() {
        ensureBridgeScript()
        if (!advancedPlayerPreferences.mpvScripts().get()) return

        val scriptsDir = File(applicationContext.filesDir, "scripts").apply { mkdirs() }
        val scriptOptsDir = File(applicationContext.filesDir, "script-opts").apply { mkdirs() }

        storageManager.getScriptsDirectory()?.listFiles()?.forEach { file ->
            val name = file.name ?: return@forEach
            if (name == "aniyomi.lua" || name == "custombuttons.lua") return@forEach
            val outFile = File(scriptsDir, name)
            try {
                file.openInputStream().use { input ->
                    outFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Failed to copy script: $name" }
            }
        }
        storageManager.getScriptOptsDirectory()?.listFiles()?.forEach { file ->
            val name = file.name ?: return@forEach
            val outFile = File(scriptOptsDir, name)
            try {
                file.openInputStream().use { input ->
                    outFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Failed to copy script opt: $name" }
            }
        }
    }

    private fun copyAssets(configDir: String) {
        val assetManager = this.assets
        val availableAssets = runCatching { assetManager.list("")?.toSet() }.getOrNull().orEmpty()
        val files = arrayOf("subfont.ttf")
        for (filename in files) {
            if (filename !in availableAssets) {
                logcat(LogPriority.DEBUG) { "Skipping optional missing asset file: $filename" }
                continue
            }
            var ins: InputStream? = null
            var out: OutputStream? = null
            try {
                ins = assetManager.open(filename, AssetManager.ACCESS_STREAMING)
                val outFile = File("$configDir/$filename")
                // Note that .available() officially returns an *estimated* number of bytes available
                // this is only true for generic streams, asset streams return the full file size
                if (outFile.length() == ins.available().toLong()) {
                    logcat(LogPriority.VERBOSE) { "Skipping copy of asset file (exists same size): $filename" }
                    continue
                }
                out = FileOutputStream(outFile)
                ins.copyTo(out)
                logcat(LogPriority.WARN) { "Copied asset file: $filename" }
            } catch (e: IOException) {
                logcat(LogPriority.ERROR, e) { "Failed to copy asset file: $filename" }
            } finally {
                ins?.close()
                out?.close()
            }
        }
    }

    private fun copyFontsDirectory() {
        // Optimized font copying: checks if file exists and size matches to avoid startup lag
        // TODO: Ideally we should let MPV directly access the directory, but SAF makes it hard.
        CoroutineScope(Dispatchers.IO).launchIO {
            val fontsDir = storageManager.getFontsDirectory()
            if (fontsDir != null) {
                val destDir = applicationContext.filesDir
                fontsDir.listFiles()?.forEach { font ->
                    val destFile = java.io.File(destDir, font.name)
                    if (!destFile.exists() || destFile.length() != font.length()) {
                        try {
                            font.openInputStream().use { input ->
                                destFile.outputStream().use { output ->
                                    input.copyTo(output)
                                }
                            }
                        } catch (e: Exception) {
                            logcat(LogPriority.ERROR, e) { "Failed to copy font: ${font.name}" }
                        }
                    }
                }
            }
            MPVLib.setPropertyString(
                "sub-fonts-dir",
                applicationContext.filesDir.path,
            )
            MPVLib.setPropertyString(
                "osd-fonts-dir",
                applicationContext.filesDir.path,
            )
        }
    }

    fun setupCustomButtons(buttons: List<CustomButton>) {
        if (buttons.isEmpty()) return
        CoroutineScope(Dispatchers.IO).launchIO {
            ensureBridgeScript()
            val scriptsDir = File(applicationContext.filesDir, "scripts").apply { mkdirs() }
            val primaryButtonId = viewModel.primaryButton.value?.id ?: 0L

            val customButtonsContent = buildString {
                appendLine(
                    """
                        local scripts_dir = '${scriptsDir.absolutePath.replace("\\", "/")}'
                        package.path = package.path .. ';' .. scripts_dir .. '/?.lua;' .. scripts_dir .. '/?/init.lua'
                        local lua_modules = mp.find_config_file('scripts')
                        if lua_modules then
                            package.path = package.path .. ';' .. lua_modules .. '/?.lua;' .. lua_modules .. '/?/init.lua'
                        end
                        local aniyomi = require 'aniyomi'
                    """.trimIndent(),
                )
                appendLine()

                buttons.forEach { button ->
                    appendLine(button.getButtonOnStartup(primaryButtonId))
                    appendLine(
                        """
                            function button${button.id}()
                                ${button.getButtonContent(primaryButtonId)}
                            end
                            mp.register_script_message('call_button_${button.id}', button${button.id})
                            function button${button.id}long()
                                ${button.getButtonLongPressContent(primaryButtonId)}
                            end
                            mp.register_script_message('call_button_${button.id}_long', button${button.id}long)
                        """.trimIndent(),
                    )
                    appendLine()
                }
            }

            val file = File(scriptsDir, "custombuttons.lua")
            try {
                file.writeText(customButtonsContent)
                MPVLib.command(arrayOf("load-script", file.absolutePath))
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Failed to write or load custombuttons.lua" }
            }
        }
    }

    private fun setupPlayerAudio() {
        with(audioPreferences) {
            audioChannels().get().let { MPVLib.setPropertyString(it.property, it.value) }

            val request = AudioFocusRequestCompat.Builder(AudioManagerCompat.AUDIOFOCUS_GAIN).also {
                it.setAudioAttributes(
                    AudioAttributesCompat.Builder().setUsage(AudioAttributesCompat.USAGE_MEDIA)
                        .setContentType(AudioAttributesCompat.CONTENT_TYPE_MUSIC).build(),
                )
                it.setOnAudioFocusChangeListener(audioFocusChangeListener)
            }.build()
            AudioManagerCompat.requestAudioFocus(audioManager, request).let {
                if (it == AudioManager.AUDIOFOCUS_REQUEST_FAILED) return@let
                audioFocusRequest = request
            }
        }
    }

    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener {
        when (it) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            -> {
                val oldRestore = restoreAudioFocus
                val wasPlayerPaused = player.paused ?: false
                viewModel.pause()
                restoreAudioFocus = {
                    oldRestore()
                    if (!wasPlayerPaused) viewModel.unpause()
                }
            }

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                MPVLib.command(arrayOf("multiply", "volume", "0.5"))
                restoreAudioFocus = {
                    MPVLib.command(arrayOf("multiply", "volume", "2"))
                }
            }

            AudioManager.AUDIOFOCUS_GAIN -> {
                restoreAudioFocus()
                restoreAudioFocus = {}
            }

            AudioManager.AUDIOFOCUS_REQUEST_FAILED -> {
                logcat(LogPriority.DEBUG) { "didn't get audio focus" }
            }
        }
    }

    override fun onResume() {
        val wasExiting: Boolean
        val pending: Pair<Video, Long?>?
        synchronized(httpServerLock) {
            wasExiting = player.isExiting
            player.isExiting = false
            pending = if (wasExiting) {
                pendingHttpServerVideo.also { pendingHttpServerVideo = null }
            } else {
                null
            }
        }
        if (player.initialized && player.paused == false) {
            val activeVideo = viewModel.currentVideo.value
            if (activeVideo != null && viewModel.isLiveStreamMode()) {
                applyIptvLiveOptions(activeVideo)
                if (viewModel.isLoadingEpisode.value || viewModel.isLoading.value) startIptvWatchdog(activeVideo)
            } else {
                player.restoreCache()
            }
        }
        // Reconectar Cast si estaba activo
        castManager.apply {
            reconnect()
            registerSessionListener()
        }

        updateDiscordRPC(exitingPlayer = false)

        super.onResume()
        if (!wasExiting) return
        pending?.let { (video, position) ->
            setVideo(video, position)
        }

        viewModel.currentVolume.update {
            audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).also {
                if (it < viewModel.maxVolume) viewModel.changeMPVVolumeTo(100)
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        if (!isInPictureInPictureMode) {
            viewModel.restoreAspectRatio()
        } else {
            viewModel.hideControls()
        }
        super.onConfigurationChanged(newConfig)
    }

    fun showToast(message: String) {
        runOnUiThread { toast(message) }
    }

    // A bunch of observers

    internal fun onObserverEvent(property: String, value: Long) {
        if (player.isExiting || !player.initialized) return
        when (property) {
            "video-params/w" -> PlayerStats.videoW.value = value
            "video-params/h" -> {
                PlayerStats.videoH.value = value
                viewModel.restoreAspectRatio()
            }
            "video-out-params/w" -> PlayerStats.videoOutW.value = value
            "video-out-params/h" -> PlayerStats.videoOutH.value = value
            "dwidth" -> PlayerStats.dwidth.value = value
            "dheight" -> PlayerStats.dheight.value = value
            "video-bitrate" -> PlayerStats.videoBitrate.value = value
            "vo-delayed-frame-count" -> {
                PlayerStats.delayedFrames.value = value
                player.checkAdaptiveScaling(value)
            }
            "vo-passes" -> PlayerStats.voPasses.value = value
            "paused-for-cache" -> {
                viewModel.pausedForCache.update { value == 1L }
                viewModel.isLoading.update { value == 1L }
            }
            "core-idle" -> {
                viewModel.coreIdle.update { value == 1L }
            }
            "time-pos" -> {
                val posSeconds = value.toFloat()
                refreshDurationFromMpv()
                if (!viewModel.isSeekingUI.value) {
                    viewModel.updatePlayBackPos(posSeconds)
                    viewModel.setChapter(posSeconds)
                }
            }
            "demuxer-cache-time" -> viewModel.updateReadAhead(value = value)
            "volume" -> viewModel.setMPVVolume(value.toInt())
            "volume-max" -> viewModel.volumeBoostCap = value.toInt() - 100
            // "chapter" -> viewModel.updateChapter(value)
            "duration" -> updateDurationFromMpv(value.toDouble())
            "user-data/current-anime/intro-length" -> viewModel.setAnimeSkipIntroLength(value)
        }
    }

    internal fun onObserverEvent(property: String) {
        if (player.isExiting || !player.initialized) return
        when (property) {
            "paused-for-cache" -> {
                if (!mpvControlExecutor.isShutdown) {
                    runCatching {
                        lifecycleScope.launch(mpvControlDispatcher) {
                            if (player.isExiting || !player.initialized) return@launch
                            val value = player.pausedForCache ?: false
                            viewModel.pausedForCache.update { value }
                            viewModel.isLoading.update { value }
                        }
                    }
                }
            }
            "core-idle" -> {
                if (!mpvControlExecutor.isShutdown) {
                    runCatching {
                        lifecycleScope.launch(mpvControlDispatcher) {
                            if (player.isExiting || !player.initialized) return@launch
                            val value = player.coreIdle ?: false
                            viewModel.coreIdle.update { value }
                        }
                    }
                }
            }
            "chapter-list" -> {
                viewModel.loadChapters()
                viewModel.updateChapter(0)
            }
            "track-list" -> viewModel.loadTracks(synchronized(httpServerLock) { currentHttpServerVideo })
            "duration" -> refreshDurationFromMpv()
        }
    }

    internal fun onObserverEvent(property: String, value: Boolean) {
        if (player.isExiting || !player.initialized) return
        when (property) {
            "interpolation" -> PlayerStats.isInterpolating.value = value
            "pause" -> {
                if (value) {
                    lastKnownPaused = true
                    val now = SystemClock.elapsedRealtime()
                    val fromMpvKey = lastMpvKeyEventMs > 0L && (now - lastMpvKeyEventMs) < 1_000L
                    if (hasUnpausedSinceLoad || fromMpvKey) {
                        viewModel.markUserPaused()
                    }
                    if (viewModel.isLiveStreamMode() && viewModel.isUserPaused()) cancelIptvWatchdogTimer()
                    viewModel.syncPausedFromObserver(true)
                    runOnUiThread {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        if (isPipSupportedAndEnabled) {
                            runCatching {
                                setPictureInPictureParams(createPipParams())
                            }
                        }
                    }
                } else {
                    val now = SystemClock.elapsedRealtime()
                    val actionTs = lastMpvKeyEventMs
                    val fromMpvKey = actionTs > 0L && (now - actionTs) < 1_000L
                    // Ignore delayed pause=false notifications arriving after a newer user pause.
                    if (viewModel.isUserPaused()) {
                        if (!fromMpvKey || mpvControlExecutor.isShutdown) return
                        // Verify MPV's live native state off the UI thread so a stale notification
                        // from an earlier custom/hardware key cannot clear a newer user pause.
                        runCatching {
                            lifecycleScope.launch(mpvControlDispatcher) {
                                if (player.isExiting || !player.initialized) return@launch
                                if (player.paused == false) {
                                    runOnUiThread {
                                        if (isFinishing || isDestroyed || player.isExiting || !player.initialized) return@runOnUiThread
                                        if (lastMpvKeyEventMs != actionTs) return@runOnUiThread
                                        viewModel.clearUserPaused()
                                        applyObservedUnpause()
                                    }
                                }
                            }
                        }
                        return
                    }
                    applyObservedUnpause()
                }

                updateDiscordRPC(exitingPlayer = false)
            }

            "paused-for-cache" -> {
                viewModel.pausedForCache.update { value }
                viewModel.isLoading.update { value }
            }

            "core-idle" -> {
                viewModel.coreIdle.update { value }
            }

            "seeking" -> {
                viewModel.isLoading.update { value }
            }

            "eof-reached" -> {
                endFile(value)
            }
        }
    }

    val trackId: (String) -> Int? = {
        when (it) {
            "auto" -> null
            "no" -> -1
            else -> it.toInt()
        }
    }

    internal fun onObserverEvent(property: String, value: String) {
        if (player.isExiting || !player.initialized) return
        when (property) {
            "video-sync" -> PlayerStats.videoSync.value = value
            "tscale" -> PlayerStats.tscale.value = value
            "video-codec" -> PlayerStats.videoCodec.value = value
            "video-params/pixelformat" -> PlayerStats.videoPixFmt.value = value
            "video-params/colorlevels" -> PlayerStats.videoLevels.value = value
            "video-params/primaries" -> PlayerStats.videoPrimaries.value = value
            "hwdec-current" -> PlayerStats.hwdec.value = value
        }
        when (property.substringBeforeLast("/")) {
            "aid" -> trackId(value)?.let { viewModel.updateAudio(it) }
            "sid" -> trackId(value)?.let { viewModel.updateSubtitle(it, viewModel.selectedSubtitles.value.second) }
            "secondary-sid" -> trackId(value)?.let {
                viewModel.updateSubtitle(viewModel.selectedSubtitles.value.first, it)
            }
            "hwdec", "hwdec-current" -> viewModel.getDecoder()
            "user-data/aniyomi" -> viewModel.handleLuaInvocation(property, value)
        }
    }

    @SuppressLint("NewApi")
    internal fun onObserverEvent(property: String, value: Double) {
        if (player.isExiting || !player.initialized) return
        when (property) {
            "duration" -> updateDurationFromMpv(value)
            "speed" -> if (!iptvCatchingUp) viewModel.playbackSpeed.update { value.toFloat() }
            "video-zoom" -> viewModel.videoZoom.update { value.toFloat() }
            "video-pan-x" -> viewModel.videoPanX.update { value.toFloat() }
            "video-pan-y" -> viewModel.videoPanY.update { value.toFloat() }
            "estimated-vf-fps" -> PlayerStats.estimatedVfFps.value = value
            "video-params/fps" -> PlayerStats.videoParamsFps.value = value
            "fps" -> if (PlayerStats.videoParamsFps.value == 0.0) PlayerStats.videoParamsFps.value = value
            "video-out-params/fps" -> PlayerStats.videoOutParamsFps.value = value
            "container-fps" -> PlayerStats.containerFps.value = value
            "display-fps" -> PlayerStats.displayFps.value = value
            "estimated-display-fps" -> PlayerStats.estimatedDisplayFps.value = value
            "mistime" -> PlayerStats.mistime.value = value
            "video-params/aspect" -> if (isPipSupportedAndEnabled) runOnUiThread { runCatching { setPictureInPictureParams(createPipParams()) } }
        }
    }

    internal fun event(eventId: Int) {
        if (player.isExiting) return
        when (eventId) {
            MPVLib.mpvEventId.MPV_EVENT_FILE_LOADED -> {
                PlayerStats.isAdaptiveDowngraded.value = false
                val loadId = playerLoadSeq.get()
                val eventVideo = viewModel.currentVideo.value
                runOnUiThread { player.ensureSurfaceSynced() }
                viewModel.viewModelScope.launchIO { fileLoaded(loadId, eventVideo) }
            }
            MPVLib.mpvEventId.MPV_EVENT_VIDEO_RECONFIG -> {
                refreshDurationFromMpv()
                runOnUiThread { player.ensureSurfaceSynced() }
                viewModel.restoreAspectRatio()
            }
            MPVLib.mpvEventId.MPV_EVENT_SEEK -> viewModel.isLoading.update { true }
            MPVLib.mpvEventId.MPV_EVENT_PLAYBACK_RESTART -> {
                player.isExiting = false
                refreshDurationFromMpv()
                runOnUiThread { player.ensureSurfaceSynced() }
                viewModel.restoreAspectRatio()
            }
        }
    }

    fun createPipParams(): PictureInPictureParams {
        val builder = PictureInPictureParams.Builder()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val anime = viewModel.currentAnime.value
            val episode = viewModel.currentEpisode.value

            if (anime != null && episode != null) {
                builder.setTitle(anime.title).setSubtitle(episode.name)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val autoEnter = playerPreferences.pipOnExit().get()
            builder.setAutoEnterEnabled(!lastKnownPaused && autoEnter)
            builder.setSeamlessResizeEnabled(!lastKnownPaused && autoEnter)
        }
        builder.setActions(
            createPipActions(
                context = this,
                isPaused = lastKnownPaused,
                replaceWithPrevious = playerPreferences.pipReplaceWithPrevious().get(),
                playlistCount = viewModel.currentPlaylist.value.size,
                playlistPosition = viewModel.getCurrentEpisodeIndex(),
            ),
        )
        builder.setSourceRectHint(pipRect)
        player.videoH?.let { height ->
            player.getVideoOutAspect()?.let { aspect ->
                val width = height * aspect
                val rational = Rational(height, width.toInt()).toFloat()
                if (rational in 0.42..2.38) builder.setAspectRatio(Rational(width.toInt(), height))
            }
        }
        return builder.build()
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        if (!isInPictureInPictureMode) {
            val activeVideo = viewModel.currentVideo.value
            if (activeVideo != null && viewModel.isLiveStreamMode()) {
                applyIptvLiveOptions(activeVideo)
            } else {
                player.restoreCache()
            }
            pipReceiver?.let {
                unregisterReceiver(pipReceiver)
                pipReceiver = null
            }
        } else {
            if (!isFinishing && !isDestroyed) {
                try {
                    setPictureInPictureParams(createPipParams())
                } catch (_: Exception) {
                }
            }
            viewModel.hideControls()
            viewModel.hideSeekBar()
            viewModel.isBrightnessSliderShown.update { false }
            viewModel.isVolumeSliderShown.update { false }
            viewModel.sheetShown.update { Sheets.None }
            pipReceiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent == null || intent.action != PIP_INTENTS_FILTER) return
                    when (intent.getIntExtra(PIP_INTENT_ACTION, 0)) {
                        PIP_PAUSE -> viewModel.pause()
                        PIP_PLAY -> viewModel.unpause()
                        PIP_NEXT -> viewModel.changeEpisode(false)
                        PIP_PREVIOUS -> viewModel.changeEpisode(true)
                        PIP_SKIP -> viewModel.seekBy(10)
                    }
                    if (!isFinishing && !isDestroyed) {
                        try {
                            setPictureInPictureParams(createPipParams())
                        } catch (_: Exception) {
                        }
                    }
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(pipReceiver, IntentFilter(PIP_INTENTS_FILTER), RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(pipReceiver, IntentFilter(PIP_INTENTS_FILTER))
            }
        }

        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
    }

    private fun setupPlayerOrientation() {
        if (player.isExiting) return
        requestedOrientation = when (playerPreferences.defaultPlayerOrientationType().get()) {
            PlayerOrientation.Free -> ActivityInfo.SCREEN_ORIENTATION_SENSOR
            PlayerOrientation.Video -> if ((player.getVideoOutAspect() ?: 0.0) > 1.0) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            }

            PlayerOrientation.Portrait -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            PlayerOrientation.ReversePortrait -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
            PlayerOrientation.SensorPortrait -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            PlayerOrientation.Landscape -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            PlayerOrientation.ReverseLandscape -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
            PlayerOrientation.SensorLandscape -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val hasOverlayPopup = viewModel.sheetShown.value != Sheets.None ||
            viewModel.panelShown.value != Panels.None ||
            viewModel.dialogShown.value != Dialogs.None

        if (hasOverlayPopup) {
            when (keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP -> {
                    viewModel.changeVolumeBy(1)
                    viewModel.displayVolumeSlider()
                    return true
                }
                KeyEvent.KEYCODE_VOLUME_DOWN -> {
                    viewModel.changeVolumeBy(-1)
                    viewModel.displayVolumeSlider()
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_STOP -> {
                    finishAndRemoveTask()
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    viewModel.pauseUnpause()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER,
                KeyEvent.KEYCODE_TAB -> {
                    // Let Compose UI handle directional focus traversal and selections in dialogs/sheets
                    return super.onKeyDown(keyCode, event)
                }
                else -> {
                    event?.let { player.onKey(it) }
                    return super.onKeyDown(keyCode, event)
                }
            }
        }

        when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> {
                viewModel.changeVolumeBy(1)
                viewModel.displayVolumeSlider()
                return true
            }
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                viewModel.changeVolumeBy(-1)
                viewModel.displayVolumeSlider()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_STOP -> {
                finishAndRemoveTask()
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                viewModel.handleLeftDoubleTap()
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                viewModel.handleRightDoubleTap()
                return true
            }
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_MENU -> {
                if (viewModel.controlsShown.value) {
                    return super.onKeyDown(keyCode, event)
                } else {
                    viewModel.showControls()
                    return true
                }
            }
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_SPACE,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                viewModel.pauseUnpause()
                if (viewModel.paused.value) {
                    viewModel.showControls()
                }
                return true
            }
            KeyEvent.KEYCODE_TAB -> {
                return super.onKeyDown(keyCode, event)
            }
            // other keys should be bound by the user in input.conf ig
            else -> {
                event?.let {
                    if (player.onKey(it)) lastMpvKeyEventMs = SystemClock.elapsedRealtime()
                }
                return super.onKeyDown(keyCode, event)
            }
        }
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_TAB,
            KeyEvent.KEYCODE_BACK -> {
                // Keep D-Pad and navigation keys within Android / Compose UI lifecycle
                return super.onKeyUp(keyCode, event)
            }
            else -> {
                if (event != null && player.onKey(event)) return true
                return super.onKeyUp(keyCode, event)
            }
        }
    }

    private fun setupMediaSession() {
        val previousAction = gesturePreferences.mediaPreviousGesture().get()
        val playAction = gesturePreferences.mediaPlayPauseGesture().get()
        val nextAction = gesturePreferences.mediaNextGesture().get()

        mediaSession = MediaSession(this, "PlayerActivity").apply {
            setCallback(
                object : MediaSession.Callback() {
                    override fun onPlay() {
                        when (playAction) {
                            SingleActionGesture.None -> {}
                            SingleActionGesture.Seek -> {}
                            SingleActionGesture.PlayPause -> {
                                super.onPlay()
                                viewModel.unpause()
                                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                            }
                            SingleActionGesture.Custom -> {
                                lastMpvKeyEventMs = SystemClock.elapsedRealtime()
                                MPVLib.command(arrayOf("keypress", CustomKeyCodes.MediaPlay.keyCode))
                            }

                            SingleActionGesture.Switch -> {}
                        }
                    }

                    override fun onPause() {
                        // Cast -->
                        castManager.apply {
                            if (!isInPictureInPictureMode) {
                                unregisterSessionListener()
                            }

                            // Si está transmitiendo, mantener sesión activa
                            if (castState.value == CastManager.CastState.CONNECTED) {
                                maintainCastSessionBackground()
                            }
                        }
                        //
                        when (playAction) {
                            SingleActionGesture.None -> {}
                            SingleActionGesture.Seek -> {}
                            SingleActionGesture.PlayPause -> {
                                super.onPause()
                                viewModel.pause()
                                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                            }
                            SingleActionGesture.Custom -> {
                                lastMpvKeyEventMs = SystemClock.elapsedRealtime()
                                MPVLib.command(arrayOf("keypress", CustomKeyCodes.MediaPlay.keyCode))
                            }

                            SingleActionGesture.Switch -> {}
                        }
                    }

                    override fun onSkipToPrevious() {
                        when (previousAction) {
                            SingleActionGesture.None -> {}
                            SingleActionGesture.Seek -> {
                                viewModel.leftSeek()
                            }
                            SingleActionGesture.PlayPause -> {
                                viewModel.pauseUnpause()
                            }
                            SingleActionGesture.Custom -> {
                                lastMpvKeyEventMs = SystemClock.elapsedRealtime()
                                MPVLib.command(arrayOf("keypress", CustomKeyCodes.MediaPrevious.keyCode))
                            }

                            SingleActionGesture.Switch -> viewModel.changeEpisode(true)
                        }
                    }

                    override fun onSkipToNext() {
                        when (nextAction) {
                            SingleActionGesture.None -> {}
                            SingleActionGesture.Seek -> {
                                viewModel.rightSeek()
                            }
                            SingleActionGesture.PlayPause -> {
                                viewModel.pauseUnpause()
                            }
                            SingleActionGesture.Custom -> {
                                lastMpvKeyEventMs = SystemClock.elapsedRealtime()
                                MPVLib.command(arrayOf("keypress", CustomKeyCodes.MediaNext.keyCode))
                            }

                            SingleActionGesture.Switch -> viewModel.changeEpisode(false)
                        }
                    }

                    override fun onStop() {
                        super.onStop()
                        isActive = false
                        this@PlayerActivity.onStop()
                    }
                },
            )
            setPlaybackState(
                PlaybackState.Builder()
                    .setActions(
                        PlaybackState.ACTION_PLAY or
                            PlaybackState.ACTION_PAUSE or
                            PlaybackState.ACTION_STOP or
                            PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                            PlaybackState.ACTION_SKIP_TO_NEXT,
                    )
                    .build(),
            )
            isActive = true
        }

        val filter = IntentFilter().apply { addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY) }
        registerReceiver(noisyReceiver, filter)
        noisyReceiver.initialized = true
    }

    // ==== END MPVKT ====

    override fun onSaveInstanceState(outState: Bundle) {
        if (!isChangingConfigurations) {
            viewModel.onSaveInstanceStateNonConfigurationChange()
        }
        super.onSaveInstanceState(outState)
    }

    override fun finishAndRemoveTask() {
        viewModel.deletePendingEpisodes()
        super.finishAndRemoveTask()
    }

    /**
     * Switches to the episode based on [episodeId],
     * @param episodeId id of the episode to switch the player to
     * @param autoPlay whether the episode is switching due to auto play
     */
    internal fun changeEpisode(episodeId: Long?, autoPlay: Boolean = false) {
        viewModel.sheetShown.update { _ -> Sheets.None }
        viewModel.panelShown.update { _ -> Panels.None }
        viewModel.pause()
        viewModel.clearTracks()
        viewModel.isLoading.update { _ -> true }
        viewModel.setIsStopped(false)
        viewModel.resetState()

        lifecycleScope.launch {
            try {
                viewModel.updateIsLoadingEpisode(true)
                viewModel.updateIsLoadingHosters(true)
                viewModel.cancelHosterVideoLinksJob()

                val pipEpisodeToasts = playerPreferences.pipEpisodeToasts().get()
                val switchMethod = viewModel.loadEpisode(episodeId)

                viewModel.updateIsLoadingHosters(false)

                when (switchMethod) {
                    null -> {
                        if (viewModel.currentAnime.value != null && !autoPlay) {
                            launchUI { toast(MR.strings.no_next_episode) }
                        }
                        viewModel.isLoading.update { _ -> false }
                        viewModel.updateIsLoadingEpisode(false)
                    }

                    else -> {
                        if (switchMethod.hosterList != null) {
                            when {
                                switchMethod.hosterList.isEmpty() -> setInitialEpisodeError(
                                    PlayerViewModel.ExceptionWithStringResource(
                                        "Hoster list is empty",
                                        MR.strings.no_hosters,
                                    ),
                                )

                                else -> {
                                    viewModel.loadHosters(
                                        source = switchMethod.source,
                                        hosterList = switchMethod.hosterList,
                                        hosterIndex = -1,
                                        videoIndex = -1,
                                    )
                                }
                            }
                        } else {
                            logcat(LogPriority.ERROR) { "Error getting links" }
                            viewModel.isLoading.update { _ -> false }
                            viewModel.updateIsLoadingEpisode(false)
                            viewModel.setIsStopped(true)
                        }

                        if (isInPictureInPictureMode && pipEpisodeToasts) {
                            launchUI { toast(switchMethod.episodeTitle) }
                        }
                    }
                }
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Error switching episode" }
                viewModel.updateIsLoadingEpisode(false)
                viewModel.isLoading.value = false
                viewModel.setIsStopped(true)
            }
        }

        viewModel.updateHasPreviousEpisode(
            viewModel.getCurrentEpisodeIndex() != 0,
        )
        viewModel.updateHasNextEpisode(
            viewModel.getCurrentEpisodeIndex() != viewModel.currentPlaylist.value.size - 1,
        )
    }

    fun cancelPendingHttpServerRequest(): Pair<Video, Long?>? =
        synchronized(httpServerLock) {
            httpServerRequestVersion++
            pendingHttpServerVideo.also { pendingHttpServerVideo = null }
        }

    fun cancelPendingPlaybackRequests() {
        synchronized(httpServerLock) {
            httpServerRequestVersion++
            videoLoadVersion++
            pendingHttpServerVideo = null
        }
    }

    enum class RestoreHttpServerResult {
        STARTED,
        SUPERSEDED,
        FAILED,
    }

    fun restorePendingHttpServerRequest(pending: Pair<Video, Long?>): RestoreHttpServerResult =
        setVideoInternal(pending.first, pending.second, queuePendingIfExiting = true)

    fun setVideo(video: Video?, position: Long? = null) {
        setVideoInternal(video, position, queuePendingIfExiting = false, keepFallbackState = false)
    }

    private fun setVideoInternal(
        video: Video?,
        position: Long? = null,
        queuePendingIfExiting: Boolean = false,
        keepFallbackState: Boolean = false,
    ): RestoreHttpServerResult {
        if (video == null) return RestoreHttpServerResult.FAILED

        val initialResult = synchronized(httpServerLock) {
            if (isDestroyed) {
                RestoreHttpServerResult.FAILED
            } else if (player.isExiting) {
                if (queuePendingIfExiting && video.usesHttpServer()) {
                    val latestVideo = viewModel.currentVideo.value
                    if (latestVideo == null || video === latestVideo) {
                        pendingHttpServerVideo = video to position
                        RestoreHttpServerResult.STARTED
                    } else {
                        RestoreHttpServerResult.SUPERSEDED
                    }
                } else {
                    RestoreHttpServerResult.SUPERSEDED
                }
            } else {
                null
            }
        }
        if (initialResult != null) return initialResult

        if (!player.isReadyForPlayback) {
            player.queueOrPlayVideo(video, position) { v, pos ->
                runOnUiThread { setVideoInternal(v, pos, queuePendingIfExiting, keepFallbackState) }
            }
            return RestoreHttpServerResult.STARTED
        }

        // Start the extension's local HTTP server if this video references the placeholder host.
        if (video.usesHttpServer()) {
            val expectedSelection = viewModel.selectedHosterVideoIndex.value
            val requestVersion = synchronized(httpServerLock) {
                if (isDestroyed) return RestoreHttpServerResult.FAILED
                val latestVideo = viewModel.currentVideo.value
                if (latestVideo != null && video !== latestVideo) {
                    return RestoreHttpServerResult.SUPERSEDED
                }
                if (player.isExiting) {
                    if (queuePendingIfExiting) {
                        pendingHttpServerVideo = video to position
                        return RestoreHttpServerResult.STARTED
                    }
                    return RestoreHttpServerResult.SUPERSEDED
                }
                pendingHttpServerVideo = video to position
                ++httpServerRequestVersion
            }
            val sourceId = viewModel.currentSource.value?.id
            if (sourceId != null) {
                launchIO {
                    val lease = HttpServerService.acquire(this@PlayerActivity, sourceId)
                    if (lease != null && lease.port > 1) {
                        val rewrittenVideo = video.copyHttpServer(lease.port)
                        runOnUiThread {
                            var releaseNewLease = false
                            var previousLease: HttpServerService.Lease? = null
                            synchronized(httpServerLock) {
                                val latestVideo = viewModel.currentVideo.value
                                val selectionChanged = viewModel.selectedHosterVideoIndex.value != expectedSelection
                                if (isDestroyed || requestVersion != httpServerRequestVersion || selectionChanged || (latestVideo != null && video !== latestVideo)) {
                                    if (requestVersion == httpServerRequestVersion && selectionChanged) {
                                        pendingHttpServerVideo = null
                                    }
                                    releaseNewLease = true
                                } else if (player.isExiting) {
                                    // Keep pendingHttpServerVideo so onResume() retries playback.
                                    releaseNewLease = true
                                } else {
                                    previousLease = httpServerLease
                                    httpServerLease = lease
                                    currentHttpServerVideo = rewrittenVideo
                                    currentHttpServerOriginalVideo = video
                                    pendingHttpServerVideo = null
                                }
                            }
                            if (releaseNewLease) {
                                HttpServerService.release(this@PlayerActivity, lease)
                                return@runOnUiThread
                            }
                            if (previousLease != null && previousLease != lease) {
                                HttpServerService.release(this@PlayerActivity, previousLease)
                            }
                            setVideo(rewrittenVideo, position)
                        }
                    } else {
                        runOnUiThread {
                            val shouldReportError = synchronized(httpServerLock) {
                                if (requestVersion == httpServerRequestVersion) {
                                    val latestVideo = viewModel.currentVideo.value
                                    val selectionMatches = viewModel.selectedHosterVideoIndex.value == expectedSelection
                                    val videoMatches = latestVideo == null || video === latestVideo
                                    if (isDestroyed || !selectionMatches || !videoMatches) {
                                        pendingHttpServerVideo = null
                                        false
                                    } else if (player.isExiting) {
                                        // Keep pendingHttpServerVideo so onResume() retries playback.
                                        false
                                    } else {
                                        pendingHttpServerVideo = null
                                        true
                                    }
                                } else {
                                    false
                                }
                            }
                            if (shouldReportError) {
                                onVideoError("Failed to start extension HTTP server for source $sourceId")
                            }
                        }
                    }
                }
            } else {
                val shouldReportError = synchronized(httpServerLock) {
                    if (requestVersion == httpServerRequestVersion) {
                        val latestVideo = viewModel.currentVideo.value
                        val selectionMatches = viewModel.selectedHosterVideoIndex.value == expectedSelection
                        val videoMatches = latestVideo == null || video === latestVideo
                        if (isDestroyed || !selectionMatches || !videoMatches) {
                            pendingHttpServerVideo = null
                            false
                        } else if (player.isExiting) {
                            false
                        } else {
                            pendingHttpServerVideo = null
                            true
                        }
                    } else {
                        false
                    }
                }
                if (shouldReportError) {
                    onVideoError("Cannot start extension HTTP server: current source is null")
                }
            }
            return RestoreHttpServerResult.STARTED
        }
        val activeRequestVersion: Long
        val leaseToRelease = synchronized(httpServerLock) {
            if (video !== currentHttpServerVideo) {
                val latestVideo = viewModel.currentVideo.value
                if (latestVideo != null && video !== latestVideo) {
                    return RestoreHttpServerResult.SUPERSEDED
                }
                httpServerRequestVersion++
                activeRequestVersion = ++videoLoadVersion
                currentHttpServerVideo = null
                currentHttpServerOriginalVideo = null
                pendingHttpServerVideo = null
                httpServerLease.also { httpServerLease = null }
            } else {
                val latestVideo = viewModel.currentVideo.value
                val originalVideo = currentHttpServerOriginalVideo
                if (isDestroyed) {
                    return RestoreHttpServerResult.FAILED
                }
                if (latestVideo != null && originalVideo != null && originalVideo !== latestVideo) {
                    return RestoreHttpServerResult.SUPERSEDED
                }
                activeRequestVersion = ++videoLoadVersion
                null
            }
        }
        leaseToRelease?.let { HttpServerService.release(this, it) }

        if (!keepFallbackState && iptvLastVideoUrl != video.videoUrl) {
            iptvDirectFallbackUsed = false
            iptvReconnectAttempts = 0
        }
        iptvLastVideoUrl = video.videoUrl

        // Invalidate the previous load and detach its proxy session atomically before launching the next load.
        val loadId: Long
        val staleSid = synchronized(proxySessionLock) {
            loadId = playerLoadSeq.incrementAndGet()
            iptvProxySessionId.also { iptvProxySessionId = null }
        }
        if (!staleSid.isNullOrBlank()) {
            IptvWorkScheduler.runCleanupAsync { IptvHttpProxy.unregister(staleSid) }
        }
        resetLivePauseTracking()

        val isIptv = viewModel.isIptvMode()
        val isLive = viewModel.isLiveStreamMode()
        val mime = video.mimeType ?: if (isTv) "video/mp4" else null

        if (isIptv || isLive || iptvLivePropsApplied) {
            player.ensureSurfaceSynced()
            if (isIptv || isLive) {
                IptvWorkScheduler.markPlayerLaunching()
                if (!iptvSessionEntered) {
                    iptvSessionEntered = true
                    IptvWorkScheduler.enterPlayerSession()
                }
            }
            synchronized(videoLoadLock) {
                durationPollJob.getAndSet(null)?.cancel()
                viewModel.duration.update { 0f }
            }
            val useDirectFallback = iptvDirectFallbackUsed
            val isLoadingEp = viewModel.isLoadingEpisode.value
            val currentEp = viewModel.currentEpisode.value
            val preservePos = playerPreferences.preserveWatchingPosition().get()
            // Keep all proxy setup, MPVLib property batches, and loadfile off the UI thread so the
            // loading spinner animates smoothly and slow/dead streams can never trigger an ANR.
            if (!mpvControlExecutor.isShutdown) runCatching { lifecycleScope.launch(mpvControlDispatcher) {
                if (player.isExiting || !player.initialized || playerLoadSeq.get() != loadId || isVideoRequestStale(video, activeRequestVersion)) return@launch
                player.applySubtitlePreferences()
                MPVLib.setPropertyString("audio-display", "no")
                MPVLib.setPropertyString("vid", "auto")

                val isHttpIptv = isIptv &&
                    (video.videoUrl.startsWith("http://", ignoreCase = true) ||
                        video.videoUrl.startsWith("https://", ignoreCase = true)) &&
                    !isDashStreamUrl(video.videoUrl) &&
                    !IptvHttpProxy.isOwnProxyUrl(video.videoUrl)
                val proxyReg = if (isHttpIptv && !useDirectFallback) {
                    val headerMap = buildIptvHeaderMap(video)
                    val ua = headerMap.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value
                        ?: networkHelper.defaultUserAgentProvider()
                    IptvHttpProxy.register(
                        url = video.videoUrl,
                        baseClient = networkHelper.client,
                        headers = headerMap,
                        userAgent = ua,
                        isHls = isHlsStreamUrl(video.videoUrl),
                        isDash = isDashStreamUrl(video.videoUrl),
                    )
                } else {
                    null
                }
                var replacedSid: String? = null
                val ownsLoad = synchronized(proxySessionLock) {
                    if (player.isExiting || !player.initialized || playerLoadSeq.get() != loadId || isVideoRequestStale(video, activeRequestVersion)) {
                        false
                    } else {
                        if (proxyReg != null) {
                            replacedSid = iptvProxySessionId
                            iptvProxySessionId = proxyReg.sessionId
                        }
                        true
                    }
                }
                if (!replacedSid.isNullOrBlank()) {
                    val stale = replacedSid
                    IptvWorkScheduler.runCleanupAsync { IptvHttpProxy.unregister(stale) }
                }
                if (!ownsLoad) {
                    if (proxyReg != null) {
                        IptvWorkScheduler.runCleanupAsync { IptvHttpProxy.unregister(proxyReg.sessionId) }
                    }
                    return@launch
                }
                val viaProxy = proxyReg != null

                if (isLive) {
                    applyIptvLiveOptions(video, viaProxy = viaProxy)
                } else {
                    stopIptvCatchUp()
                    restoreNonLiveMpvOptions()
                    if (isIptv) {
                        applyIptvVodCompatOptions(viaProxy = viaProxy)
                    } else {
                        applyTelegramStreamingOptions(video)
                    }
                }
                if (viaProxy) {
                    // Proxy attaches User-Agent, Referer, and Origin upstream on every hop (manifests/keys/segments).
                    runCatching {
                        MPVLib.setPropertyString("http-header-fields", "")
                        MPVLib.setPropertyString("referrer", "")
                    }
                } else {
                    setHttpOptions(video)
                }
                mime?.let {
                    MPVLib.setOptionString("android-mime-type", it)
                }
                val startSeconds: Float? = if (isLive) {
                    runCatching { MPVLib.setPropertyString("start", "none") }
                    stopIptvWatchdog()
                    startIptvWatchdog(video, loadId)
                    null
                } else {
                    stopIptvWatchdog()
                    if (isLoadingEp) {
                        currentEp?.let { episode ->
                            val resumePosition = position
                                ?: if (episode.seen && !preservePos) {
                                    0L
                                } else {
                                    episode.last_second_seen
                                }
                            resumePosition / 1000F
                        }
                    } else {
                        player.timePos?.toFloat()
                    }
                }
                if (player.isExiting || !player.initialized || playerLoadSeq.get() != loadId || isVideoRequestStale(video, activeRequestVersion)) return@launch
                val isTorrent = video.videoUrl.startsWith(TorrentServerUtils.hostUrl) ||
                    video.videoUrl.startsWith("magnet") ||
                    video.videoUrl.endsWith(".torrent")
                if (isTorrent) {
                    launchIO {
                        TorrentServerService.start()
                        TorrentServerService.wait(10)
                        if (isVideoRequestStale(video, activeRequestVersion)) return@launchIO
                        torrentLinkHandler(video, activeRequestVersion, startSeconds)
                    }
                } else {
                    val targetUrl = proxyReg?.proxyUrl ?: parseVideoUrl(video.videoUrl)
                    if (isLive) {
                        MPVLib.command(arrayOf("loadfile", targetUrl))
                    } else {
                        loadFile(targetUrl, video.mpvArgs, startSeconds)
                    }
                }
            } }
            updateDiscordRPC(exitingPlayer = false)
            return RestoreHttpServerResult.STARTED
        }

        val shouldLaunchTorrent = synchronized(videoLoadLock) {
            if (isVideoRequestStale(video, activeRequestVersion)) return RestoreHttpServerResult.SUPERSEDED

            durationPollJob.getAndSet(null)?.cancel()
            viewModel.duration.update { 0f }

            // Re-apply saved subtitle properties before every file load. Some mpv
            // runtime defaults can overwrite options set during initialization.
            player.ensureSurfaceSynced()
            player.applySubtitlePreferences()
            MPVLib.setPropertyString("audio-display", "no")
            MPVLib.setPropertyString("vid", "auto")
            stopIptvCatchUp()
            stopIptvWatchdog()
            setHttpOptions(video)
            applyTelegramStreamingOptions(video)

            // Set mime-type for TV or if provided
            val mime = video.mimeType ?: if (isTv) "video/mp4" else null
            mime?.let {
                MPVLib.setOptionString("android-mime-type", it)
            }

            if (isVideoRequestStale(video, activeRequestVersion)) return RestoreHttpServerResult.SUPERSEDED

            val startSeconds: Float? = if (viewModel.isLoadingEpisode.value) {
                viewModel.currentEpisode.value?.let { episode ->
                    val preservePos = playerPreferences.preserveWatchingPosition().get()
                    val resumePosition = position
                        ?: if (episode.seen && !preservePos) {
                            0L
                        } else {
                            episode.last_second_seen
                        }
                    resumePosition / 1000F
                }
            } else {
                player.timePos?.toFloat()
            }
            if (isVideoRequestStale(video, activeRequestVersion)) return RestoreHttpServerResult.SUPERSEDED

            if (video.videoUrl.startsWith(TorrentServerUtils.hostUrl) ||
                video.videoUrl.startsWith("magnet") ||
                video.videoUrl.endsWith(".torrent")
            ) {
                startSeconds to true
            } else {
                loadFile(parseVideoUrl(video.videoUrl), video.mpvArgs, startSeconds)
                startSeconds to false
            }
        }
        val (pendingStartSeconds, launchTorrent) = shouldLaunchTorrent
        if (launchTorrent) {
            launchIO {
                TorrentServerService.start()
                TorrentServerService.wait(10)
                if (isVideoRequestStale(video, activeRequestVersion)) return@launchIO
                torrentLinkHandler(video, activeRequestVersion, pendingStartSeconds)
            }
        }
        updateDiscordRPC(exitingPlayer = false)
        return RestoreHttpServerResult.STARTED
    }

    private fun buildIptvHeaderMap(video: Video): Map<String, String> {
        val rawHeaders = video.headers ?: return emptyMap()
        val map = LinkedHashMap<String, String>()
        rawHeaders.toMultimap().forEach { (k, values) ->
            values.firstOrNull()?.takeIf { it.isNotBlank() }?.let { map[k] = it }
        }
        return map
    }

    private fun releaseIptvProxy() {
        val sid = synchronized(proxySessionLock) {
            iptvProxySessionId.also { iptvProxySessionId = null }
        }
        if (!sid.isNullOrBlank()) {
            IptvWorkScheduler.runCleanupAsync { IptvHttpProxy.unregister(sid) }
        }
    }

    private fun applyIptvVodCompatOptions(viaProxy: Boolean) {
        val props = listOf(
            "demuxer-lavf-o" to "allowed_extensions=ALL,extension_picky=0",
            "demuxer-lavf-hacks" to "yes",
            "demuxer-lavf-propagate-opts" to "yes",
            "hwdec-codecs" to "h264,hevc,mpeg4,mpeg2video,vp8,vp9,av1",
            "vd-lavc-fast" to "yes",
            "vd-lavc-threads" to "0",
            "cookies" to "no",
            "stream-lavf-o" to if (viaProxy) "" else "rw_timeout=15000000,tcp_nodelay=1",
        )
        val saved = iptvSavedMpvProps ?: LinkedHashMap<String, String>().also { iptvSavedMpvProps = it }
        props.forEach { (k, _) ->
            if (!saved.containsKey(k)) {
                saved[k] = runCatching { MPVLib.getPropertyString(k) }.getOrNull().orEmpty()
            }
        }
        props.forEach { (key, value) ->
            runCatching { MPVLib.setPropertyString(key, value) }
        }
        iptvLivePropsApplied = true
    }

    private fun isVideoRequestStale(video: Video, loadVersion: Long): Boolean =
        synchronized(httpServerLock) {
            if (isDestroyed || loadVersion != videoLoadVersion) {
                return true
            }
            val expectedVideo = if (video === currentHttpServerVideo) {
                currentHttpServerOriginalVideo
            } else {
                video
            }
            val latestVideo = viewModel.currentVideo.value
            latestVideo != null && expectedVideo != null && expectedVideo !== latestVideo
        }

    private fun loadFile(
        url: String,
        mpvArgs: List<Pair<String, String>> = emptyList(),
        startSeconds: Float? = null,
    ) {
        // Scope `sid`, `aid`, and `start` strictly to this file so they cannot leak across loads.
        val forcedOptions = listOf(
            "sid" to "no",
            "aid" to "no",
            "start" to if (startSeconds != null && startSeconds > 0f) "$startSeconds" else "0",
        )
        val effectiveArgs = withDashDemuxerIfNeeded(url, mpvArgs)
        val options = formatMpvOptions(effectiveArgs + forcedOptions)
        MPVLib.command(arrayOf("loadfile", url, "replace", "0", options))
    }

    private fun torrentLinkHandler(
        video: Video,
        requestVersion: Long,
        startSeconds: Float? = null,
    ) {
        val videoUrl = video.videoUrl
        val quality = video.quality
        var index = 0

        // check if link is from localSource
        if (videoUrl.startsWith("content://")) {
            val videoInputStream = applicationContext.contentResolver.openInputStream(Uri.parse(videoUrl))
            val torrent = TorrentServerApi.uploadTorrent(videoInputStream!!, quality, "", "", false)
            val torrentUrl = TorrentServerUtils.getTorrentPlayLink(torrent, 0)
            synchronized(videoLoadLock) {
                if (isVideoRequestStale(video, requestVersion)) return
                loadFile(torrentUrl, video.mpvArgs, startSeconds)
            }
            return
        }

        // check if link is from magnet, in that check if index is present
        if (videoUrl.startsWith("magnet")) {
            if (videoUrl.contains("index=")) {
                index = try {
                    videoUrl.substringAfter("index=").toInt()
                } catch (e: NumberFormatException) {
                    0
                }
            }
        }

        val currentTorrent = TorrentServerApi.addTorrent(videoUrl, quality, "", "", false)
        val videoTorrentUrl = TorrentServerUtils.getTorrentPlayLink(currentTorrent, index)
        synchronized(videoLoadLock) {
            if (isVideoRequestStale(video, requestVersion)) return
            loadFile(videoTorrentUrl, video.mpvArgs, startSeconds)
        }
    }

    /**
     * Called from the presenter if the initial load couldn't load the videos of the episode. In
     * this case the activity is closed and a toast is shown to the user.
     */
    private fun setInitialEpisodeError(error: Throwable) {
        viewModel.updateIsLoadingEpisode(false)
        viewModel.isLoading.value = false
        if (error is PlayerViewModel.ExceptionWithStringResource) {
            toast(error.stringResource)
        } else {
            toast(error.message)
        }
        logcat(LogPriority.ERROR, error)
        finish()
    }

    private fun isTelegramVideo(video: Video): Boolean {
        if (viewModel.isIptvMode()) return false
        return video.videoUrl.contains("127.0.0.1:49731") ||
            video.videoUrl.startsWith("http://127.0.0.1:") ||
            viewModel.isDirectVideoMode() ||
            viewModel.currentSource.value is ExternalCatalogueSource
    }

    private fun isHlsStreamUrl(url: String): Boolean {
        val clean = url.substringBefore('#').lowercase(java.util.Locale.US)
        val path = clean.substringBefore('?')
        return path.endsWith(".m3u8") || path.endsWith(".m3u") || path.contains(".smil/") || clean.contains("format=m3u8") || clean.contains("output=m3u8")
    }

    private fun isDashStreamUrl(url: String): Boolean {
        val clean = url.substringBefore('#').lowercase(java.util.Locale.US)
        val path = clean.substringBefore('?')
        return path.endsWith(".mpd") || clean.contains("format=mpd") || clean.contains("output=mpd")
    }

    private fun applyIptvLiveOptions(video: Video, viaProxy: Boolean = iptvProxySessionId != null) {
        val p = iptvLatencyProfile
        val isHttp = video.videoUrl.startsWith("http", ignoreCase = true)
        val isHls = isHlsStreamUrl(video.videoUrl)
        val isDash = isDashStreamUrl(video.videoUrl)
        val isAdaptive = isHls || isDash
        val rwMicros = p.timeoutSecs * 1_000_000L
        // Allow disguised HLS manifests/segments (.jpg/.png/.txt/extensionless) and drop http_multiple=1
        // which breaks single-connection IPTV servers with 403/503 or stalls.
        val demuxerFlags = when {
            viaProxy || isAdaptive -> "allowed_extensions=ALL,extension_picky=0"
            p == IptvLatencyProfile.ULTRA_FAST -> "allowed_extensions=ALL,extension_picky=0,fflags=+nobuffer+genpts"
            else -> "allowed_extensions=ALL,extension_picky=0,fflags=+genpts"
        }
        // NEVER run FFmpeg reconnect loop in front of local IptvHttpProxy (Connection: close).
        val streamLavfOpts = when {
            !isHttp || viaProxy -> ""
            isAdaptive -> "rw_timeout=$rwMicros,tcp_nodelay=1"
            iptvAutoReconnect -> "reconnect=1,reconnect_streamed=1,reconnect_on_network_error=1,reconnect_delay_max=${p.reconnectDelayMax},rw_timeout=$rwMicros,tcp_nodelay=1"
            else -> "rw_timeout=$rwMicros,tcp_nodelay=1"
        }
        val props = buildList {
            add("cache" to "yes")
            add("cache-pause" to "yes")
            add("cache-pause-initial" to "no")
            add("cache-pause-wait" to "1")
            add("cache-secs" to "${p.cacheSecs}")
            add("demuxer-readahead-secs" to "${p.readaheadSecs}")
            add("demuxer-max-bytes" to "${p.maxBytes}")
            add("demuxer-max-back-bytes" to "${p.backBytes}")
            add("demuxer-lavf-probesize" to "${p.probeSize}")
            add("demuxer-lavf-analyzeduration" to p.analyzeSecs)
            // Compatibility & fast decoding defaults matching Hikari's MpvEngine.
            add("demuxer-lavf-hacks" to "yes")
            add("demuxer-lavf-propagate-opts" to "yes")
            add("hwdec-codecs" to "h264,hevc,mpeg4,mpeg2video,vp8,vp9,av1")
            add("vd-lavc-fast" to "yes")
            add("vd-lavc-threads" to "0")
            // Always pick the highest-quality HLS variant so channels never appear artificially blocky.
            add("hls-bitrate" to "max")
            add("vd-lavc-skiploopfilter" to "default")
            add("deinterlace" to "auto")
            add("framedrop" to "vo")
            add("cookies" to "no")
            add("keep-open" to "no")
            add("network-timeout" to "${p.timeoutSecs}")
            add("force-seekable" to "no")
            add("hwdec" to if (iptvPreferHwDec) "mediacodec-copy,mediacodec" else "no")
            add("demuxer-lavf-o" to demuxerFlags)
            add("stream-lavf-o" to streamLavfOpts)
        }
        val saved = iptvSavedMpvProps ?: LinkedHashMap<String, String>().also { iptvSavedMpvProps = it }
        props.forEach { (k, _) ->
            if (!saved.containsKey(k)) {
                saved[k] = runCatching { MPVLib.getPropertyString(k) }.getOrNull().orEmpty()
            }
        }
        props.forEach { (key, value) ->
            runCatching { MPVLib.setPropertyString(key, value) }
                .onFailure { logcat(LogPriority.WARN, it) { "MPV live property $key=$value failed" } }
        }
        iptvLivePropsApplied = true
        if (iptvLiveCatchUp) startIptvCatchUp() else stopIptvCatchUp()
    }

    private fun startIptvWatchdog(video: Video, expectedLoadId: Long = playerLoadSeq.get()) {
        cancelIptvWatchdogTimer()
        val timeoutMs = (iptvLatencyProfile.timeoutSecs.coerceAtLeast(8) + 4) * 1_000L
        val pollMs = 1_000L
        val maxTicks = ((timeoutMs + pollMs - 1) / pollMs).toInt()
        iptvWatchdogJob = lifecycleScope.launchIO {
            var deadProxyError: IptvHttpProxy.ProxyError? = null
            for (tick in 1..maxTicks) {
                delay(pollMs)
                if (
                    player.isExiting ||
                    viewModel.isUserPaused() ||
                    !viewModel.isLiveStreamMode() ||
                    playerLoadSeq.get() != expectedLoadId ||
                    viewModel.currentVideo.value != video
                ) {
                    return@launchIO
                }
                val (hasVideo, hasPos) = withContext(mpvControlDispatcher) {
                    if (player.isExiting || !player.initialized) return@withContext false to false
                    ((MPVLib.getPropertyInt("width") ?: 0) > 0) to ((player.timePos ?: 0) > 0)
                }
                if (hasVideo || hasPos) return@launchIO
                val proxyErr = IptvHttpProxy.lastError(iptvProxySessionId)
                if (proxyErr != null && proxyErr.isPermanentHttp) {
                    deadProxyError = proxyErr
                    break
                }
                if (tick == maxTicks && proxyErr != null) {
                    deadProxyError = proxyErr
                }
            }
            if (
                player.isExiting ||
                viewModel.isUserPaused() ||
                !viewModel.isLiveStreamMode() ||
                playerLoadSeq.get() != expectedLoadId ||
                viewModel.currentVideo.value != video
            ) {
                return@launchIO
            }
            val stillLoading = viewModel.isLoadingEpisode.value || viewModel.isLoading.value
            val (hasVideo, hasPos) = withContext(mpvControlDispatcher) {
                if (player.isExiting || !player.initialized) return@withContext false to false
                ((MPVLib.getPropertyInt("width") ?: 0) > 0) to ((player.timePos ?: 0) > 0)
            }
            if (stillLoading && !hasVideo && !hasPos) {
                withUIContext {
                    if (
                        player.isExiting ||
                        viewModel.isUserPaused() ||
                        playerLoadSeq.get() != expectedLoadId ||
                        viewModel.currentVideo.value != video
                    ) {
                        return@withUIContext
                    }
                    if (deadProxyError != null && deadProxyError.isPermanentHttp) {
                        releaseIptvProxy()
                        viewModel.updateIsLoadingEpisode(false)
                        viewModel.isLoading.update { false }
                        showToast(deadProxyError.userMessage())
                        return@withUIContext
                    }
                    if (iptvProxySessionId != null && !iptvDirectFallbackUsed) {
                        iptvDirectFallbackUsed = true
                        setVideoInternal(video, 0L, keepFallbackState = true)
                    } else if (iptvAutoReconnect && iptvReconnectAttempts < 1) {
                        iptvReconnectAttempts++
                        iptvDirectFallbackUsed = false
                        showToast("Stream slow to respond, retrying...")
                        setVideoInternal(video, 0L, keepFallbackState = true)
                    } else {
                        viewModel.updateIsLoadingEpisode(false)
                        viewModel.isLoading.update { false }
                        showToast(deadProxyError?.userMessage() ?: "Channel timed out or may be offline / geo-blocked")
                    }
                }
            }
        }
    }

    private fun exitIptvModeForEpisode() {
        viewModel.clearDirectVideoMode()
        stopIptvWatchdog()
        stopIptvCatchUp()
        val staleSid = synchronized(proxySessionLock) {
            playerLoadSeq.incrementAndGet()
            iptvProxySessionId.also { iptvProxySessionId = null }
        }
        if (!staleSid.isNullOrBlank()) {
            IptvWorkScheduler.runCleanupAsync { IptvHttpProxy.unregister(staleSid) }
        }
        iptvChannelId = null
        iptvDirectFallbackUsed = false
        iptvReconnectAttempts = 0
        iptvLastVideoUrl = null
        IptvWorkScheduler.clearPlayerLaunching()
        if (iptvSessionEntered) {
            iptvSessionEntered = false
            IptvWorkScheduler.exitPlayerSession()
        }
        if (iptvLivePropsApplied && !mpvControlExecutor.isShutdown) {
            runCatching {
                lifecycleScope.launch(mpvControlDispatcher) {
                    if (!player.isExiting && player.initialized) {
                        restoreNonLiveMpvOptions()
                    }
                }
            }
        }
    }

    private fun applyObservedUnpause() {
        lastKnownPaused = false
        hasUnpausedSinceLoad = true
        viewModel.syncPausedFromObserver(false)
        if (viewModel.isLiveStreamMode()) {
            if (iptvLiveCatchUp && iptvCatchUpJob?.isActive != true) startIptvCatchUp()
            val active = viewModel.currentVideo.value
            if (active != null && (viewModel.isLoadingEpisode.value || viewModel.isLoading.value)) startIptvWatchdog(active)
        }
        runOnUiThread {
            if (isFinishing || isDestroyed || player.isExiting) return@runOnUiThread
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (isPipSupportedAndEnabled) {
                runCatching {
                    setPictureInPictureParams(createPipParams())
                }
            }
        }
        updateDiscordRPC(exitingPlayer = false)
    }

    internal fun resetLivePauseTracking() {
        hasUnpausedSinceLoad = false
        lastMpvKeyEventMs = 0L
    }

    private fun cancelIptvWatchdogTimer() {
        iptvWatchdogJob?.cancel(); iptvWatchdogJob = null
    }

    private fun stopIptvWatchdog() {
        cancelIptvWatchdogTimer()
        iptvStableJob?.cancel(); iptvStableJob = null
        iptvMetricsJob?.cancel(); iptvMetricsJob = null
    }

    private fun restoreNonLiveMpvOptions() {
        if (!iptvLivePropsApplied) return
        iptvLivePropsApplied = false
        val saved = iptvSavedMpvProps
        iptvSavedMpvProps = null
        val hw = if (decoderPreferences.tryHWDecoding().get()) "mediacodec-copy,mediacodec" else "no"
        val defaults = mapOf(
            "cache" to "yes", "cache-pause" to "yes", "cache-pause-initial" to "no", "cache-pause-wait" to "1",
            "cache-secs" to "60", "demuxer-readahead-secs" to "60", "framedrop" to "no", "cookies" to "yes",
            "keep-open" to "yes", "force-seekable" to "auto", "demuxer-lavf-probesize" to "0",
            "demuxer-lavf-analyzeduration" to "0", "demuxer-lavf-o" to "", "stream-lavf-o" to "",
            "network-timeout" to "60", "hls-bitrate" to "max", "hwdec" to hw,
            "demuxer-lavf-hacks" to "yes", "demuxer-lavf-propagate-opts" to "no", "tls-verify" to "yes",
            "hwdec-codecs" to "h264,hevc,vp8,vp9,mpeg4,mpeg2video,av1",
            "vd-lavc-fast" to "no", "vd-lavc-threads" to "0",
            "vd-lavc-skiploopfilter" to "default", "deinterlace" to "no", "referrer" to "",
        )
        defaults.forEach { (k, fallback) ->
            if (k == "referrer" || k == "tls-verify" || saved?.containsKey(k) == true) {
                val v = saved?.get(k)?.takeIf { it.isNotEmpty() } ?: fallback
                runCatching { MPVLib.setPropertyString(k, v) }
            }
        }
        if (saved?.containsKey("demuxer-max-bytes") == true || saved?.containsKey("demuxer-max-back-bytes") == true) {
            player.restoreCache()
        }
    }

    private fun startIptvCatchUp() {
        stopIptvCatchUp()
        val catchUpId = iptvCatchUpSeq.get()
        val lagLimit = iptvLatencyProfile.catchUpLagSecs
        val resumeLimit = lagLimit * 0.55
        iptvCatchUpJob = lifecycleScope.launchIO {
            try {
                while (!player.isExiting && viewModel.isLiveStreamMode() && iptvLiveCatchUp && iptvCatchUpSeq.get() == catchUpId) {
                    delay(4_000L)
                    if (lastKnownPaused || player.isExiting || iptvCatchUpSeq.get() != catchUpId) continue
                    withContext(mpvControlDispatcher) {
                        if (player.isExiting || !player.initialized || lastKnownPaused || iptvCatchUpSeq.get() != catchUpId) return@withContext
                        val cachedSecs = runCatching { MPVLib.getPropertyDouble("demuxer-cache-duration") }.getOrNull() ?: 0.0
                        synchronized(iptvCatchUpLock) {
                            if (iptvCatchUpSeq.get() != catchUpId || lastKnownPaused || player.isExiting) return@synchronized
                            if (!iptvCatchingUp && cachedSecs > lagLimit) {
                                iptvBaseSpeed = viewModel.playbackSpeed.value.toDouble().coerceAtLeast(0.25)
                                iptvCatchingUp = true
                                runCatching { MPVLib.setPropertyDouble("speed", (iptvBaseSpeed * 1.05).coerceAtMost(4.0)) }
                            } else if (iptvCatchingUp && cachedSecs <= resumeLimit) {
                                iptvCatchingUp = false
                                runCatching { MPVLib.setPropertyDouble("speed", iptvBaseSpeed) }
                            }
                        }
                    }
                }
            } finally {
                synchronized(iptvCatchUpLock) {
                    if (iptvCatchUpSeq.get() == catchUpId && iptvCatchingUp && !player.isExiting) {
                        iptvCatchingUp = false
                        val resetSpeed = iptvBaseSpeed
                        runCatching {
                            mpvControlExecutor.execute {
                                if (!player.isExiting && player.initialized) {
                                    runCatching { MPVLib.setPropertyDouble("speed", resetSpeed) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun stopIptvCatchUp() {
        synchronized(iptvCatchUpLock) {
            iptvCatchUpSeq.incrementAndGet()
            iptvCatchUpJob?.cancel(); iptvCatchUpJob = null
            if (iptvCatchingUp && !player.isExiting) {
                iptvCatchingUp = false
                runCatching { MPVLib.setPropertyDouble("speed", iptvBaseSpeed) }
            }
        }
    }

    private fun applyTelegramStreamingOptions(video: Video) {
        // Keep MPV's native demuxer/lavf defaults and full buffer (matching AniZen).
        // Overriding probesize, analyzeduration, stream-lavf-o reconnect, or shrinking
        // demuxer-max-bytes to 20-24 MB slows startup, hurts buffering, and breaks probing.
        player.restoreCache()
        applyTelegramVideoFilter(video.videoUrl)
    }

    @Suppress("MagicNumber")
    private fun applyTelegramVideoFilter(url: String, actualWidth: Int = 0, actualHeight: Int = 0) {
        val actualShort = if (actualWidth > 0 && actualHeight > 0) {
            minOf(actualWidth, actualHeight)
        } else {
            0
        }
        val qParam = if (url.contains("127.0.0.1:49731")) {
            Uri.parse(url).getQueryParameter("q").orEmpty()
        } else {
            ""
        }
        val targetQ = qParam.toIntOrNull()
        val needsScale = targetQ != null &&
            targetQ in 240..2160 &&
            (actualShort == 0 || targetQ < actualShort)
        synchronized(tgScaleLock) {
            if (needsScale) {
                if (tgScaleActive) {
                    MPVLib.command(arrayOf("vf", "remove", TG_SCALE_LABEL))
                }
                MPVLib.command(arrayOf("vf", "add", "$TG_SCALE_LABEL:scale=-2:$targetQ"))
                tgScaleActive = true
            } else if (tgScaleActive) {
                MPVLib.command(arrayOf("vf", "remove", TG_SCALE_LABEL))
                tgScaleActive = false
            }
        }
    }

    private fun parseVideoUrl(videoUrl: String): String {
        return Uri.parse(videoUrl).resolveUri(this)
            ?: videoUrl
    }

    private fun clearHttpOptionsIfApplied() {
        if (!appliedHttpOptions) return
        MPVLib.setOptionString("http-header-fields", "")
        MPVLib.setOptionString("user-agent", "")
        appliedHttpOptions = false
    }

    private fun setHttpOptions(video: Video) {
        if (viewModel.isEpisodeOnline() != true) {
            clearHttpOptionsIfApplied()
            return
        }
        val source = viewModel.currentSource.value as? AnimeHttpSource

        val rawHeaders = video.headers ?: source?.headers
        if (rawHeaders == null || rawHeaders.size == 0) {
            clearHttpOptionsIfApplied()
            if (viewModel.isIptvMode()) {
                runCatching {
                    MPVLib.setPropertyString("http-header-fields", "")
                    MPVLib.setPropertyString("referrer", "")
                    MPVLib.setPropertyString("user-agent", networkHelper.defaultUserAgentProvider())
                }
            }
            return
        }
        val headers = rawHeaders
            .toMultimap()
            .mapValues { it.value.firstOrNull() ?: "" }
            .toMutableMap()

        if (headers.isEmpty()) {
            clearHttpOptionsIfApplied()
            return
        }

        val existingUaKey = headers.keys.firstOrNull { it.equals("User-Agent", ignoreCase = true) }
        val userAgent = if (existingUaKey == null || headers[existingUaKey].isNullOrEmpty()) {
            networkHelper.defaultUserAgentProvider().also { headers["User-Agent"] = it }
        } else {
            headers[existingUaKey]
        }

        if (viewModel.isIptvMode()) {
            val refKey = headers.keys.firstOrNull { it.equals("Referer", ignoreCase = true) || it.equals("Referrer", ignoreCase = true) }
            val referrerValue = refKey?.let { headers[it] }.orEmpty()
            val extraHeaderString = headers
                .filterKeys {
                    !it.equals("User-Agent", ignoreCase = true) &&
                        !it.equals("Referer", ignoreCase = true) &&
                        !it.equals("Referrer", ignoreCase = true)
                }
                .map { it.key + ": " + it.value.replace(",", "\\,") }
                .joinToString(",")
            runCatching {
                MPVLib.setPropertyString("http-header-fields", extraHeaderString)
                MPVLib.setPropertyString("referrer", referrerValue)
                userAgent?.let { MPVLib.setPropertyString("user-agent", it) }
            }
        } else {
            val httpHeaderString = headers.map {
                it.key + ": " + it.value.replace(",", "\\,")
            }.joinToString(",")
            MPVLib.setOptionString("http-header-fields", httpHeaderString)
            // Also set the global user-agent for this specific video request to be safe,
            // as some MPV versions prioritize it over the fields string.
            userAgent?.let {
                MPVLib.setOptionString("user-agent", it)
            }
        }
        appliedHttpOptions = true
    }

    /**
     * Called from the presenter when a screenshot is ready to be shared. It shows Android's
     * default sharing tool.
     */
    private fun onShareImageResult(uri: Uri, seconds: String) {
        val anime = viewModel.currentAnime.value ?: return
        val episode = viewModel.currentEpisode.value ?: return

        val intent = uri.toShareIntent(
            context = applicationContext,
            message = stringResource(MR.strings.share_screenshot_info, anime.title, episode.name, seconds),
        )
        startActivity(Intent.createChooser(intent, stringResource(MR.strings.action_share)))
    }

    /**
     * Called from the presenter when a screenshot is saved or fails. It shows a message
     * or logs the event depending on the [result].
     */
    private fun onSaveImageResult(result: PlayerViewModel.SaveImageResult) {
        when (result) {
            is PlayerViewModel.SaveImageResult.Success -> {
                toast(MR.strings.picture_saved)
            }
            is PlayerViewModel.SaveImageResult.Error -> {
                logcat(LogPriority.ERROR, result.error)
            }
        }
    }

    /**
     * Called from the presenter when a screenshot is set as cover or fails.
     * It shows a different message depending on the [result].
     */
    private fun onSetAsCoverResult(result: SetAsCover) {
        toast(
            when (result) {
                SetAsCover.Success -> MR.strings.cover_updated
                SetAsCover.AddToLibraryFirst -> MR.strings.notification_first_add_to_library
                SetAsCover.Error -> MR.strings.notification_cover_update_failed
            },
        )
    }

    // TODO: exception java.util.ConcurrentModificationException:
    //  UPDATE: MAY HAVE BEEN FIXED
    // at java.lang.Object java.util.ArrayList$Itr.next() (ArrayList.java:860)
    // at void eu.kanade.tachiyomi.ui.player.PlayerActivity.fileLoaded() (PlayerActivity.kt:1874)
    // at void eu.kanade.tachiyomi.ui.player.PlayerActivity.event(int) (PlayerActivity.kt:1566)
    // at void is.xyz.mpv.MPVLib.event(int) (MPVLib.java:86)
    private fun setMpvOptions() {
        if (player.isExiting) return
        val video = viewModel.currentVideo.value ?: return
        if (listOf("file", "content", "data").none { video.videoUrl.startsWith(it) }) {
            return
        }
        try {
            val rawMetadata = MPVLib.getPropertyString("metadata") ?: return
            val metadata = Json.decodeFromString<Map<String, String>>(rawMetadata)
            val opts = metadata[Video.MPV_ARGS_TAG]
                ?.split(";")
                ?.mapNotNull { entry ->
                    val parts = entry.split("=", limit = 2)
                    if (parts.size == 2 && parts[0].isNotBlank()) parts[0] to parts[1] else null
                }
                ?: return
            opts.forEach { (option, value) ->
                if (option in SAFE_METADATA_MPV_OPTIONS) {
                    MPVLib.setPropertyString(option, value)
                }
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to read video metadata" }
        }
    }

    private suspend fun fileLoaded(expectedLoadId: Long, expectedVideo: Video?) {
        if (player.isExiting || playerLoadSeq.get() != expectedLoadId) return
        if (viewModel.isIptvMode() || viewModel.isLiveStreamMode()) {
            IptvWorkScheduler.clearPlayerLaunching()
        }
        setMpvOptions()
        // Apply after mpv has created the subtitle tracks as well as before
        // loadfile; per-file subtitle defaults can otherwise win at this point.
        player.applySubtitlePreferences()
        viewModel.resetEpisodeChapters()
        setMpvMediaTitle()
        setupPlayerOrientation()
        setupChapters()
        if (!mpvControlExecutor.isShutdown && !player.isExiting) {
            try {
                withContext(mpvControlDispatcher) {
                    if (!player.isExiting && player.initialized) ensureRealVideoTrackSelected()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                // Player is shutting down.
            }
        }
        setupTracks()
        // Reset global `start` after normal load completes so it cannot leak into later loads.
        runCatching { MPVLib.setPropertyString("start", "0") }
        val expectedLoadVersion = synchronized(httpServerLock) { videoLoadVersion }
        val loadedDuration = refreshDurationFromMpv(expectedLoadVersion)
        if (!viewModel.isLiveStreamMode() && (loadedDuration == null || loadedDuration < SHORT_DURATION_RECHECK_SECS)) {
            scheduleDurationRefresh(expectedLoadVersion)
        }
        // Keep iptvWatchdogJob running so streams that stall after FILE_LOADED still time out;
        // only replace per-load stability and metrics jobs for the matching load.
        if (playerLoadSeq.get() != expectedLoadId) return
        iptvStableJob?.cancel(); iptvStableJob = null
        iptvMetricsJob?.cancel(); iptvMetricsJob = null
        val loadedVideo = expectedVideo ?: viewModel.currentVideo.value
        if (viewModel.isLiveStreamMode() && loadedVideo != null) {
            iptvStableJob = lifecycleScope.launchIO {
                delay(10_000L)
                val playing = withContext(mpvControlDispatcher) {
                    if (player.isExiting || !player.initialized) return@withContext false
                    (MPVLib.getPropertyInt("width") ?: 0) > 0 || (player.timePos ?: 0) > 0
                }
                if (!player.isExiting && playerLoadSeq.get() == expectedLoadId && viewModel.currentVideo.value == loadedVideo && playing) {
                    iptvReconnectAttempts = 0
                }
            }
        }
        val chId = iptvChannelId
        if (viewModel.isIptvMode() && !chId.isNullOrBlank() && loadedVideo != null) {
            iptvMetricsJob = lifecycleScope.launchIO {
                var h = 0
                repeat(6) {
                    delay(1_500L)
                    if (player.isExiting || playerLoadSeq.get() != expectedLoadId || viewModel.currentVideo.value != loadedVideo) return@launchIO
                    val sample = withContext(mpvControlDispatcher) {
                        if (player.isExiting || !player.initialized) return@withContext 0 to 0
                        val sampledH = MPVLib.getPropertyInt("video-params/h") ?: MPVLib.getPropertyInt("height") ?: 0
                        if (sampledH <= 0) return@withContext 0 to 0
                        val bps = runCatching { MPVLib.getPropertyDouble("video-bitrate") }.getOrNull()
                            ?: runCatching { MPVLib.getPropertyDouble("current-tracks/video/demux-bitrate") }.getOrNull()
                            ?: 0.0
                        val hlsBps = runCatching { MPVLib.getPropertyDouble("current-tracks/video/hls-bitrate") }.getOrNull() ?: 0.0
                        val kbps = ((if (bps > 0.0) bps else hlsBps) / 1000.0).toInt()
                        sampledH to kbps
                    }
                    h = sample.first
                    if (h > 0) {
                        val effectiveKbps = sample.second
                        if (effectiveKbps > 0 || it >= 2) {
                            runCatching {
                                Injekt.get<eu.kanade.tachiyomi.data.iptv.IptvRepository>()
                                    .recordPlaybackMetrics(chId, h, effectiveKbps)
                            }
                            return@launchIO
                        }
                    }
                }
            }
        }
        viewModel.isLoading.update { viewModel.pausedForCache.value }
        val activeVideoUrl = viewModel.currentVideo.value?.videoUrl.orEmpty()
        val isTelegramStream = !viewModel.isIptvMode() && (viewModel.isDirectVideoMode() ||
            viewModel.currentSource.value is TelegramCatalogueSource ||
            activeVideoUrl.contains("127.0.0.1:49731"))
        if (isTelegramStream) {
            lifecycleScope.launchIO {
                var w = MPVLib.getPropertyInt("width") ?: 0
                var h = MPVLib.getPropertyInt("height") ?: 0
                var tries = 0
                while ((w <= 0 || h <= 0) && tries < TG_PROBE_ATTEMPTS && !player.isExiting) {
                    delay(TG_PROBE_DELAY_MS)
                    w = MPVLib.getPropertyInt("width") ?: 0
                    h = MPVLib.getPropertyInt("height") ?: 0
                    tries++
                }
                if (!player.isExiting && (w > 0 || h > 0)) {
                    val displayShort = Td.displayShortSide(this@PlayerActivity)
                    val chosen = viewModel.updateTelegramVideoResolution(w, h, displayShort)
                    val targetUrl = chosen?.videoUrl ?: activeVideoUrl
                    if (targetUrl.isNotBlank()) {
                        withUIContext {
                            if (!player.isExiting) {
                                applyTelegramVideoFilter(targetUrl, w, h)
                            }
                        }
                    }
                }
            }
        }
        viewModel.restoreAspectRatio()

        // aniSkip stuff
        viewModel.waitingSkipIntro = playerPreferences.waitingTimeIntroSkip().get()
        lifecycleScope.launchIO {
            var effectiveDuration = player.duration ?: viewModel.duration.value.toInt()
            var tries = 0
            while (effectiveDuration <= 0 && tries < ANISKIP_DURATION_POLL_ATTEMPTS && !player.isExiting) {
                delay(ANISKIP_DURATION_POLL_DELAY_MS)
                effectiveDuration = player.duration ?: viewModel.duration.value.toInt()
                tries++
            }
            val aniSkipAllowed = viewModel.introSkipEnabled &&
                playerPreferences.aniSkipEnabled().get() &&
                !(playerPreferences.disableAniSkipOnChapters().get() && viewModel.hasEmbeddedChapters())
            if (!player.isExiting && aniSkipAllowed) {
                val resolvedDuration = effectiveDuration.takeIf { it > 0 }
                viewModel.aniSkipResponse(resolvedDuration)?.let { stamps ->
                    viewModel.setAniSkipStamps(stamps, resolvedDuration)
                    viewModel.setChapter(viewModel.pos.value)
                }
            }
        }
        updateDiscordRPC(exitingPlayer = false)
    }

    private fun updateDurationFromMpv(rawDuration: Double) {
        if (!rawDuration.isFinite() || rawDuration <= 0.0) return
        val seconds = rawDuration.toFloat()
        if (viewModel.duration.value != seconds) {
            viewModel.duration.update { seconds }
        }
    }

    private fun refreshDurationFromMpv(
        expectedLoadVersion: Long = synchronized(httpServerLock) { videoLoadVersion },
    ): Double? {
        if (!player.initialized || player.isExiting) return null
        val doubleDuration = MPVLib.getPropertyDouble("duration")
            ?.takeIf { it.isFinite() && it > 0.0 }
        val resolved = doubleDuration
            ?: MPVLib.getPropertyInt("duration")?.takeIf { it > 0 }?.toDouble()
        if (resolved != null) {
            synchronized(videoLoadLock) {
                val stillCurrent = synchronized(httpServerLock) {
                    !isDestroyed && !player.isExiting && videoLoadVersion == expectedLoadVersion
                }
                if (!stillCurrent) return null
                updateDurationFromMpv(resolved)
            }
        }
        return resolved
    }

    private fun scheduleDurationRefresh(
        expectedLoadVersion: Long = synchronized(httpServerLock) { videoLoadVersion },
    ) {
        val stillCurrentBeforeLaunch = synchronized(httpServerLock) {
            !isDestroyed && !player.isExiting && videoLoadVersion == expectedLoadVersion
        }
        if (!stillCurrentBeforeLaunch) return
        val newJob = lifecycleScope.launchIO {
            var tries = 0
            while (tries < DURATION_POLL_ATTEMPTS && !player.isExiting) {
                val stillCurrent = synchronized(httpServerLock) {
                    !isDestroyed && !player.isExiting && videoLoadVersion == expectedLoadVersion
                }
                if (!stillCurrent) break
                val current = refreshDurationFromMpv(expectedLoadVersion)
                if (current != null && current >= SHORT_DURATION_RECHECK_SECS) break
                delay(DURATION_POLL_DELAY_MS)
                tries++
            }
        }
        val jobToCancel = synchronized(httpServerLock) {
            if (isDestroyed || player.isExiting || videoLoadVersion != expectedLoadVersion) {
                newJob
            } else {
                durationPollJob.getAndSet(newJob)
            }
        }
        jobToCancel?.cancel()
    }

    @Suppress("CyclomaticComplexMethod")
    private fun ensureRealVideoTrackSelected() {
        val count = MPVLib.getPropertyInt("track-list/count") ?: 0
        if (count <= 1) return
        var selectedIsImage = false
        var selectedRealVidId: Int? = null
        var firstRealVidId: Int? = null
        for (i in 0 until count) {
            if (MPVLib.getPropertyString("track-list/$i/type") != "video") continue
            val isAlbumArt = MPVLib.getPropertyBoolean("track-list/$i/albumart") == true
            val codec = MPVLib.getPropertyString("track-list/$i/codec").orEmpty().lowercase()
            val isImg = isAlbumArt || codec in IMAGE_TRACK_CODECS
            val selected = MPVLib.getPropertyBoolean("track-list/$i/selected") == true
            val id = MPVLib.getPropertyInt("track-list/$i/id") ?: continue
            if (!isImg && firstRealVidId == null) {
                firstRealVidId = id
            }
            if (selected) {
                if (isImg) {
                    selectedIsImage = true
                } else {
                    selectedRealVidId = id
                }
            }
        }
        if ((selectedIsImage || selectedRealVidId == null) && firstRealVidId != null) {
            MPVLib.setPropertyInt("vid", firstRealVidId)
        }
    }

    private fun setupTracks() {
        if (player.isExiting) return
        viewModel.isLoadingTracks.update { _ -> false }
        viewModel.loadTracks(synchronized(httpServerLock) { currentHttpServerVideo })
    }

    private fun setupChapters() {
        if (player.isExiting) return

        val timestamps = viewModel.currentVideo.value?.timestamps?.takeIf { it.isNotEmpty() }
            ?.map { timestamp ->
                if (timestamp.name.isEmpty() && timestamp.type != ChapterType.Other) {
                    timestamp.copy(
                        name = timestamp.type.getStringRes()?.let(::stringResource) ?: "",
                    )
                } else {
                    timestamp
                }
            }
            ?: return

        viewModel.setSourceTimestamps(timestamps, player.duration)
        viewModel.setChapter(viewModel.pos.value)
    }

    private fun setMpvMediaTitle() {
        if (player.isExiting) return
        val anime = viewModel.currentAnime.value
        val episode = viewModel.currentEpisode.value
        if (anime == null || episode == null) {
            val fallbackTitle = viewModel.mediaTitle.value
            if (fallbackTitle.isNotBlank()) {
                MPVLib.setPropertyString("force-media-title", fallbackTitle)
            }
            return
        }

        // Write to mpv table
        MPVLib.setPropertyString("user-data/current-anime/episode-title", episode.name)

        val epNumber = episode.episode_number.let { number ->
            if (ceil(number) == floor(number)) number.toInt() else number
        }.toString().padStart(2, '0')

        val title = stringResource(
            MR.strings.mpv_media_title,
            anime.title,
            epNumber,
            episode.name,
        )

        MPVLib.setPropertyString("force-media-title", title)
    }

    private fun endFile(eofReached: Boolean) {
        if (eofReached && viewModel.isIptvMode()) {
            val proxyErr = IptvHttpProxy.lastError(iptvProxySessionId)
            if (proxyErr != null) {
                onVideoError(proxyErr.userMessage())
                return
            }
            val expectedVideo = viewModel.currentVideo.value
            val expectedLoadId = playerLoadSeq.get()
            if (
                viewModel.isLiveStreamMode() &&
                iptvAutoReconnect &&
                !player.isExiting &&
                !viewModel.isUserPaused() &&
                expectedVideo != null &&
                iptvReconnectAttempts < MAX_LIVE_RECONNECT_ATTEMPTS
            ) {
                runOnUiThread {
                    if (
                        player.isExiting ||
                        viewModel.isUserPaused() ||
                        !viewModel.isLiveStreamMode() ||
                        !iptvAutoReconnect ||
                        playerLoadSeq.get() != expectedLoadId ||
                        viewModel.currentVideo.value != expectedVideo ||
                        iptvReconnectAttempts >= MAX_LIVE_RECONNECT_ATTEMPTS
                    ) {
                        return@runOnUiThread
                    }
                    iptvReconnectAttempts++
                    iptvDirectFallbackUsed = false
                    logcat(LogPriority.WARN) { "IPTV live stream ended unexpectedly, reconnecting ($iptvReconnectAttempts/$MAX_LIVE_RECONNECT_ATTEMPTS)" }
                    setVideoInternal(expectedVideo, 0L, keepFallbackState = true)
                }
                return
            }
        }
        if (eofReached && playerPreferences.autoplayEnabled().get()) {
            viewModel.changeEpisode(previous = false, autoPlay = true)
        }
    }
    fun onVideoError(errorMessage: String) {
        if (player.isExiting) return
        stopIptvWatchdog()
        if (viewModel.isIptvMode()) {
            val proxyErr = IptvHttpProxy.lastError(iptvProxySessionId)
            val active = viewModel.currentVideo.value
            if (proxyErr != null && proxyErr.isPermanentHttp) {
                releaseIptvProxy()
                val msg = proxyErr.userMessage()
                logcat(LogPriority.ERROR) { "IPTV permanent error: $msg ($errorMessage)" }
                showToast(msg)
                viewModel.setCurrentVideoError()
                viewModel.updateIsLoadingEpisode(false)
                viewModel.isLoading.value = false
                viewModel.setIsStopped(true)
                return
            }
            if (iptvProxySessionId != null && !iptvDirectFallbackUsed && active != null) {
                iptvDirectFallbackUsed = true
                logcat(LogPriority.WARN) { "IPTV proxy failed (${proxyErr?.userMessage() ?: errorMessage}), trying direct stream" }
                setVideoInternal(active, 0L, keepFallbackState = true)
                return
            }
            if (viewModel.isLiveStreamMode() && iptvAutoReconnect && iptvReconnectAttempts < 1 && active != null) {
                iptvReconnectAttempts++
                iptvDirectFallbackUsed = false
                logcat(LogPriority.WARN) { "IPTV live error, retrying once: ${proxyErr?.userMessage() ?: errorMessage}" }
                setVideoInternal(active, 0L, keepFallbackState = true)
                return
            }
            releaseIptvProxy()
            val finalMsg = proxyErr?.userMessage() ?: errorMessage
            logcat(LogPriority.ERROR) { "IPTV error: $finalMsg" }
            showToast(finalMsg)
            viewModel.setCurrentVideoError()
            viewModel.updateIsLoadingEpisode(false)
            viewModel.isLoading.value = false
            viewModel.setIsStopped(true)
            return
        }
        logcat(LogPriority.ERROR) { errorMessage }
        showToast(errorMessage)

        viewModel.setCurrentVideoError()

        if (playerPreferences.switchOnFailure().get()) {
            if (!viewModel.loadBestVideo()) {
                runOnUiThread { finish() }
            }
        } else {
            viewModel.updateIsLoadingEpisode(false)
            viewModel.isLoading.value = false
            viewModel.setIsStopped(true)
        }
    }

    // AM (DISCORD) -->
    private fun updateDiscordRPC(exitingPlayer: Boolean) {
        if (!connectionsPreferences.enableDiscordRPC().get()) return

        viewModel.viewModelScope.launchIO {
            try {
                if (!exitingPlayer) {
                    val anime = viewModel.currentAnime.value ?: return@launchIO
                    val episode = viewModel.currentEpisode.value ?: return@launchIO
                    val isPaused = player.paused == true

                    val (startTime, endTime) = if (isPaused) {
                        Pair(null, null)
                    } else {
                        val currentPosition = viewModel.pos.value.toLong() * 1000
                        val duration = player.duration?.toLong()?.times(1000) ?: 1440000L

                        val startTimestamp = Calendar.getInstance().apply {
                            timeInMillis = System.currentTimeMillis() - currentPosition
                        }
                        val endTimestamp = Calendar.getInstance().apply {
                            timeInMillis = startTimestamp.timeInMillis
                            add(Calendar.MILLISECOND, duration.toInt())
                        }
                        Pair(startTimestamp.timeInMillis, endTimestamp.timeInMillis)
                    }

                    val formattedEpisodeNumber = episode.name

                    DiscordRPCService.setPlayerActivity(
                        context = this@PlayerActivity,
                        PlayerData(
                            incognitoMode = viewModel.currentSource.value?.isNsfw() == true || viewModel.incognitoMode,
                            animeId = anime.id,
                            animeTitle = anime.ogTitle,
                            thumbnailUrl = anime.thumbnailUrl ?: "",
                            episodeNumber = formattedEpisodeNumber,
                            startTimestamp = startTime,
                            endTimestamp = endTime,
                            isPaused = isPaused,
                        ),
                    )
                } else {
                    val lastUsedScreen = DiscordRPCService.lastUsedScreen
                    DiscordRPCService.setAnimeScreen(this@PlayerActivity, lastUsedScreen)
                }
            } catch (e: Exception) {
                logcat(LogPriority.ERROR) { "Error updating Discord RPC: ${e.message}" }
            }
        }
    }
}

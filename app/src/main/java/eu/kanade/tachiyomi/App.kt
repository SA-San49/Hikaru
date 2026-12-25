package eu.kanade.tachiyomi

import android.annotation.SuppressLint
import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import android.webkit.WebView
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.work.Configuration
import androidx.work.WorkManager
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.allowRgb565
import coil3.request.crossfade
import coil3.util.DebugLogger
import com.elvishew.xlog.LogConfiguration
import com.elvishew.xlog.LogLevel
import com.elvishew.xlog.XLog
import com.elvishew.xlog.printer.AndroidPrinter
import com.elvishew.xlog.printer.Printer
import com.elvishew.xlog.printer.file.backup.NeverBackupStrategy
import com.elvishew.xlog.printer.file.naming.DateFileNameGenerator
import com.hippo.unifile.UniFile
import dev.mihon.injekt.patchInjekt
import eu.kanade.domain.DomainModule
import eu.kanade.domain.KMKDomainModule
import eu.kanade.domain.SYDomainModule
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.connections.service.ConnectionsPreferences
import eu.kanade.domain.sync.SyncPreferences
import eu.kanade.domain.ui.UiPreferences
import eu.kanade.domain.ui.model.setAppCompatDelegateThemeMode
import eu.kanade.tachiyomi.core.security.PrivacyPreferences
import eu.kanade.tachiyomi.crash.CrashActivity
import eu.kanade.tachiyomi.crash.GlobalExceptionHandler
import eu.kanade.tachiyomi.data.coil.AdaptivePosterFetcher
import eu.kanade.tachiyomi.data.coil.AdaptivePosterKeyer
import mihon.feature.announcements.AnnouncementImageFetcher
import mihon.feature.announcements.AnnouncementImageKeyer
import mihon.feature.airingschedule.SchedulePosterCacheManager
import eu.kanade.tachiyomi.data.coil.PosterResampleExecutor
import eu.kanade.tachiyomi.data.coil.AnimeCoverFetcher
import eu.kanade.tachiyomi.data.coil.AnimeCoverKeyer
import eu.kanade.tachiyomi.data.coil.AnimeKeyer
import eu.kanade.tachiyomi.data.coil.BufferedSourceFetcher
import eu.kanade.tachiyomi.data.coil.LocalVideoThumbnailFetcher
import eu.kanade.tachiyomi.data.coil.TachiyomiImageDecoder
import eu.kanade.tachiyomi.data.connections.discord.DiscordRPCService
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.domain.telegram.TelegramPreferences
import eu.kanade.tachiyomi.data.sync.SyncDataJob
import eu.kanade.tachiyomi.data.telegram.Td
import eu.kanade.tachiyomi.di.AppModule
import eu.kanade.tachiyomi.di.PreferenceModule
import eu.kanade.tachiyomi.di.SYPreferenceModule
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.NetworkPreferences
import eu.kanade.tachiyomi.ui.base.delegate.SecureActivityDelegate
import eu.kanade.tachiyomi.util.system.DeviceUtil
import eu.kanade.tachiyomi.util.system.GLUtil
import eu.kanade.tachiyomi.util.system.WebViewUtil
import eu.kanade.tachiyomi.util.system.animatorDurationScale
import eu.kanade.tachiyomi.util.system.cancelNotification
import eu.kanade.tachiyomi.util.system.isDebugBuildType
import eu.kanade.tachiyomi.util.system.isPreviewBuildType
import eu.kanade.tachiyomi.util.system.notify
import exh.log.CrashlyticsPrinter
import exh.log.EHLogLevel
import exh.log.EnhancedFilePrinter
import exh.log.XLogLogcatLogger
import exh.log.xLogD
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import logcat.LogPriority
import logcat.LogcatLogger
import mihon.core.migration.Migrator
import mihon.core.migration.migrations.migrations
import mihon.telemetry.TelemetryConfig
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.anime.repository.CustomAnimeRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.data.Database
import eu.kanade.tachiyomi.data.download.DownloadManager
import tachiyomi.i18n.MR
import tachiyomi.presentation.widget.WidgetManager
import timber.log.Timber
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.injectLazy
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import okio.Path.Companion.toPath

class App : Application(), DefaultLifecycleObserver, SingletonImageLoader.Factory {

    companion object {
        private val workManagerLock = Any()

        fun ensureWorkManagerInitialized(context: Context) {
            synchronized(workManagerLock) {
                if (!WorkManager.isInitialized()) {
                    runCatching {
                        WorkManager.initialize(context.applicationContext, Configuration.Builder().build())
                    }
                }
            }
        }
    }

    private val basePreferences: BasePreferences by injectLazy()
    private val privacyPreferences: PrivacyPreferences by injectLazy()
    private val networkPreferences: NetworkPreferences by injectLazy()

    private val disableIncognitoReceiver = DisableIncognitoReceiver()
    private val initLock = Any()
    @Volatile
    private var fullInitialized = false
    private var unlockReceiver: BroadcastReceiver? = null

    @SuppressLint("LaunchActivityFromNotification")
    override fun onCreate() {
        registerActivityLifecycleCallbacks(eu.kanade.tachiyomi.network.interceptor.ActivityTracker)

        super<Application>.onCreate()
        // Direct Boot guard: when Android delivers LOCKED_BOOT_COMPLETED before the user enters
        // their PIN, Credential-Encrypted (CE) storage (SharedPreferences, SQLite, Injekt prefs)
        // is locked and throws IllegalStateException. Defer full app init until USER_UNLOCKED so
        // ScheduleBootReceiver can safely re-arm AlarmManager alarms from Device-Encrypted storage.
        val userManager = getSystemService(UserManager::class.java)
        if (userManager != null && !userManager.isUserUnlocked) {
            registerDirectBootUnlockReceiver()
            return
        }
        ensureFullInitialized()
    }

    private fun registerDirectBootUnlockReceiver() {
        if (unlockReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != Intent.ACTION_USER_UNLOCKED) return
                val um = context.getSystemService(UserManager::class.java)
                if (um != null && !um.isUserUnlocked) return
                runCatching { unregisterReceiver(this) }
                unlockReceiver = null
                ensureFullInitialized()
            }
        }
        unlockReceiver = receiver
        runCatching {
            ContextCompat.registerReceiver(
                this,
                receiver,
                IntentFilter(Intent.ACTION_USER_UNLOCKED),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }
    }

    fun ensureFullInitialized() {
        if (fullInitialized) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            synchronized(initLock) {
                if (fullInitialized) return
                fullInitialized = true
                performFullInitialization()
            }
            return
        }
        val latch = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post {
            try {
                synchronized(initLock) {
                    if (!fullInitialized) {
                        fullInitialized = true
                        performFullInitialization()
                    }
                }
            } finally {
                latch.countDown()
            }
        }
        runCatching { latch.await(5L, TimeUnit.SECONDS) }
    }

    @SuppressLint("LaunchActivityFromNotification")
    private fun performFullInitialization() {
        patchInjekt()

        Injekt.importModule(PreferenceModule(this))
        Injekt.importModule(AppModule(this))
        Injekt.importModule(DomainModule())
        Injekt.importModule(SYPreferenceModule(this))
        Injekt.importModule(SYDomainModule())
        Injekt.importModule(KMKDomainModule())

        setupExhLogging()
        LogcatLogger.install(XLogLogcatLogger())

        // Start TDLib immediately in its own parallel IO coroutine so Telegram is ready
        // without waiting behind ExtensionManager / SourceManager / Database warmup.
        ProcessLifecycleOwner.get().lifecycleScope.launch(Dispatchers.IO) {
            runCatching {
                val telegramPrefs = Injekt.get<TelegramPreferences>()
                val hasCreds = telegramPrefs.apiId().get() > 0 && telegramPrefs.apiHash().get().isNotBlank()
                if (hasCreds || Td.hasSavedSession(this@App) || telegramPrefs.browseSources().get().isNotBlank()) {
                    Td.init(this@App)
                }
            }
        }

        // Startup Optimization: Initialize non-critical components on background thread
        ProcessLifecycleOwner.get().lifecycleScope.launch(Dispatchers.IO) {
            ensureWorkManagerInitialized(this@App)
            initializeMigrator()
            setupNotificationChannels()

            // Re-arm Schedule tab alerts (force-stop/updates wipe AlarmManager) and keep followed
            // series syncing their next episode even if the Schedule tab is never opened.
            runCatching { mihon.feature.airingschedule.notification.ScheduleNotifications.restore(this@App) }
            runCatching { mihon.feature.airingschedule.ScheduleDataRefreshWorker.ensureScheduled(this@App) }
            runCatching { mihon.feature.airingschedule.notification.AiringAlertSyncWorker.ensurePeriodic(this@App) }
            runCatching { mihon.feature.announcements.AnnouncementsAutoRefreshWorker.ensureScheduled(this@App) }
            runCatching { mihon.feature.airingschedule.notification.AutoRefreshAlarmReceiver.cancelAll(this@App) }
            runCatching { eu.kanade.tachiyomi.util.storage.StorageBudgetManager.enforce(this@App) }

            // Eagerly initialize expensive singletons on background thread
            Injekt.get<Database>()
            runCatching { seedDefaultExtensionRepos() }
            val uiPreferences = Injekt.get<UiPreferences>()
            uiPreferences.migrateNavStyle()
            eu.kanade.tachiyomi.util.system.AppIconManager.ensureValidLauncherIcon(this@App)
            Injekt.get<NetworkHelper>()
            Injekt.get<eu.kanade.tachiyomi.extension.ExtensionManager>()
            Injekt.get<SourceManager>()
            Injekt.get<DownloadManager>()
            Injekt.get<eu.kanade.tachiyomi.data.download.DownloadCache>()
            Injekt.get<eu.kanade.tachiyomi.data.cache.ChapterCache>()
            Injekt.get<eu.kanade.tachiyomi.data.cache.CoverCache>()
            Injekt.get<CustomAnimeRepository>()
            
            // Dismiss stuck downloader notifications
            val downloadManager = Injekt.get<DownloadManager>()
            withUIContext<Unit> {
                downloadManager.dismissNotifications()
            }
            
            val syncPreferences: SyncPreferences = Injekt.get()
            val syncTriggerOpt = syncPreferences.getSyncTriggerOptions()
            // Defer sync job to reduce startup ANR (start with delay, only if enabled)
            if (syncPreferences.isSyncEnabled() && syncTriggerOpt.syncOnAppStart) {
                ProcessLifecycleOwner.get().lifecycleScope.launch {
                    kotlinx.coroutines.delay(5000L) // 5 second delay for low-end stability
                    SyncDataJob.startNow(this@App)
                }
            }
        }

        TelemetryConfig.init(
            applicationContext,
            isPreviewBuildType,
            BuildConfig.COMMIT_COUNT,
        )

        if (isDebugBuildType) Timber.plant(Timber.DebugTree())

        GlobalExceptionHandler.initialize(applicationContext, CrashActivity::class.java)

        // Defer WebView initialization to background for low-end stability
        ProcessLifecycleOwner.get().lifecycleScope.launch(Dispatchers.IO) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val process = getProcessName()
                if (packageName != process) WebView.setDataDirectorySuffix(process)
            }
        }

        ProcessLifecycleOwner.get().lifecycle.addObserver(this)

        val scope = ProcessLifecycleOwner.get().lifecycleScope

        // Show notification to disable Incognito Mode when it's enabled
        basePreferences.incognitoMode().changes()
            .onEach { enabled ->
                if (enabled) {
                    disableIncognitoReceiver.register()
                    notify(
                        Notifications.ID_INCOGNITO_MODE,
                        Notifications.CHANNEL_INCOGNITO_MODE,
                    ) {
                        setContentTitle(stringResource(MR.strings.pref_incognito_mode))
                        setContentText(stringResource(MR.strings.notification_incognito_text))
                        setSmallIcon(R.drawable.ic_glasses_24dp)
                        setOngoing(true)

                        val pendingIntent = PendingIntent.getBroadcast(
                            this@App,
                            0,
                            Intent(ACTION_DISABLE_INCOGNITO_MODE),
                            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE,
                        )
                        setContentIntent(pendingIntent)
                    }
                } else {
                    disableIncognitoReceiver.unregister()
                    cancelNotification(Notifications.ID_INCOGNITO_MODE)
                }
            }
            .launchIn(scope)

        privacyPreferences.analytics()
            .changes()
            .onEach(TelemetryConfig::setAnalyticsEnabled)
            .launchIn(scope)

        privacyPreferences.crashlytics()
            .changes()
            .onEach(TelemetryConfig::setCrashlyticsEnabled)
            .launchIn(scope)

        setAppCompatDelegateThemeMode(Injekt.get<UiPreferences>().themeMode().get())

        // Updates widget update
        WidgetManager(Injekt.get(), Injekt.get()).apply { init(scope) }
    }

    private fun initializeMigrator() {
        val preferenceStore = Injekt.get<PreferenceStore>()
        val preference = preferenceStore.getInt(Preference.appStateKey("last_version_code"), 0)
        logcat { "Migration from ${preference.get()} to ${BuildConfig.VERSION_CODE}" }
        Migrator.initialize(
            old = preference.get(),
            new = BuildConfig.VERSION_CODE,
            migrations = migrations,
            onMigrationComplete = {
                logcat { "Updating last version to ${BuildConfig.VERSION_CODE}" }
                preference.set(BuildConfig.VERSION_CODE)
            },
        )
    }

    override fun newImageLoader(context: Context): ImageLoader {
        return ImageLoader.Builder(this).apply {
            // Keep cache/decoder pressure bounded on low-memory devices while using available
            // headroom on larger devices for fewer cover reloads during library scrolling.
            val isLowRamDevice = DeviceUtil.isLowRamDevice(this@App)
            val processorCount = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
            val isLowCoreDevice = processorCount <= 2
            val callFactoryLazy = lazy { Injekt.get<NetworkHelper>().imageClient }
            val schedulePosterCacheManager = SchedulePosterCacheManager.shared(this@App)
            val posterResampleExecutor = PosterResampleExecutor(
                isLowResourceDevice = isLowRamDevice || isLowCoreDevice,
            ).also {
                PosterResampleExecutor.shared = it
            }
            components {
                add(
                    AdaptivePosterFetcher.Factory(
                        callFactoryLazy = callFactoryLazy,
                        executor = posterResampleExecutor,
                        cacheManager = schedulePosterCacheManager,
                    ),
                )
                add(AdaptivePosterKeyer())
                add(
                    AnnouncementImageFetcher.Factory(
                        callFactoryLazy = callFactoryLazy,
                        executor = posterResampleExecutor,
                    ),
                )
                add(AnnouncementImageKeyer())
                add(OkHttpNetworkFetcherFactory(callFactoryLazy::value))
                add(LocalVideoThumbnailFetcher.Factory(this@App, isLowRamDevice || isLowCoreDevice))
                add(TachiyomiImageDecoder.Factory())
                add(BufferedSourceFetcher.Factory())
                add(AnimeCoverFetcher.AnimeCoverFactory(callFactoryLazy))
                add(AnimeCoverFetcher.AnimeFactory(callFactoryLazy))
                add(AnimeCoverKeyer())
                add(AnimeKeyer())
            }
            // Keep image work from competing with UI composition on dual-core/low-RAM devices.
            val fetcherParallelism = when {
                isLowCoreDevice -> processorCount
                isLowRamDevice -> 4
                else -> processorCount.coerceIn(4, 8)
            }
            val decoderParallelism = when {
                isLowCoreDevice -> 1
                isLowRamDevice -> 2
                processorCount <= 4 -> 3
                else -> processorCount.coerceIn(4, 6)
            }
            crossfade((COIL_CROSSFADE_MS * this@App.animatorDurationScale).toInt())
            allowRgb565(isLowRamDevice)
            if (networkPreferences.verboseLogging().get()) logger(DebugLogger())

            memoryCache {
                MemoryCache.Builder()
                    .maxSizePercent(this@App, if (isLowRamDevice) 0.1 else 0.25)
                    .build()
            }
            diskCache {
                DiskCache.Builder()
                    .directory(this@App.cacheDir.resolve("image_cache").absolutePath.toPath())
                    .maxSizeBytes(if (isLowRamDevice) COIL_LOW_RAM_DISK_BYTES else COIL_DEFAULT_DISK_BYTES)
                    .build()
            }

            fetcherCoroutineContext(Dispatchers.IO.limitedParallelism(fetcherParallelism))
            decoderCoroutineContext(Dispatchers.IO.limitedParallelism(decoderParallelism))
        }.build()
    }

    override fun onStart(owner: LifecycleOwner) {
        SecureActivityDelegate.onApplicationStart()

        val syncPreferences: SyncPreferences = Injekt.get()
        val syncTriggerOpt = syncPreferences.getSyncTriggerOptions()
        if (syncPreferences.isSyncEnabled() && syncTriggerOpt.syncOnAppResume) {
            SyncDataJob.startNow(this@App)
        }

        // Defer Discord RPC start to reduce startup load (only when connection settings require)
        ProcessLifecycleOwner.get().lifecycleScope.launch(Dispatchers.IO) {
            val connectionsPreferences: ConnectionsPreferences = Injekt.get()
            if (connectionsPreferences.enableDiscordRPC().get()) {
                withUIContext<Unit> {
                    DiscordRPCService.start(applicationContext)
                }
            }
        }
    }

    override fun onStop(owner: LifecycleOwner) {
        SecureActivityDelegate.onApplicationStopped()

        DiscordRPCService.stop(applicationContext)
        mihon.feature.announcements.AnnouncementsRepository.clearAllTemporaryCaches()
    }

    override fun getPackageName(): String {
        try {
            val stackTrace = Looper.getMainLooper().thread.stackTrace
            val chromiumElement = stackTrace.find {
                it.className.equals(
                    "org.chromium.base.BuildInfo",
                    ignoreCase = true,
                )
            }
            if (chromiumElement?.methodName.equals("getAll", ignoreCase = true)) {
                return WebViewUtil.SPOOF_PACKAGE_NAME
            }
        } catch (_: Exception) {
        }
        return super.getPackageName()
    }

    private fun setupNotificationChannels() {
        try {
            Notifications.createChannels(this)
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to modify notification channels" }
        }
    }

    private fun setupExhLogging() {
        EHLogLevel.init(this)

        val logLevel = when {
            EHLogLevel.shouldLog(EHLogLevel.EXTREME) -> LogLevel.ALL
            EHLogLevel.shouldLog(EHLogLevel.EXTRA) || isDebugBuildType -> LogLevel.DEBUG
            else -> LogLevel.WARN
        }

        val logConfig = LogConfiguration.Builder()
            .logLevel(logLevel)
            .disableStackTrace()
            .disableBorder()
            .build()

        val printers = mutableListOf<Printer>(AndroidPrinter())

        val storageManager = Injekt.get<StorageManager>()
        val logFolder = runCatching { storageManager.getLogsDirectory() }.getOrNull()
            ?: run {
                val internalDir = File(cacheDir, "logs")
                if (!internalDir.exists()) internalDir.mkdirs()
                UniFile.fromFile(internalDir)
            }

        if (logFolder != null) {
            val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault())

            printers += EnhancedFilePrinter
                .Builder(logFolder) {
                    fileNameGenerator = object : DateFileNameGenerator() {
                        override fun generateFileName(logLevel: Int, timestamp: Long): String {
                            return super.generateFileName(
                                logLevel,
                                timestamp,
                            ) + "-${BuildConfig.BUILD_TYPE}.log"
                        }
                    }
                    flattener { timeMillis, level, tag, message ->
                        "${dateFormat.format(timeMillis)} ${LogLevel.getShortLevelName(level)}/$tag: $message"
                    }
                    backupStrategy = NeverBackupStrategy()
                }
        }

        if (!isDebugBuildType) {
            printers += CrashlyticsPrinter(LogLevel.ERROR)
        }

        XLog.init(
            logConfig,
            *printers.toTypedArray(),
        )

        xLogD("Application booting...")
    }

    private inner class DisableIncognitoReceiver : BroadcastReceiver() {
        private var registered = false

        override fun onReceive(context: Context, intent: Intent) {
            basePreferences.incognitoMode().set(false)
        }

        fun register() {
            if (!registered) {
                ContextCompat.registerReceiver(
                    this@App,
                    this,
                    IntentFilter(ACTION_DISABLE_INCOGNITO_MODE),
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
                registered = true
            }
        }

        fun unregister() {
            if (registered) {
                unregisterReceiver(this)
                registered = false
            }
        }
    }

    private suspend fun seedDefaultExtensionRepos() {
        val sourcePrefs = Injekt.get<eu.kanade.domain.source.service.SourcePreferences>()
        if (sourcePrefs.defaultExtensionReposSeeded().get()) return
        val createRepo = Injekt.get<mihon.domain.extensionrepo.interactor.CreateExtensionRepo>()
        val defaults = listOf(
            "https://raw.githubusercontent.com/salmanbappi/extensions-repo/main/index.min.json",
            "https://raw.githubusercontent.com/yuzono/anime-repo/repo/index.min.json",
        )
        var anySucceededOrExists = false
        for (repoUrl in defaults) {
            val result = runCatching { createRepo.await(repoUrl) }.getOrNull()
            if (result is mihon.domain.extensionrepo.interactor.CreateExtensionRepo.Result.Success ||
                result is mihon.domain.extensionrepo.interactor.CreateExtensionRepo.Result.RepoAlreadyExists
            ) {
                anySucceededOrExists = true
            }
        }
        // Only mark seeded when we successfully reached at least one repo (or it already existed),
        // so offline first installs retry automatically on the next launch.
        if (anySucceededOrExists) {
            sourcePrefs.defaultExtensionReposSeeded().set(true)
        }
    }
}

private const val ACTION_DISABLE_INCOGNITO_MODE = "tachi.action.DISABLE_INCOGNITO_MODE"
private const val COIL_CROSSFADE_MS = 120
private const val COIL_LOW_RAM_DISK_BYTES = 20L * 1024L * 1024L
private const val COIL_DEFAULT_DISK_BYTES = 28L * 1024L * 1024L

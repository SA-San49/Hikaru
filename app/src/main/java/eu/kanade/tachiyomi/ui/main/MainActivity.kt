package eu.kanade.tachiyomi.ui.main

import android.animation.ValueAnimator
import android.app.Activity
import android.app.Application
import android.app.SearchManager
import android.app.assist.AssistContent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.AlertDialog
import tachiyomi.presentation.core.icons.Discord
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.clickable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.core.animation.doOnEnd
import androidx.core.net.toUri
import androidx.core.splashscreen.SplashScreen
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.util.Consumer
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import androidx.interpolator.view.animation.LinearOutSlowInInterpolator
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.Navigator
import cafe.adriel.voyager.navigator.NavigatorDisposeBehavior
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.connections.service.ConnectionsPreferences
import eu.kanade.presentation.components.AppStateBanners
import eu.kanade.presentation.components.DownloadedOnlyBannerBackgroundColor
import eu.kanade.presentation.components.IncognitoModeBannerBackgroundColor
import eu.kanade.presentation.components.IndexingBannerBackgroundColor
import eu.kanade.presentation.more.settings.screen.NavigationSettingsScreen
import eu.kanade.presentation.more.settings.screen.browse.ExtensionReposScreen
import eu.kanade.presentation.more.settings.screen.data.RestoreBackupScreen
import eu.kanade.domain.ui.UiPreferences
import eu.kanade.presentation.anime.components.LocalAnimatedTransitions
import eu.kanade.presentation.anime.components.LocalPanoramaCover
import eu.kanade.presentation.util.AssistContentScreen
import eu.kanade.presentation.util.DefaultNavigatorScreenTransition
import eu.kanade.presentation.util.LocalBackPress
import eu.kanade.tachiyomi.BuildConfig
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.data.connections.discord.DiscordRPCService
import eu.kanade.tachiyomi.data.connections.discord.DiscordScreen
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.coil.AnimeCoverMetadata
import eu.kanade.tachiyomi.data.notification.NotificationReceiver
import eu.kanade.tachiyomi.data.updater.AppUpdateChecker
import eu.kanade.tachiyomi.data.updater.AppUpdateJob
import eu.kanade.tachiyomi.data.updater.RELEASE_URL
import eu.kanade.tachiyomi.extension.api.ExtensionApi
import eu.kanade.tachiyomi.ui.anime.AnimeScreen
import eu.kanade.tachiyomi.ui.base.activity.BaseActivity
import eu.kanade.tachiyomi.ui.browse.source.browse.BrowseSourceScreen
import eu.kanade.tachiyomi.ui.browse.source.globalsearch.GlobalSearchScreen
import eu.kanade.tachiyomi.ui.deeplink.DeepLinkScreen
import eu.kanade.tachiyomi.ui.home.HomeScreen
import eu.kanade.tachiyomi.ui.more.NewUpdateScreen
import eu.kanade.tachiyomi.ui.more.OnboardingScreen
import eu.kanade.tachiyomi.ui.libraryUpdateError.LibraryUpdateErrorScreen
import eu.kanade.tachiyomi.ui.player.ExternalIntents
import eu.kanade.tachiyomi.ui.player.PlayerActivity
import eu.kanade.tachiyomi.util.system.dpToPx
import eu.kanade.tachiyomi.util.system.isDebugBuildType
import eu.kanade.tachiyomi.util.system.isNavigationBarNeedsScrim
import eu.kanade.tachiyomi.util.system.openInBrowser
import eu.kanade.tachiyomi.util.system.toast
import eu.kanade.tachiyomi.util.system.updaterEnabled
import eu.kanade.tachiyomi.util.view.setComposeContent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihon.core.migration.Migrator
import mihon.feature.miniagent.MiniAgentController
import mihon.feature.miniagent.MiniAgentMemoryStore
import mihon.feature.miniagent.MiniAgentOrbOverlay
import eu.kanade.domain.ai.AiPreferences
import eu.kanade.tachiyomi.data.ai.AiManager
import eu.kanade.presentation.more.settings.screen.SettingsAiScreen
import eu.kanade.presentation.more.settings.screen.SettingsMainScreen
import eu.kanade.presentation.more.settings.screen.ai.AiAssistantScreen
import mihon.feature.airingschedule.SchedulePreferences
import mihon.feature.announcements.AnnouncementsPreferences
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.anime.interactor.GetLibraryAnime
import tachiyomi.domain.history.interactor.GetHistory
import androidx.compose.runtime.DisposableEffect
import tachiyomi.core.common.Constants
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.release.interactor.GetApplicationRelease
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.screens.LoadingScreen
import tachiyomi.presentation.core.util.collectAsState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.injectLazy

class MainActivity : BaseActivity() {

    private val preferences: BasePreferences by injectLazy()

    private val downloadCache: DownloadCache by injectLazy()

    // To be checked by splash screen. If true then splash screen will be removed.
    var ready = false

    private var navigator: Navigator? = null

    // AM (CONNECTIONS) -->
    private val connectionsPreferences: ConnectionsPreferences by injectLazy()
    // <-- AM (CONNECTIONS)
    private val uiPreferences: UiPreferences by injectLazy()

    init {
        registerSecureActivity(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val isLaunch = savedInstanceState == null

        // Prevent splash screen showing up on configuration changes
        val splashScreen = if (isLaunch) installSplashScreen() else null

        super.onCreate(savedInstanceState)

        // Do not let the launcher create a new activity http://stackoverflow.com/questions/16283079
        // Skip waiting for app migrations on a duplicate launcher activity.
        if (!isTaskRoot) {
            finish()
            return
        }

        val startTime = System.currentTimeMillis()
        splashScreen?.setKeepOnScreenCondition {
            val elapsed = System.currentTimeMillis() - startTime
            !ready && elapsed <= SPLASH_MAX_DURATION
        }
        setSplashScreenExitAnimation(splashScreen)

        setComposeContent {
            var migrationResult by remember { mutableStateOf<Boolean?>(null) }
            LaunchedEffect(Unit) {
                migrationResult = withContext(Dispatchers.IO) {
                    Migrator.awaitAndRelease().also {
                        runCatching { AnimeCoverMetadata.load() }
                    }
                }
            }
            if (migrationResult == null) {
                LoadingScreen()
            } else {
                val didMigration = migrationResult == true
                val context = LocalContext.current

                val incognito by preferences.incognitoMode().collectAsState()
                val downloadOnly by preferences.downloadedOnly().collectAsState()
                val indexingAnime by remember {
                    flow {
                        val cache = withContext(Dispatchers.IO) { downloadCache }
                        emitAll(cache.isInitializing)
                    }
                }.collectAsState(initial = false)

                val libraryUpdateProgress by remember(context) {
                    flow {
                        val progressFlow = withContext(Dispatchers.IO) {
                            eu.kanade.tachiyomi.data.library.LibraryUpdateProgress.getProgress(context)
                        }
                        emitAll(progressFlow)
                    }
                }.collectAsState(initial = null)

                val isSystemInDarkTheme = isSystemInDarkTheme()
                val statusBarBackgroundColor = when {
                    libraryUpdateProgress != null -> MaterialTheme.colorScheme.primary
                    indexingAnime -> IndexingBannerBackgroundColor
                    downloadOnly -> DownloadedOnlyBannerBackgroundColor
                    incognito -> IncognitoModeBannerBackgroundColor
                    else -> MaterialTheme.colorScheme.background
                }
                LaunchedEffect(isSystemInDarkTheme, statusBarBackgroundColor) {
                    // Draw edge-to-edge and set system bars color to transparent
                    val lightStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.BLACK)
                    val darkStyle = SystemBarStyle.dark(Color.TRANSPARENT)
                    enableEdgeToEdge(
                        statusBarStyle = if (statusBarBackgroundColor.luminance() > 0.5) lightStyle else darkStyle,
                        navigationBarStyle = if (isSystemInDarkTheme) darkStyle else lightStyle,
                    )
                }

                Navigator(
                    screen = HomeScreen,
                    disposeBehavior = NavigatorDisposeBehavior(
                        disposeNestedNavigators = false,
                        disposeSteps = true,
                    ),
                ) { navigator ->

                    LaunchedEffect(navigator) {
                        this@MainActivity.navigator = navigator

                        // Set performance screen provider
                        eu.kanade.tachiyomi.util.system.PerformanceBenchmarkHelper.setCurrentScreenProvider {
                            navigator.lastItem::class.simpleName
                        }

                        if (isLaunch) {
                            // Set start screen
                            handleIntentAction(intent, navigator)

                            // Reset Incognito Mode on relaunch
                            preferences.incognitoMode().set(false)
                        }
                    }

                    val scaffoldInsets = WindowInsets.navigationBars.only(WindowInsetsSides.Horizontal)
                    val animatedTransitions by uiPreferences.animatedTransitions().collectAsState()
                    val panoramaCover by uiPreferences.panoramaCover().collectAsState()
                    CompositionLocalProvider(
                        LocalBackPress provides navigator::pop,
                        LocalAnimatedTransitions provides animatedTransitions,
                        LocalPanoramaCover provides panoramaCover,
                    ) {
                        Scaffold(
                            topBar = {
                                AppStateBanners(
                                    downloadedOnlyMode = downloadOnly,
                                    incognitoMode = incognito,
                                    indexing = indexingAnime,
                                    libraryUpdateProgress = libraryUpdateProgress,
                                    modifier = Modifier.windowInsetsPadding(scaffoldInsets),
                                )
                            },
                            containerColor = MaterialTheme.colorScheme.background,
                            contentWindowInsets = scaffoldInsets,
                        ) { contentPadding ->
                            // Consume insets already used by app state banners
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(MaterialTheme.colorScheme.background),
                            ) {
                                // Shows current screen
                                DefaultNavigatorScreenTransition(
                                    navigator = navigator,
                                    modifier = Modifier
                                        .padding(contentPadding)
                                        .consumeWindowInsets(contentPadding),
                                )
                            }
                        }
                    }

                    // Pop source-related screens when incognito mode is turned off
                    LaunchedEffect(Unit) {
                        preferences.incognitoMode().changes()
                            .drop(1)
                            .filter { !it }
                            .onEach {
                                val currentScreen = navigator.lastItem
                                if (
                                    currentScreen is BrowseSourceScreen ||
                                    (currentScreen is AnimeScreen && currentScreen.fromSource)
                                ) {
                                    navigator.popUntilRoot()
                                }
                            }
                            .launchIn(this)

                        // AM (DISCORD) -->
                        connectionsPreferences.enableDiscordRPC().changes()
                            .drop(1)
                            .onEach {
                                if (it) {
                                    DiscordRPCService.start(this@MainActivity.applicationContext)
                                } else {
                                    DiscordRPCService.stop(this@MainActivity.applicationContext, 0L)
                                }
                            }.launchIn(this)

                        connectionsPreferences.discordRPCStatus().changes()
                            .drop(1)
                            .onEach {
                                DiscordRPCService.stop(this@MainActivity.applicationContext, 0L)
                                DiscordRPCService.start(this@MainActivity.applicationContext)
                                DiscordRPCService.setAnimeScreen(this@MainActivity, DiscordScreen.APP)
                            }.launchIn(this)

                        preferences.incognitoMode().changes()
                            .drop(1)
                            .onEach {
                                DiscordRPCService.setAnimeScreen(this@MainActivity, DiscordRPCService.lastUsedScreen)
                            }.launchIn(this)

                        connectionsPreferences.discordRPCIncognito().changes()
                            .drop(1)
                            .onEach {
                                DiscordRPCService.setAnimeScreen(this@MainActivity, DiscordRPCService.lastUsedScreen)
                            }.launchIn(this)
                        // <-- AM (DISCORD)
                    }

                    HandleOnNewIntent(context = context, navigator = navigator)

                    CheckForUpdates()
                    ShowOnboarding()
                    ShowDiscordWelcomePrompt()
                    val aiPreferencesForMini = remember { Injekt.get<AiPreferences>() }
                    val miniAgentEnabled by aiPreferencesForMini.enableMiniAgent().collectAsState()
                    val aiEnabledForMini by aiPreferencesForMini.enableAi().collectAsState()
                    val onboardingDone by preferences.shownOnboardingFlow().collectAsState()
                    if (onboardingDone && aiEnabledForMini && miniAgentEnabled) {
                        val miniController = remember {
                            MiniAgentController(
                                context = this@MainActivity.applicationContext,
                                aiManager = Injekt.get<AiManager>(),
                                aiPreferences = aiPreferencesForMini,
                                basePreferences = preferences,
                                schedulePreferences = Injekt.get<SchedulePreferences>(),
                                announcementsPreferences = Injekt.get<AnnouncementsPreferences>(),
                                getLibraryAnime = Injekt.get<GetLibraryAnime>(),
                                getHistory = Injekt.get<GetHistory>(),
                                memoryStore = MiniAgentMemoryStore.shared(Injekt.get<PreferenceStore>()),
                                onNavigate = { route ->
                                    withContext(Dispatchers.Main.immediate) {
                                        when (route) {
                                            "library" -> { HomeScreen.openTab(HomeScreen.HomeTab.AnimeLib()); true }
                                            "history" -> { HomeScreen.openTab(HomeScreen.HomeTab.History); true }
                                            "schedule" -> { HomeScreen.openTab(HomeScreen.HomeTab.Schedule); true }
                                            "browse", "announcements" -> { HomeScreen.openTab(HomeScreen.HomeTab.Browse(false)); true }
                                            "updates" -> { HomeScreen.openTab(HomeScreen.HomeTab.Updates); true }
                                            "more" -> { HomeScreen.openTab(HomeScreen.HomeTab.More(false)); true }
                                            "settings" -> { navigator.push(SettingsMainScreen); true }
                                            "ai_settings" -> { navigator.push(SettingsAiScreen); true }
                                            "ai_assistant" -> { navigator.push(AiAssistantScreen()); true }
                                            else -> false
                                        }
                                    }
                                },
                            )
                        }
                        DisposableEffect(miniController) {
                            onDispose { miniController.release() }
                        }
                        MiniAgentOrbOverlay(
                            controller = miniController,
                            aiPreferences = aiPreferencesForMini,
                        )
                    }
                }

                var showChangelog by remember { mutableStateOf(didMigration && !isDebugBuildType) }
                if (showChangelog) {
                    AlertDialog(
                        onDismissRequest = { showChangelog = false },
                        title = {
                            Text(
                                text = stringResource(MR.strings.updated_version, BuildConfig.VERSION_NAME),
                            )
                        },
                        dismissButton = {
                            TextButton(onClick = { openInBrowser(RELEASE_URL) }) {
                                Text(text = stringResource(MR.strings.whats_new))
                            }
                        },
                        confirmButton = {
                            TextButton(onClick = { showChangelog = false }) {
                                Text(text = stringResource(MR.strings.action_ok))
                            }
                        },
                    )
                }
            }
        }

        externalPlayerResult = registerForActivityResult(
            ActivityResultContracts.StartActivityForResult(),
        ) { result: ActivityResult ->
            if (result.resultCode == Activity.RESULT_OK) {
                val animeId = savedInstanceState?.getLong(SAVED_STATE_ANIME_KEY)
                val episodeId = savedInstanceState?.getLong(SAVED_STATE_EPISODE_KEY)

                if (animeId != null && episodeId != null) {
                    lifecycleScope.launch(Dispatchers.IO) {
                        ExternalIntents.externalIntents.initAnime(animeId, episodeId)
                    }
                }

                ExternalIntents.externalIntents.onActivityResult(this@MainActivity, result.data)
            }
        }
    }

    override fun onProvideAssistContent(outContent: AssistContent) {
        super.onProvideAssistContent(outContent)
        when (val screen = navigator?.lastItem) {
            is AssistContentScreen -> {
                screen.onProvideAssistUrl()?.let { outContent.webUri = it.toUri() }
            }
        }
    }

    @Composable
    private fun HandleOnNewIntent(context: Context, navigator: Navigator) {
        LaunchedEffect(Unit) {
            callbackFlow {
                val componentActivity = context as ComponentActivity
                val consumer = Consumer<Intent> { trySend(it) }
                componentActivity.addOnNewIntentListener(consumer)
                awaitClose { componentActivity.removeOnNewIntentListener(consumer) }
            }
                .collectLatest { handleIntentAction(it, navigator) }
        }
    }

    @Composable
    private fun CheckForUpdates() {
        val context = LocalContext.current
        val navigator = LocalNavigator.currentOrThrow

        // App updates
        LaunchedEffect(Unit) {
            if (updaterEnabled) {
                kotlinx.coroutines.delay(15000) // Delay to let the app settle
                try {
                    // KMK -->
                    AppUpdateJob.setupTask(context)
                    // KMK <--
                    val result = AppUpdateChecker().checkForUpdate(context)
                    if (result is GetApplicationRelease.Result.NewUpdate) {
                        val updateScreen = NewUpdateScreen(
                            versionName = result.release.version,
                            changelogInfo = result.release.info,
                            releaseLink = result.release.releaseLink,
                            downloadLink = result.release.getDownloadLink(),
                        )
                        navigator.push(updateScreen)
                    }
                } catch (e: Exception) {
                    logcat(LogPriority.ERROR, e)
                }
            }
        }

        // Extensions updates
        LaunchedEffect(Unit) {
            kotlinx.coroutines.delay(20000) // Further delay for extension checks
            try {
                ExtensionApi().checkForUpdates(context)
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e)
            }
        }
    }


    @Composable
    private fun ShowDiscordWelcomePrompt() {
        val navigator = LocalNavigator.currentOrThrow
        val onboardingDone by preferences.shownOnboardingFlow().collectAsState()
        val permanentlyDismissed by preferences.discordInvitePromptDismissed().collectAsState()
        var sessionDismissed by remember { mutableStateOf(false) }
        var showDialog by remember { mutableStateOf(false) }
        var doNotShowAgain by remember { mutableStateOf(false) }
        val inviteUrl = BuildConfig.DISCORD_INVITE_URL

        LaunchedEffect(onboardingDone, permanentlyDismissed, sessionDismissed, navigator.lastItem) {
            val canShow = inviteUrl.isNotBlank() &&
                onboardingDone &&
                !permanentlyDismissed &&
                !sessionDismissed &&
                navigator.lastItem !is OnboardingScreen
            if (canShow) {
                kotlinx.coroutines.delay(DISCORD_PROMPT_DELAY_MS)
                showDialog = true
            } else {
                showDialog = false
            }
        }

        if (showDialog) {
            val context = LocalContext.current
            androidx.compose.material3.AlertDialog(
                onDismissRequest = {
                    if (doNotShowAgain) {
                        preferences.discordInvitePromptDismissed().set(true)
                    }
                    sessionDismissed = true
                    showDialog = false
                },
                icon = {
                    androidx.compose.foundation.layout.Box(
                        modifier = androidx.compose.ui.Modifier
                            .size(48.dp)
                            .background(
                                androidx.compose.ui.graphics.Color(0xFF5865F2).copy(alpha = 0.16f),
                                androidx.compose.foundation.shape.CircleShape,
                            ),
                        contentAlignment = androidx.compose.ui.Alignment.Center,
                    ) {
                        androidx.compose.material3.Icon(
                            imageVector = tachiyomi.presentation.core.icons.CustomIcons.Discord,
                            contentDescription = null,
                            tint = androidx.compose.ui.graphics.Color(0xFF5865F2),
                            modifier = androidx.compose.ui.Modifier.size(26.dp),
                        )
                    }
                },
                title = {
                    Text(
                        text = "Join our Discord server",
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    )
                },
                text = {
                    androidx.compose.foundation.layout.Column(
                        verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            text = "Get live update alerts, report bugs, share recommendations, and chat with the Hikaru community. You can join anytime later from More → About.",
                            style = androidx.compose.material3.MaterialTheme.typography.bodyMedium,
                        )
                        androidx.compose.foundation.layout.Row(
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                            modifier = androidx.compose.ui.Modifier
                                .fillMaxWidth()
                                .clickable { doNotShowAgain = !doNotShowAgain },
                        ) {
                            androidx.compose.material3.Checkbox(
                                checked = doNotShowAgain,
                                onCheckedChange = { doNotShowAgain = it },
                            )
                            Text(
                                text = "Do not show again",
                                style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = {
                            if (doNotShowAgain) {
                                preferences.discordInvitePromptDismissed().set(true)
                            }
                            sessionDismissed = true
                            showDialog = false
                        },
                    ) {
                        Text("Maybe later")
                    }
                },
                confirmButton = {
                    androidx.compose.material3.Button(
                        onClick = {
                            preferences.discordInvitePromptDismissed().set(true)
                            sessionDismissed = true
                            showDialog = false
                            context.openInBrowser(inviteUrl)
                        },
                    ) {
                        Text("Join Discord")
                    }
                },
            )
        }
    }

    @Composable
    private fun ShowOnboarding() {
        val navigator = LocalNavigator.currentOrThrow

        LaunchedEffect(Unit) {
            if (!preferences.shownOnboardingFlow().get() && navigator.lastItem !is OnboardingScreen) {
                navigator.push(OnboardingScreen())
            }
        }
    }

    /**
     * Sets custom splash screen exit animation on devices prior to Android 12.
     *
     * When custom animation is used, status and navigation bar color will be set to transparent and will be restored
     * after the animation is finished.
     */
    @Suppress("Deprecation")
    private fun setSplashScreenExitAnimation(splashScreen: SplashScreen?) {
        val root = findViewById<View>(android.R.id.content)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && splashScreen != null) {
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = Color.TRANSPARENT

            splashScreen.setOnExitAnimationListener { splashProvider ->
                // For some reason the SplashScreen applies (incorrect) Y translation to the iconView
                splashProvider.iconView.translationY = 0F

                val activityAnim = ValueAnimator.ofFloat(1F, 0F).apply {
                    interpolator = LinearOutSlowInInterpolator()
                    duration = SPLASH_EXIT_ANIM_DURATION
                    addUpdateListener { va ->
                        val value = va.animatedValue as Float
                        root.translationY = value * 16.dpToPx
                    }
                }

                val splashAnim = ValueAnimator.ofFloat(1F, 0F).apply {
                    interpolator = FastOutSlowInInterpolator()
                    duration = SPLASH_EXIT_ANIM_DURATION
                    addUpdateListener { va ->
                        val value = va.animatedValue as Float
                        splashProvider.view.alpha = value
                    }
                    doOnEnd {
                        splashProvider.remove()
                    }
                }

                activityAnim.start()
                splashAnim.start()
            }
        }
    }

    private fun handleIntentAction(intent: Intent, navigator: Navigator): Boolean {
        val notificationId = intent.getIntExtra("notificationId", -1)
        if (notificationId > -1) {
            NotificationReceiver.dismissNotification(
                applicationContext,
                notificationId,
                intent.getIntExtra("groupId", 0),
            )
        }

        val tabToOpen = when (intent.action) {
            Constants.SHORTCUT_ANIMELIB -> HomeScreen.HomeTab.AnimeLib()
            Constants.SHORTCUT_ANIME -> {
                val idToOpen = intent.extras?.getLong(Constants.ANIME_EXTRA)
                if (idToOpen != null) {
                    navigator.popUntilRoot()
                    HomeScreen.HomeTab.AnimeLib(idToOpen)
                } else {
                    null
                }
            }
            Constants.SHORTCUT_UPDATES -> HomeScreen.HomeTab.Updates
            Constants.SHORTCUT_HISTORY -> HomeScreen.HomeTab.History
            Constants.SHORTCUT_SOURCES -> HomeScreen.HomeTab.Browse(false)
            Constants.SHORTCUT_ANIMEEXTENSIONS -> HomeScreen.HomeTab.Browse(true, true)
            Constants.SHORTCUT_ANIME_DOWNLOADS -> {
                navigator.popUntilRoot()
                HomeScreen.HomeTab.More(toDownloads = true)
            }
            Constants.SHORTCUT_LIBRARY_UPDATE_ERRORS -> {
                navigator.popUntilRoot()
                navigator.push(LibraryUpdateErrorScreen())
                null
            }
            Intent.ACTION_SEARCH, Intent.ACTION_SEND, "com.google.android.gms.actions.SEARCH_ACTION" -> {
                // If the intent match the "standard" Android search intent
                // or the Google-specific search intent (triggered by saying or typing "search *query* on *Tachiyomi*" in Google Search/Google Assistant)

                // Get the search query provided in extras, and if not null, perform a global search with it.
                val query = intent.getStringExtra(SearchManager.QUERY)
                    ?: intent.getStringExtra(Intent.EXTRA_TEXT)

                if (!query.isNullOrEmpty()) {
                    navigator.popUntilRoot()

                    navigator.push(GlobalSearchScreen(query))
                    navigator.push(DeepLinkScreen(query))
                }
                null
            }
            INTENT_ANIMESEARCH -> { // Same as above
                val query = intent.getStringExtra(INTENT_SEARCH_QUERY)
                if (!query.isNullOrEmpty()) {
                    val filter = intent.getStringExtra(INTENT_SEARCH_FILTER)
                    navigator.popUntilRoot()
                    navigator.push(GlobalSearchScreen(query, filter))
                }
                null
            }
            Intent.ACTION_VIEW -> {
                // Handling opening of backup files
                if (intent.data.toString().endsWith(".tachibk")) {
                    navigator.popUntilRoot()
                    navigator.push(RestoreBackupScreen(intent.data.toString()))
                }
                // Deep link to add anime extension repo
                else if ((intent.scheme == "hikaru" || intent.scheme == "aniyomi" || intent.scheme == "mihon" || intent.scheme == "tachiyomi") && intent.data?.host == "add-repo") {
                    intent.data?.getQueryParameter("url")?.let { repoUrl ->
                        navigator.popUntilRoot()
                        navigator.push(ExtensionReposScreen(repoUrl))
                    }
                }
                null
            }
            else -> null
        }

        if (tabToOpen != null) {
            lifecycleScope.launch { HomeScreen.openTab(tabToOpen) }
        }

        ready = true
        return true
    }

    override fun onPause() {
        super.onPause()
        ProcessLifecycleOwner.get().lifecycleScope.launch(Dispatchers.IO) {
            runCatching { AnimeCoverMetadata.save() }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)

        ExternalIntents.externalIntents.animeId?.let {
            outState.putLong(SAVED_STATE_ANIME_KEY, it)
        }
        ExternalIntents.externalIntents.episodeId?.let {
            outState.putLong(SAVED_STATE_EPISODE_KEY, it)
        }
    }

    companion object {
        private const val DISCORD_PROMPT_DELAY_MS = 900L
        const val INTENT_ANIMESEARCH = "eu.kanade.tachiyomi.ANIMESEARCH"
        const val INTENT_SEARCH_QUERY = "query"
        const val INTENT_SEARCH_FILTER = "filter"

        const val SAVED_STATE_ANIME_KEY = "saved_state_anime_key"
        const val SAVED_STATE_EPISODE_KEY = "saved_state_episode_key"

        private var externalPlayerResult: ActivityResultLauncher<Intent>? = null

        suspend fun startPlayerActivity(
            context: Context,
            animeId: Long,
            episodeId: Long,
            extPlayer: Boolean,
            video: Video? = null,
            hosterIndex: Int = -1,
            videoIndex: Int = -1,
            hosterList: List<Hoster>? = null,
        ) {
            val isTv = context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
            if (extPlayer && !isTv) {
                val intent = try {
                    ExternalIntents.newIntent(context, animeId, episodeId, video)
                } catch (e: Exception) {
                    logcat(LogPriority.ERROR, e)
                    withUIContext { Injekt.get<Application>().toast(e.message) }
                    null
                } ?: return

                val chooserIntent = if (intent.getPackage() == null && intent.component == null) {
                    Intent.createChooser(intent, context.getString(R.string.action_play_externally))
                } else {
                    intent
                }

                try {
                    externalPlayerResult?.launch(chooserIntent)
                } catch (e: Exception) {
                    logcat(LogPriority.ERROR, e)
                    withUIContext { context.toast("No external player found") }
                }
            } else {
                context.startActivity(
                    PlayerActivity.newIntent(
                        context,
                        animeId,
                        episodeId,
                        hosterList,
                        hosterIndex,
                        videoIndex,
                    ),
                )
            }
        }
    }
}

// Splash screen
private const val SPLASH_MAX_DURATION = 5000 // ms
private const val SPLASH_EXIT_ANIM_DURATION = 400L // ms

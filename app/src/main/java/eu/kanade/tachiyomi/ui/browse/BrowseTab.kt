package eu.kanade.tachiyomi.ui.browse

import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.animation.AnimatedContent
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.LiveTv
import androidx.compose.material.icons.outlined.FilterList
import androidx.compose.material.icons.outlined.Panorama
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import cafe.adriel.voyager.core.model.rememberScreenModel
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.Navigator
import cafe.adriel.voyager.navigator.currentOrThrow
import cafe.adriel.voyager.navigator.tab.TabOptions
import eu.kanade.domain.ui.UiPreferences
import eu.kanade.domain.ui.model.PanoramaMode
import eu.kanade.presentation.anime.components.LocalPanoramaCover
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.browse.iptv.IptvBrowseContent
import eu.kanade.presentation.components.TabbedScreen
import eu.kanade.presentation.more.settings.screen.browse.ExtensionReposScreen
import eu.kanade.presentation.util.Tab
import eu.kanade.tachiyomi.data.connections.discord.DiscordRPCService
import eu.kanade.tachiyomi.data.connections.discord.DiscordScreen
import eu.kanade.tachiyomi.ui.browse.extension.ExtensionsScreenModel
import eu.kanade.tachiyomi.ui.browse.extension.extensionsTab
import eu.kanade.tachiyomi.ui.browse.migration.sources.migrateSourceTab
import eu.kanade.tachiyomi.ui.browse.source.globalsearch.GlobalSearchScreen
import eu.kanade.tachiyomi.ui.browse.source.sourcesTab
import eu.kanade.tachiyomi.ui.home.FeedManageScreen
import eu.kanade.tachiyomi.ui.home.FeedTab
import eu.kanade.tachiyomi.ui.main.MainActivity
import mihon.feature.announcements.AnnouncementFetchScope
import mihon.feature.announcements.AnnouncementSort
import mihon.feature.announcements.AnnouncementsTab
import mihon.feature.announcements.AnnouncementsScreenModel
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toPersistentList
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import tachiyomi.i18n.MR
import tachiyomi.i18n.sy.SYMR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.theme.active
import tachiyomi.presentation.core.util.collectAsState as collectAsStatePref
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import androidx.compose.runtime.collectAsState as collectAsStateFlow

data object BrowseTab : Tab {

    override val options: TabOptions
        @Composable
        get() {
            return TabOptions(
                index = 3u,
                title = stringResource(MR.strings.browse),
                icon = null, // Handled in HomeScreen
            )
        }

    override suspend fun onReselect(navigator: Navigator) {
        navigator.push(GlobalSearchScreen())
    }

    private val switchToExtensionTabChannel = kotlinx.coroutines.channels.Channel<Unit>(
        1,
        kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )

    fun showExtension() {
        switchToExtensionTabChannel.trySend(Unit)
    }

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val navigator = LocalNavigator.currentOrThrow
        val uiPreferences = remember { Injekt.get<UiPreferences>() }
        val showFeedInBrowse by uiPreferences.showFeedInBrowse().collectAsStatePref()
        val browseIptvMode by uiPreferences.browseIptvMode().collectAsStatePref()

        // Hoisted for extensions tab's search bar
        val extensionsScreenModel = rememberScreenModel { ExtensionsScreenModel() }
        val extensionSearchQuery by remember(extensionsScreenModel) {
            extensionsScreenModel.state.map { it.searchQuery }.distinctUntilChanged()
        }.collectAsStateFlow(initial = extensionsScreenModel.state.value.searchQuery)
        val announcementsScreenModel = rememberScreenModel { AnnouncementsScreenModel() }
        LaunchedEffect(announcementsScreenModel) {
            announcementsScreenModel.ensureAppAnnouncementsLoaded()
        }
        val hasUnreadAppAnnouncements by remember(announcementsScreenModel) {
            announcementsScreenModel.appState.map { it.hasUnreadBadge }.distinctUntilChanged()
        }.collectAsStateFlow(initial = false)
        val selectedAnnouncementSection = announcementsScreenModel.selectedSectionIndex
        val hasAnnouncementsFilters by remember(announcementsScreenModel) {
            announcementsScreenModel.state.map { state ->
                val s = state as? AnnouncementsScreenModel.State.Success
                val scopeFiltered = s != null && (
                    s.fetchScope != AnnouncementFetchScope.AUTO || s.libraryRadarOnly
                    )
                s != null && (
                    s.selectedCategory != null || scopeFiltered || s.includeAdult ||
                        s.sort != AnnouncementSort.AIRING_SOON
                    )
            }.distinctUntilChanged()
        }.collectAsStateFlow(initial = false)
        val activeFilterTint = MaterialTheme.colorScheme.active
        val filterTitle = stringResource(MR.strings.action_filter)

        val sourcesTab = sourcesTab()
        val extensionsTab = extensionsTab(extensionsScreenModel)
        val migrateSourceTab = migrateSourceTab()

        val globalPanorama = LocalPanoramaCover.current
        val feedMode by uiPreferences.feedPanoramaMode().collectAsStatePref() as State<PanoramaMode>
        val effectivePanorama = remember(globalPanorama, feedMode) { feedMode.resolve(globalPanorama) }

        val tabs = remember(
            showFeedInBrowse,
            sourcesTab,
            extensionsTab,
            migrateSourceTab,
            feedMode,
            effectivePanorama,
            announcementsScreenModel,
            hasAnnouncementsFilters,
            hasUnreadAppAnnouncements,
            selectedAnnouncementSection,
            activeFilterTint,
            filterTitle,
        ) {
            buildList {
                add(sourcesTab)
                if (showFeedInBrowse) {
                    add(
                        eu.kanade.presentation.components.TabContent(
                            titleRes = SYMR.strings.feed,
                            searchEnabled = false,
                            actions = persistentListOf(
                                AppBar.Action(
                                    title = "Toggle Panorama",
                                    icon = Icons.Outlined.Panorama,
                                    onClick = {
                                        val next = when (feedMode) {
                                            PanoramaMode.FOLLOW_GLOBAL -> PanoramaMode.FORCE_ON
                                            PanoramaMode.FORCE_ON -> PanoramaMode.FORCE_OFF
                                            PanoramaMode.FORCE_OFF -> PanoramaMode.FOLLOW_GLOBAL
                                        }
                                        uiPreferences.feedPanoramaMode().set(next)
                                    },
                                ),
                                AppBar.Action(
                                    title = "Edit Feed",
                                    icon = Icons.Outlined.Settings,
                                    onClick = { 
                                        navigator.push(FeedManageScreen())
                                    },
                                ),
                            ),
                            content = { contentPadding, _ -> 
                                FeedTab.Content(contentPadding, effectivePanorama)
                            }
                        )
                    )
                }
                add(
                    eu.kanade.presentation.components.TabContent(
                        titleRes = MR.strings.announcements,
                        showDotBadge = hasUnreadAppAnnouncements,
                        searchEnabled = false,
                        actions = buildList {
                            if (selectedAnnouncementSection == AnnouncementsScreenModel.SECTION_ANIME) {
                                add(
                                    AppBar.Action(
                                        title = filterTitle,
                                        icon = Icons.Outlined.FilterList,
                                        iconTint = if (hasAnnouncementsFilters) activeFilterTint else null,
                                        onClick = { announcementsScreenModel.openFilters() },
                                    ),
                                )
                            }
                            add(
                                AppBar.Action(
                                    title = "Reload",
                                    icon = Icons.Outlined.Refresh,
                                    onClick = { announcementsScreenModel.refreshActiveSection() },
                                ),
                            )
                        }.toPersistentList(),
                        content = { contentPadding, snackbarHostState ->
                            AnnouncementsTab.Content(contentPadding, announcementsScreenModel, snackbarHostState)
                        },
                    ),
                )
                add(extensionsTab)
                add(migrateSourceTab)
            }.toPersistentList()
        }

        val state = rememberPagerState { tabs.size }

        AnimatedContent(
            targetState = browseIptvMode,
            label = "browse_mode_switch",
        ) { isIptv ->
            if (isIptv) {
                IptvBrowseContent(
                    onSwitchToRegular = { uiPreferences.browseIptvMode().set(false) },
                    onManageRepos = {
                        navigator.push(ExtensionReposScreen(initialTab = ExtensionReposScreen.TAB_IPTV))
                    },
                )
            } else {
                TabbedScreen(
                    titleRes = MR.strings.browse,
                    tabs = tabs,
                    state = state,
                    searchQuery = extensionSearchQuery,
                    onChangeSearchQuery = extensionsScreenModel::search,
                    scrollable = false,
                    testTagPrefix = "browse",
                    globalActions = persistentListOf(
                        AppBar.Action(
                            title = "Switch to IPTV",
                            icon = Icons.Outlined.LiveTv,
                            onClick = { uiPreferences.browseIptvMode().set(true) },
                        ),
                    ),
                )
            }
        }
        LaunchedEffect(state, showFeedInBrowse) {
            switchToExtensionTabChannel.receiveAsFlow()
                .collectLatest { 
                    val targetPage = if (showFeedInBrowse) 3 else 2
                    state.scrollToPage(targetPage) 
                }
        }

        LaunchedEffect(Unit) {
            (context as? MainActivity)?.ready = true
            // AM (DISCORD) -->
            DiscordRPCService.setAnimeScreen(context, DiscordScreen.BROWSE)
            // <-- AM (DISCORD)
        }
    }
}

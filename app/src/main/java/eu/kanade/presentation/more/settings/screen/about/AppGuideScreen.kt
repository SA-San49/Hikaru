package eu.kanade.presentation.more.settings.screen.about

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.outlined.Campaign
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.HelpOutline
import androidx.compose.material.icons.outlined.PlayCircleOutline
import androidx.compose.material.icons.outlined.RocketLaunch
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.util.LocalBackPress
import eu.kanade.presentation.util.Screen
import tachiyomi.presentation.core.components.ScrollbarLazyColumn
import tachiyomi.presentation.core.components.material.Scaffold

private data class GuideItem(
    val title: String,
    val detail: String,
)

private data class GuideSection(
    val id: String,
    val title: String,
    val summary: String,
    val icon: ImageVector,
    val items: List<GuideItem>,
)

object AppGuideScreen : Screen() {
    private fun readResolve(): Any = AppGuideScreen

    private val sections = listOf(
        GuideSection(
            id = "getting_started",
            title = "Getting Started & Permissions",
            summary = "First-run setup, required permissions, and restoring backups",
            icon = Icons.Outlined.RocketLaunch,
            items = listOf(
                GuideItem(
                    "First-time Setup",
                    "During onboarding you choose your theme, storage folder, and permissions. You can also restore an existing backup instead of starting fresh.",
                ),
                GuideItem(
                    "Install Apps Permission",
                    "Required on Android to install or update anime source extensions from the Extensions tab.",
                ),
                GuideItem(
                    "Background Battery Usage",
                    "Allowing unrestricted background usage helps library updates, downloads, airing schedule bells, and auto-refresh run reliably even while the app is closed.",
                ),
                GuideItem(
                    "Notifications",
                    "Grant notification permission so airing schedule alerts, release-date confirmations, download progress, and library updates arrive on time.",
                ),
            ),
        ),
        GuideSection(
            id = "library",
            title = "Library, Categories & Updates",
            summary = "Organizing shows, filters, sorting, and custom covers",
            icon = Icons.Outlined.VideoLibrary,
            items = listOf(
                GuideItem(
                    "Library & Categories",
                    "Add anime from any source to your Library. Create custom categories under More → Categories to organize shows (e.g., Watching, Plan to Watch, Completed).",
                ),
                GuideItem(
                    "Filtering & Sorting",
                    "Tap the filter icon in Library to filter by Downloaded, Unseen, Started, Completed, or Tracking status, and sort by Alphabetical, Last watched, Unseen count, or Date added.",
                ),
                GuideItem(
                    "Library Updates & Errors",
                    "Pull down in Library to check for new episodes across tracked categories. Failed updates are logged under More → Library update errors.",
                ),
                GuideItem(
                    "History",
                    "The History tab lists recently watched episodes so you can resume right where you left off. Turn on Incognito Mode in More to pause history recording temporarily.",
                ),
                GuideItem(
                    "Downloaded Only",
                    "Toggle Downloaded only in More to filter your Library down to shows with locally saved episodes for offline viewing.",
                ),
            ),
        ),
        GuideSection(
            id = "extensions",
            title = "Extensions, Repositories & Browse",
            summary = "Adding repos, installing extensions, global search, and source settings",
            icon = Icons.Outlined.Extension,
            items = listOf(
                GuideItem(
                    "Pre-added Extension Repositories",
                    "Hikaru starts with two community anime extension repositories pre-added (salmanbappi and yuzono). Neither is hardcoded—you can remove or re-add them anytime in More → Extensions → Extension Repositories.",
                ),
                GuideItem(
                    "Installing & Trusting Extensions",
                    "Open Browse → Extensions to browse available sources, install them, or update installed ones. Untrusted third-party extensions ask for approval before running.",
                ),
                GuideItem(
                    "Dedicated Extension Settings",
                    "Open More → Extensions → Extension Settings to manage repositories, choose your extension installer method (Package Installer, Legacy, Shizuku, or Private), toggle NSFW sources, hide items already in your library, configure auto-search, and control related anime suggestions.",
                ),
                GuideItem(
                    "Extension Health",
                    "Use Extension Health (inside Extension Settings or More → System) to inspect source connectivity and quickly spot broken sources.",
                ),
                GuideItem(
                    "Global Search",
                    "Tap the search icon in Browse → Sources to search across all enabled extensions simultaneously.",
                ),
            ),
        ),
        GuideSection(
            id = "announcements",
            title = "Announcements (Anime & App)",
            summary = "Upcoming anime tracker, Sequel & Library Radar, 18+ filter, and team updates",
            icon = Icons.Outlined.Campaign,
            items = listOf(
                GuideItem(
                    "Anime Announcements",
                    "Located at Browse → Announcements → Anime. Shows upcoming anime from AniList with English titles preferred, extra-large posters, formats (TV, Movie, ONA, OVA, Special, TV Short, Music), synopsis, source material, characters, staff, relations, studios, external links, and playable trailers.",
                ),
                GuideItem(
                    "Sequel Filter & Quick Chips",
                    "Use the horizontal chips at the top—All, Sequel, Library Radar, and formats—to quickly narrow upcoming releases. Sequel shows upcoming continuations tied to prior seasons.",
                ),
                GuideItem(
                    "Library Radar",
                    "Scans your library against AniList relations (including MAL-tracked shows) and caches results by title ID so it stays fast. Scanning starts automatically when you enter Announcements—even while the Library Radar filter is off—and shows live progress below the toggle in Filters.",
                ),
                GuideItem(
                    "Fetch Scope",
                    "In Announcements Filters, choose Auto (200–300 upcoming anime) or limit upcoming announcements to 1, 2, 3, 4, or 5 years ahead.",
                ),
                GuideItem(
                    "Include 18+ Content",
                    "AniList adult/hentai (isAdult) announcements are fetched separately and cached quietly. They stay hidden unless Include 18+ content is turned on in Filters, and every 18+ title displays an 18+ badge.",
                ),
                GuideItem(
                    "Expandable Upcoming Episodes & Tracker Sync",
                    "Inside an announcement detail page, up to 6 upcoming episodes show initially with an arrow toggle to expand the full list. If you are logged into AniList, MAL, Kitsu, Simkl, or another tracker, you can add the anime straight to your watchlist.",
                ),
                GuideItem(
                    "Auto-Refresh & Release Date Notifications",
                    "Set Auto refresh (Off, 6h, 12h, 24h, 2d, 5d, or 7d) in Filters. The status card shows the real last refresh time and how many new titles were found. Toggle Release date notifications to get alerted when an upcoming anime confirms its release date.",
                ),
                GuideItem(
                    "App Announcements, Reactions & Replies",
                    "Switch to Browse → Announcements → App for team updates, release notes, and pinned notices (no login required to read). Add any emoji reaction from your keyboard just like Discord, or reply to any post after logging in with AniList. Verified staff badges and moderation actions (Warn, Mute, Ban, Delete) work seamlessly.",
                ),
            ),
        ),
        GuideSection(
            id = "schedule",
            title = "Airing Schedule & Episode Bells",
            summary = "Weekly & calendar views, sources, background alerts, and preload",
            icon = Icons.Outlined.Schedule,
            items = listOf(
                GuideItem(
                    "Weekly & Calendar Views",
                    "The Schedule tab displays episodes airing each day this week plus a full month calendar view, using either AniList or LiveChart as your primary source.",
                ),
                GuideItem(
                    "Episode Bell Alerts",
                    "Tap the bell icon on any airing anime for a one-time alert on that episode. Long-press the bell to follow every episode until the series ends. Alerts use exact alarms when permitted plus a WorkManager safety net so notifications still fire even when the app is closed.",
                ),
                GuideItem(
                    "Auto-Refresh & Preload Next Week",
                    "Schedule auto-refresh runs in the background (enabled by default) and restores automatically after phone reboots or app updates. You can optionally enable Preload next week's schedule in Schedule settings.",
                ),
            ),
        ),
        GuideSection(
            id = "player",
            title = "Internal Video Player & AniSkip",
            summary = "Playback controls, skipping intros/outros, subtitles, and decoding",
            icon = Icons.Outlined.PlayCircleOutline,
            items = listOf(
                GuideItem(
                    "Player Settings",
                    "Configure playback speed, hardware/software decoding, audio language, subtitle styling, aspect ratio, orientation, and touch gestures under More → Player settings.",
                ),
                GuideItem(
                    "AniSkip (OP / ED Skipping)",
                    "Enable AniSkip inside Player settings to automatically fetch intro, outro, and recap timestamps—even when the video file has no embedded chapters.",
                ),
                GuideItem(
                    "Resume & Progress Sync",
                    "Hikaru saves playback position per episode, marks episodes watched at your configured threshold, and syncs progress with connected trackers.",
                ),
            ),
        ),
        GuideSection(
            id = "tracking_community",
            title = "Tracking, Comments & Discord",
            summary = "Syncing watchlists, anime comments, roles, and Discord community",
            icon = Icons.Outlined.Groups,
            items = listOf(
                GuideItem(
                    "Supported Trackers",
                    "Connect AniList, MyAnimeList, Kitsu, Simkl, Jellyfin, or TMDB in Settings → Tracking to sync episode progress, scores, and statuses automatically.",
                ),
                GuideItem(
                    "Comments & Moderation",
                    "Log in with AniList to post comments, reply, vote, add reactions on App Announcements, and report rule-breaking posts. Staff members (Moderator, Admin, Super Admin, App Owner, Owner) receive a Community Management entry in More.",
                ),
                GuideItem(
                    "Discord Rich Presence & Server",
                    "You can share what you're watching via Discord RPC in Settings → Connections. Join the official Hikaru Discord server anytime from More → About → Discord.",
                ),
            ),
        ),
        GuideSection(
            id = "storage_backup",
            title = "Downloads, Storage, Backups & Sync",
            summary = "Offline downloads, lossless cache optimization, Telegram/cloud, backups",
            icon = Icons.Outlined.Storage,
            items = listOf(
                GuideItem(
                    "Download Queue",
                    "Download episodes for offline playback and track active or paused jobs under More → Download queue.",
                ),
                GuideItem(
                    "Lossless Storage & Cache Optimization",
                    "Hikaru avoids arbitrary deletion caps. Text/JSON caches and cold logs are losslessly compressed with GZIP BEST_COMPRESSION, cold PNG covers/posters are losslessly converted to WEBP_LOSSLESS (API 30+) only when smaller, and SQLite runs safe WAL checkpoint + conditional VACUUM to reclaim empty pages without deleting data.",
                ),
                GuideItem(
                    "External Storage & Services",
                    "Open More → External storage and services to configure Telegram and other external media integrations.",
                ),
                GuideItem(
                    "Backups & Sync",
                    "Create manual or scheduled backups of your library, categories, history, tracking links, and extension repositories under More → Data and storage. You can also configure cloud sync (e.g., Google Drive / Dropbox / Sync providers) there.",
                ),
            ),
        ),
        GuideSection(
            id = "appearance_privacy",
            title = "Appearance, Navigation & Privacy",
            summary = "Themes, bottom bar layout, app lock, and incognito mode",
            icon = Icons.Outlined.Security,
            items = listOf(
                GuideItem(
                    "Themes & Bottom Navigation",
                    "Pick light/dark themes, accent colors, and customize bottom bar tabs & transitions in More → Settings and More → Navigation settings.",
                ),
                GuideItem(
                    "Privacy & Security",
                    "Enable Incognito Mode in More to pause watch history. Configure App Lock (PIN/biometrics), Secure Screen (block screenshots/recents preview), and NSFW source authentication inside Settings.",
                ),
            ),
        ),
        GuideSection(
            id = "troubleshooting",
            title = "Troubleshooting & FAQ",
            summary = "Quick fixes for notifications, battery limits, feeds, and updates",
            icon = Icons.Outlined.HelpOutline,
            items = listOf(
                GuideItem(
                    "Notifications not arriving when closed?",
                    "Check Android App Info → Notifications (enabled), Battery → Unrestricted, and Alarms & reminders (Allow). Some OEMs (Vivo, Xiaomi, Oppo, Samsung) aggressively sleep apps unless Unrestricted/Autostart is enabled.",
                ),
                GuideItem(
                    "Announcements refreshing slowly?",
                    "AniList enforces strict rate limits. Hikaru batches queries, caches titles compressed on disk, and retries automatically on 429 responses.",
                ),
                GuideItem(
                    "Deleted a default repo by mistake?",
                    "Go to More → Extensions → Extension Repositories, tap +, and paste either repo URL again.",
                ),
                GuideItem(
                    "App Updates & Release Notes",
                    "Visit More → About to check for updates, view What's New, copy debug info (tap Version), check open-source licenses, or open Discord/GitHub.",
                ),
            ),
        ),
    )

    @Composable
    override fun Content() {
        val handleBack = LocalBackPress.current
        var query by rememberSaveable { mutableStateOf("") }
        var expandedId by rememberSaveable { mutableStateOf<String?>(sections.first().id) }

        val filtered = remember(query) {
            val q = query.trim().lowercase()
            if (q.isEmpty()) {
                sections
            } else {
                sections.mapNotNull { section ->
                    val matchesSection = section.title.lowercase().contains(q) ||
                        section.summary.lowercase().contains(q)
                    val matchingItems = section.items.filter {
                        it.title.lowercase().contains(q) || it.detail.lowercase().contains(q)
                    }
                    when {
                        matchesSection -> section
                        matchingItems.isNotEmpty() -> section.copy(items = matchingItems)
                        else -> null
                    }
                }
            }
        }

        Scaffold(
            topBar = { scrollBehavior ->
                AppBar(
                    title = "App Guide",
                    navigateUp = if (handleBack != null) handleBack::invoke else null,
                    scrollBehavior = scrollBehavior,
                )
            },
            containerColor = MaterialTheme.colorScheme.background,
        ) { contentPadding ->
            ScrollbarLazyColumn(
                contentPadding = PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = 12.dp,
                    bottom = 24.dp + contentPadding.calculateBottomPadding(),
                ),
                modifier = Modifier.padding(top = contentPadding.calculateTopPadding()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item(key = "intro") {
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Outlined.MenuBook,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(28.dp),
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Complete Hikaru Guide",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                )
                                Text(
                                    text = "Every feature and setting explained clearly for new and power users.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }

                item(key = "search") {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        placeholder = { Text("Search features, settings, or tips…") },
                        leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                items(items = filtered, key = { it.id }) { section ->
                    val isExpanded = query.isNotBlank() || expandedId == section.id
                    GuideSectionCard(
                        section = section,
                        expanded = isExpanded,
                        onToggle = {
                            expandedId = if (expandedId == section.id) null else section.id
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun GuideSectionCard(
    section: GuideSection,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = colors.surfaceContainerLow,
        border = BorderStroke(
            1.dp,
            if (expanded) colors.primary.copy(alpha = 0.35f) else colors.outlineVariant.copy(alpha = 0.25f),
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggle)
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    imageVector = section.icon,
                    contentDescription = null,
                    tint = colors.primary,
                    modifier = Modifier.size(22.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = section.title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = section.summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
                Icon(
                    imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    contentDescription = null,
                    tint = colors.onSurfaceVariant,
                )
            }
            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.25f))
                    section.items.forEach { item ->
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = item.title,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.onSurface,
                            )
                            Text(
                                text = item.detail,
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                            )
                        }
                    }
                    Spacer(modifier = Modifier.size(2.dp))
                }
            }
        }
    }
}

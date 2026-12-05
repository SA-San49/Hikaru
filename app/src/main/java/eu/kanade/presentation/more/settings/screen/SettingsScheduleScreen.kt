package eu.kanade.presentation.more.settings.screen

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableMap
import mihon.feature.airingschedule.ScheduleDataRefreshWorker
import mihon.feature.airingschedule.SchedulePreferences
import mihon.feature.airingschedule.ScheduleRefreshWorker
import mihon.feature.airingschedule.UploadDelayTracker
import mihon.feature.airingschedule.notification.ScheduleNotifications
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

object SettingsScheduleScreen : SearchableSettings {

    @ReadOnlyComposable
    @Composable
    override fun getTitleRes() = MR.strings.pref_category_schedule

    @Composable
    override fun getPreferences(): List<Preference> {
        val context = LocalContext.current
        val schedulePreferences = remember { Injekt.get<SchedulePreferences>() }
        val sourcePreferences = remember { Injekt.get<SourcePreferences>() }
        val sourceManager = remember { Injekt.get<SourceManager>() }
        val uploadDelayTracker = remember { Injekt.get<UploadDelayTracker>() }

        val catalogueSources by sourceManager.catalogueSources.collectAsState(
            initial = sourceManager.getCatalogueSources(),
        )

        val autoRefreshEnabledPref = schedulePreferences.scheduleAutoRefreshEnabled()
        val autoRefreshEnabled by autoRefreshEnabledPref.changes().collectAsState(
            initial = autoRefreshEnabledPref.get(),
        )
        val autoRefreshFrequencyPref = schedulePreferences.scheduleAutoRefreshFrequency()
        val autoRefreshFrequency by autoRefreshFrequencyPref.changes().collectAsState(
            initial = autoRefreshFrequencyPref.get(),
        )
        val lastAutoRefreshPref = schedulePreferences.scheduleLastAutoRefresh()
        val lastAutoRefresh by lastAutoRefreshPref.changes().collectAsState(
            initial = lastAutoRefreshPref.get(),
        )

        val uploadDelayEnabledPref = schedulePreferences.uploadDelayEnabled()
        val uploadDelayEnabled by uploadDelayEnabledPref.changes().collectAsState(
            initial = uploadDelayEnabledPref.get(),
        )
        val uploadDelayIntervalPref = schedulePreferences.uploadDelayRefreshInterval()
        val uploadDelayInterval by uploadDelayIntervalPref.changes().collectAsState(
            initial = uploadDelayIntervalPref.get(),
        )
        val customUploadDelayPref = schedulePreferences.customUploadDelayMinutes()
        val customUploadDelay by customUploadDelayPref.changes().collectAsState(
            initial = customUploadDelayPref.get(),
        )
        val favoriteSourceIdsPref = schedulePreferences.favoriteSourceIds()
        val favoriteSourceIds by favoriteSourceIdsPref.changes().collectAsState(
            initial = favoriteSourceIdsPref.get(),
        )
        val pinnedSourceIdsPref = sourcePreferences.pinnedSources()
        val pinnedSourceIds by pinnedSourceIdsPref.changes().collectAsState(
            initial = pinnedSourceIdsPref.get(),
        )
        val syncStatusPref = schedulePreferences.sourceFeedSyncStatus()
        val syncStatus by syncStatusPref.changes().collectAsState(
            initial = syncStatusPref.get(),
        )
        val lastSyncPref = schedulePreferences.lastSourceFeedSyncTime()
        val lastSync by lastSyncPref.changes().collectAsState(
            initial = lastSyncPref.get(),
        )
        val sourceDelaysRawPref = schedulePreferences.sourceUploadDelays()
        val sourceDelaysRaw by sourceDelaysRawPref.changes().collectAsState(
            initial = sourceDelaysRawPref.get(),
        )
        val learnedDelays = remember(sourceDelaysRaw) { uploadDelayTracker.getDelays() }

        var exactAlarmsAllowed by remember {
            mutableStateOf(ScheduleNotifications.canScheduleExactAlarms(context))
        }

        // Ensure periodic workers are registered without resetting their countdown timers.
        LaunchedEffect(Unit) {
            exactAlarmsAllowed = ScheduleNotifications.canScheduleExactAlarms(context)
            ScheduleDataRefreshWorker.ensureScheduled(context)
            ScheduleRefreshWorker.ensureScheduled(context)
        }

        val installedSourceOptions = remember(catalogueSources) {
            catalogueSources
                .distinctBy { it.id }
                .sortedWith(compareBy({ it.name.lowercase() }, { it.lang.lowercase() }))
                .associate { src ->
                    src.id.toString() to "${src.name} (${src.lang.uppercase()})"
                }
                .toImmutableMap()
        }

        val titleLanguageOptions = mapOf(
            SchedulePreferences.TitleLanguage.USER_PREFERRED to "User Preferred (AniList default)",
            SchedulePreferences.TitleLanguage.ENGLISH to "English",
            SchedulePreferences.TitleLanguage.ROMAJI to "Romaji",
            SchedulePreferences.TitleLanguage.NATIVE to "Native",
        ).toImmutableMap()

        val primarySourceOptions = mapOf(
            SchedulePreferences.ScheduleSource.ANILIST to "AniList",
            SchedulePreferences.ScheduleSource.LIVECHART to "LiveChart",
        ).toImmutableMap()

        val intervalOptions = mapOf(
            SchedulePreferences.UploadDelayInterval.THIRTY_MIN to "Every 30 minutes",
            SchedulePreferences.UploadDelayInterval.ONE_HOUR to "Every 1 hour",
            SchedulePreferences.UploadDelayInterval.TWO_HOURS to "Every 2 hours",
            SchedulePreferences.UploadDelayInterval.SIX_HOURS to "Every 6 hours",
            SchedulePreferences.UploadDelayInterval.TWELVE_HOURS to "Every 12 hours",
            SchedulePreferences.UploadDelayInterval.CUSTOM to "Custom delay (set your own minutes)",
            SchedulePreferences.UploadDelayInterval.NEVER to "Never (manual only)",
        ).toImmutableMap()

        val autoRefreshFrequencyOptions = mapOf(
            SchedulePreferences.AutoRefreshFrequency.EVERY_1_DAY to "Every 1 day",
            SchedulePreferences.AutoRefreshFrequency.EVERY_2_DAYS to "Every 2 days",
            SchedulePreferences.AutoRefreshFrequency.EVERY_3_DAYS to "Every 3 days",
            SchedulePreferences.AutoRefreshFrequency.EVERY_4_DAYS to "Every 4 days",
            SchedulePreferences.AutoRefreshFrequency.EVERY_5_DAYS to "Every 5 days",
            SchedulePreferences.AutoRefreshFrequency.EVERY_6_DAYS to "Every 6 days",
            SchedulePreferences.AutoRefreshFrequency.EVERY_7_DAYS to "Every 7 days",
        ).toImmutableMap()

        val effectiveTrackedSources = favoriteSourceIds.ifEmpty { pinnedSourceIds }
        val isAutoSyncMode = uploadDelayEnabled &&
            uploadDelayInterval != SchedulePreferences.UploadDelayInterval.CUSTOM &&
            uploadDelayInterval != SchedulePreferences.UploadDelayInterval.NEVER

        return listOf(
            Preference.PreferenceGroup(
                title = stringResource(MR.strings.pref_schedule_auto_refresh_group),
                preferenceItems = persistentListOf(
                    Preference.PreferenceItem.SwitchPreference(
                        pref = autoRefreshEnabledPref,
                        title = "Auto-refresh schedule",
                        subtitle = "Automatically refresh the weekly airing schedule in the background",
                        onValueChanged = { enabled ->
                            if (enabled) {
                                ScheduleDataRefreshWorker.schedule(
                                    context = context,
                                    frequency = autoRefreshFrequency,
                                    replaceExisting = true,
                                )
                                if (lastAutoRefresh <= 0L) {
                                    ScheduleDataRefreshWorker.refreshNow(context)
                                }
                            } else {
                                ScheduleDataRefreshWorker.cancel(context)
                            }
                            true
                        },
                    ),
                    Preference.PreferenceItem.ListPreference(
                        pref = autoRefreshFrequencyPref,
                        title = "Refresh frequency",
                        subtitle = "How often to refresh the schedule (1–7 days). Default: every 7 days",
                        entries = autoRefreshFrequencyOptions,
                        enabled = autoRefreshEnabled,
                        onValueChanged = { newFrequency ->
                            if (autoRefreshEnabled) {
                                ScheduleDataRefreshWorker.schedule(
                                    context = context,
                                    frequency = newFrequency,
                                    replaceExisting = true,
                                )
                            }
                            true
                        },
                    ),
                    Preference.PreferenceItem.TextPreference(
                        title = "Refresh schedule now",
                        subtitle = "Fetch the latest weekly schedule in the background immediately",
                        onClick = {
                            ScheduleDataRefreshWorker.refreshNow(context)
                            context.toast("Refreshing schedule in background…")
                        },
                    ),
                    Preference.PreferenceItem.InfoPreference(
                        title = autoRefreshSummary(
                            enabled = autoRefreshEnabled,
                            frequencyLabel = autoRefreshFrequencyOptions[autoRefreshFrequency] ?: "Every 7 days",
                            lastRefresh = lastAutoRefresh,
                        ),
                    ),
                ),
            ),
            Preference.PreferenceGroup(
                title = stringResource(MR.strings.pref_schedule_sources_title),
                preferenceItems = persistentListOf(
                    Preference.PreferenceItem.ListPreference(
                        pref = schedulePreferences.primarySource(),
                        title = "Primary schedule source",
                        subtitle = "Choose which service is tried first. The other remains an automatic fallback.",
                        entries = primarySourceOptions,
                    ),
                    Preference.PreferenceItem.MultiSelectListPreference(
                        pref = favoriteSourceIdsPref,
                        title = stringResource(MR.strings.pref_schedule_favorite_sources),
                        subtitleProvider = { selected, entries ->
                            val names = selected.mapNotNull { entries[it] }.sorted()
                            when {
                                names.isEmpty() -> "None selected (uses Browse pinned sources or all sources)"
                                names.size <= 3 -> names.joinToString(", ")
                                else -> "${names.take(3).joinToString(", ")} +${names.size - 3} more"
                            }
                        },
                        entries = installedSourceOptions,
                        onValueChanged = { newSelection ->
                            if (isAutoSyncMode && (newSelection.isNotEmpty() || pinnedSourceIds.isNotEmpty())) {
                                ScheduleRefreshWorker.syncNow(context)
                            }
                            true
                        },
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        pref = schedulePreferences.showOnlyFavoriteSources(),
                        title = "In Library only",
                        subtitle = "Only show scheduled anime already in your library (scoped to favorite sources if selected).",
                    ),
                ),
            ),
            Preference.PreferenceGroup(
                title = stringResource(MR.strings.pref_schedule_upload_delay_group),
                preferenceItems = persistentListOf(
                    Preference.PreferenceItem.SwitchPreference(
                        pref = uploadDelayEnabledPref,
                        title = "Auto-sync source upload time",
                        subtitle = "Checks your library & source feeds against official air times to learn real upload delays.",
                        onValueChanged = { enabled ->
                            if (enabled) {
                                ScheduleRefreshWorker.schedule(
                                    context = context,
                                    interval = uploadDelayInterval,
                                    replaceExisting = true,
                                )
                                if (
                                    uploadDelayInterval != SchedulePreferences.UploadDelayInterval.CUSTOM &&
                                    uploadDelayInterval != SchedulePreferences.UploadDelayInterval.NEVER
                                ) {
                                    ScheduleRefreshWorker.syncNow(context)
                                }
                            } else {
                                ScheduleRefreshWorker.cancel(context)
                            }
                            true
                        },
                    ),
                    Preference.PreferenceItem.ListPreference(
                        pref = uploadDelayIntervalPref,
                        title = "Refresh interval",
                        subtitle = "How often to check sources and refine learned upload delays using a running average",
                        entries = intervalOptions,
                        enabled = uploadDelayEnabled,
                        onValueChanged = { newInterval ->
                            if (uploadDelayEnabled) {
                                ScheduleRefreshWorker.schedule(
                                    context = context,
                                    interval = newInterval,
                                    replaceExisting = true,
                                )
                                if (
                                    newInterval != SchedulePreferences.UploadDelayInterval.CUSTOM &&
                                    newInterval != SchedulePreferences.UploadDelayInterval.NEVER
                                ) {
                                    ScheduleRefreshWorker.syncNow(context)
                                }
                            }
                            true
                        },
                    ),
                    Preference.PreferenceItem.EditTextPreference(
                        pref = customUploadDelayPref,
                        title = "Custom delay (minutes)",
                        subtitle = "Used when Refresh interval is Custom (currently ${
                            SchedulePreferences.parseCustomDelayMinutes(customUploadDelay)
                        } min). Negative values mean early.",
                        enabled = uploadDelayEnabled &&
                            uploadDelayInterval == SchedulePreferences.UploadDelayInterval.CUSTOM,
                        onValueChanged = { raw ->
                            raw.trim().toLongOrNull()?.let { minutes -> minutes in -24 * 60..24 * 60 } ?: false
                        },
                    ),
                    Preference.PreferenceItem.TextPreference(
                        title = "Sync upload times now",
                        subtitle = "Check favorite/pinned sources immediately to learn upload delays",
                        enabled = uploadDelayEnabled &&
                            uploadDelayInterval != SchedulePreferences.UploadDelayInterval.CUSTOM,
                        onClick = {
                            if (effectiveTrackedSources.isEmpty()) {
                                context.toast("Select a favorite source or pin a source in Browse first")
                            } else {
                                ScheduleRefreshWorker.syncNow(context)
                                context.toast("Syncing source upload times…")
                            }
                        },
                    ),
                    Preference.PreferenceItem.TextPreference(
                        title = "Reset learned delays",
                        subtitle = if (learnedDelays.isEmpty()) {
                            "No learned delays stored yet"
                        } else {
                            "Clear ${learnedDelays.size} learned source delay(s)"
                        },
                        enabled = learnedDelays.isNotEmpty(),
                        onClick = {
                            uploadDelayTracker.clearAllDelays()
                            schedulePreferences.sourceFeedSyncStatus().set("Learned delays cleared")
                            runCatching { ScheduleNotifications.rearmAll(context) }
                            context.toast("Cleared learned upload delays")
                        },
                    ),
                    Preference.PreferenceItem.InfoPreference(
                        title = currentSyncSummary(
                            enabled = uploadDelayEnabled,
                            interval = uploadDelayInterval,
                            customDelay = SchedulePreferences.parseCustomDelayMinutes(customUploadDelay),
                            trackedSources = effectiveTrackedSources,
                            usingPinnedFallback = favoriteSourceIds.isEmpty() && pinnedSourceIds.isNotEmpty(),
                            status = syncStatus,
                            lastSync = lastSync,
                            learnedDelays = learnedDelays,
                            sourceNames = installedSourceOptions,
                        ),
                    ),
                ),
            ),
            Preference.PreferenceGroup(
                title = "Notifications",
                preferenceItems = persistentListOf(
                    Preference.PreferenceItem.InfoPreference(
                        title = if (exactAlarmsAllowed) {
                            "Exact alarm permission is granted — episode alerts fire at the exact air time, even in the background."
                        } else {
                            "Exact alarm permission is not granted. On Android 13+, episode alerts may fire late without it."
                        },
                    ),
                    Preference.PreferenceItem.TextPreference(
                        title = "Grant exact alarm permission",
                        subtitle = if (exactAlarmsAllowed) "Already granted" else "Required for reliable on-time episode alerts",
                        onClick = { ScheduleNotifications.requestExactAlarmPermission(context) },
                    ),
                ),
            ),
            Preference.PreferenceGroup(
                title = stringResource(MR.strings.pref_schedule_display_group),
                preferenceItems = persistentListOf(
                    Preference.PreferenceItem.ListPreference(
                        pref = schedulePreferences.titleLanguage(),
                        title = "Preferred title language",
                        subtitle = "Language used to display anime titles in the schedule",
                        entries = titleLanguageOptions,
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        pref = schedulePreferences.showAdultContent(),
                        title = "Show 18+ anime",
                        subtitle = "Include adult-only anime in the airing schedule",
                    ),
                ),
            ),
            Preference.PreferenceGroup(
                title = stringResource(MR.strings.pref_schedule_about_title),
                preferenceItems = persistentListOf(
                    Preference.PreferenceItem.InfoPreference(
                        title = "Schedule uses your primary source with automatic fallback. Favorite sources scope schedule searches, " +
                            "In-Library filtering, and upload-delay tracking (falling back to Browse pinned sources if none are selected).",
                    ),
                ),
            ),
        )
    }

    private fun autoRefreshSummary(
        enabled: Boolean,
        frequencyLabel: String,
        lastRefresh: Long,
    ): String {
        val lastText = formatTimestamp(lastRefresh)
        return if (enabled) {
            "Status: Active ($frequencyLabel) • Last refreshed: $lastText"
        } else {
            "Status: Off • Last refreshed: $lastText"
        }
    }

    private fun currentSyncSummary(
        enabled: Boolean,
        interval: SchedulePreferences.UploadDelayInterval,
        customDelay: Long,
        trackedSources: Set<String>,
        usingPinnedFallback: Boolean,
        status: String,
        lastSync: Long,
        learnedDelays: Map<String, Long>,
        sourceNames: Map<String, String>,
    ): String {
        if (!enabled) {
            return "Upload delay tracking is off. Enable Auto-sync to adjust air times to match your sources."
        }
        if (interval == SchedulePreferences.UploadDelayInterval.CUSTOM) {
            val sign = if (customDelay >= 0) "+" else ""
            return "Custom delay active: applying ${sign}${customDelay}m to all schedule air times and alerts."
        }
        if (trackedSources.isEmpty()) {
            return "Waiting for sources: select Favorite sources above or pin sources in Browse."
        }
        val sourceMode = if (usingPinnedFallback) {
            "using ${trackedSources.size} Browse pinned source(s)"
        } else {
            "tracking ${trackedSources.size} favorite source(s)"
        }
        val lastSyncText = formatTimestamp(lastSync)
        val perSourceText = learnedDelays
            .filterKeys { it in trackedSources }
            .entries
            .take(4)
            .joinToString(", ") { (id, mins) ->
                val name = sourceNames[id]?.substringBefore(" (") ?: "Source #$id"
                val sign = if (mins >= 0) "+" else ""
                "$name: ${sign}${mins}m"
            }
            .ifBlank { "no delay learned yet" }
        val statusText = status.ifBlank { "scheduled — tap \"Sync upload times now\" to run immediately" }
        return "Live monitor ($sourceMode): $statusText. Last sync: $lastSyncText. Learned: $perSourceText."
    }

    private fun formatTimestamp(epochMillis: Long): String {
        if (epochMillis <= 0L) return "never"
        return Instant.ofEpochMilli(epochMillis)
            .atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ofPattern("MMM d, HH:mm"))
    }
}

package eu.kanade.presentation.more.settings.screen

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.presentation.more.settings.widget.SchedulePosterSizePreferenceWidget
import eu.kanade.tachiyomi.data.coil.PosterResampleExecutor
import eu.kanade.tachiyomi.util.system.DeviceUtil
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import mihon.feature.airingschedule.AiringScheduleRepository
import mihon.feature.airingschedule.ScheduleDataRefreshWorker
import coil3.imageLoader
import mihon.feature.airingschedule.SchedulePosterCacheManager
import mihon.feature.airingschedule.SchedulePreferences
import mihon.feature.airingschedule.notification.ScheduleDirectBootStore
import mihon.feature.airingschedule.notification.ScheduleNotifications
import tachiyomi.domain.library.model.PosterResolutionPreset
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters

object SettingsScheduleScreen : SearchableSettings {

    @ReadOnlyComposable
    @Composable
    override fun getTitleRes() = MR.strings.pref_category_schedule

    @Composable
    override fun getPreferences(): List<Preference> {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        val schedulePreferences = remember { Injekt.get<SchedulePreferences>() }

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

        val primarySourcePref = schedulePreferences.primarySource()
        val primarySource by primarySourcePref.changes().collectAsState(
            initial = primarySourcePref.get(),
        )
        val lastActiveSourcePref = schedulePreferences.lastActiveScheduleSource()
        val lastActiveSource by lastActiveSourcePref.changes().collectAsState(
            initial = lastActiveSourcePref.get(),
        )
        val lastSourceStatusPref = schedulePreferences.lastScheduleSourceStatus()
        val lastSourceStatus by lastSourceStatusPref.changes().collectAsState(
            initial = lastSourceStatusPref.get(),
        )
        val lastSourceCheckedAtPref = schedulePreferences.lastScheduleSourceCheckedAt()
        val lastSourceCheckedAt by lastSourceCheckedAtPref.changes().collectAsState(
            initial = lastSourceCheckedAtPref.get(),
        )

        val customUploadDelayPref = schedulePreferences.customUploadDelayMinutes()
        val customUploadDelay by customUploadDelayPref.changes().collectAsState(
            initial = customUploadDelayPref.get(),
        )
        val lastObservedDelay = remember { mutableStateOf(customUploadDelay) }
        androidx.compose.runtime.LaunchedEffect(customUploadDelay) {
            if (lastObservedDelay.value != customUploadDelay) {
                lastObservedDelay.value = customUploadDelay
                val updatedCount = withContext(Dispatchers.IO) {
                    ScheduleNotifications.rearmAll(context)
                }
                if (updatedCount > 0) {
                    context.toast("Updated $updatedCount schedule alarm(s) with new delay")
                }
            }
        }

        val powerManager = remember(context) {
            context.getSystemService(android.os.PowerManager::class.java)
        }
        var exactAlarmsAllowed by remember {
            mutableStateOf(ScheduleNotifications.canScheduleExactAlarms(context))
        }
        var ignoringBatteryOpt by remember {
            mutableStateOf(powerManager?.isIgnoringBatteryOptimizations(context.packageName) == true)
        }
        var isTestingSource by remember { mutableStateOf(false) }
        var showTroubleshootDialog by remember { mutableStateOf(false) }
        val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
        androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
            val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
                if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                    exactAlarmsAllowed = ScheduleNotifications.canScheduleExactAlarms(context)
                    ignoringBatteryOpt = powerManager?.isIgnoringBatteryOptimizations(context.packageName) == true
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }

        // Ensure periodic background auto-refresh stays registered without resetting its timer.
        LaunchedEffect(Unit) {
            exactAlarmsAllowed = ScheduleNotifications.canScheduleExactAlarms(context)
            ignoringBatteryOpt = powerManager?.isIgnoringBatteryOptimizations(context.packageName) == true
            ScheduleDataRefreshWorker.ensureScheduled(context)
            withContext(Dispatchers.IO) {
                runCatching { ScheduleNotifications.syncDirectBootMirror(context) }
            }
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

        val autoRefreshFrequencyOptions = mapOf(
            SchedulePreferences.AutoRefreshFrequency.EVERY_1_DAY to "Every 1 day",
            SchedulePreferences.AutoRefreshFrequency.EVERY_2_DAYS to "Every 2 days",
            SchedulePreferences.AutoRefreshFrequency.EVERY_3_DAYS to "Every 3 days",
            SchedulePreferences.AutoRefreshFrequency.EVERY_4_DAYS to "Every 4 days",
            SchedulePreferences.AutoRefreshFrequency.EVERY_5_DAYS to "Every 5 days",
            SchedulePreferences.AutoRefreshFrequency.EVERY_6_DAYS to "Every 6 days",
            SchedulePreferences.AutoRefreshFrequency.EVERY_7_DAYS to "Every 7 days",
        ).toImmutableMap()

        val parsedDelayMinutes = SchedulePreferences.parseCustomDelayMinutes(customUploadDelay)
        val customDelaySubtitle = if (parsedDelayMinutes == 0L) {
            "Currently: Official air time (0 min). Enter positive minutes for later uploads or negative for earlier."
        } else {
            val sign = if (parsedDelayMinutes > 0) "+" else ""
            "Currently: ${sign}${parsedDelayMinutes} min • Shifts schedule times, countdowns, and episode alerts."
        }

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
                        subtitle = "%s • How often to refresh the schedule in the background",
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
                    Preference.PreferenceItem.SwitchPreference(
                        pref = schedulePreferences.preloadNextWeekSchedule(),
                        title = "Preload next week's schedule",
                        subtitle = "Fetch next week's 7-day airing schedule and posters in advance",
                        onValueChanged = { enabled ->
                            if (enabled) {
                                ScheduleDataRefreshWorker.preloadNextWeekNow(context)
                            } else {
                                scope.launch(Dispatchers.IO) {
                                    ScheduleDataRefreshWorker.clearNextWeekCache(context, context.imageLoader)
                                }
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
                        pref = primarySourcePref,
                        title = "Primary schedule source",
                        subtitle = "%s • The other service acts as an automatic fallback",
                        entries = primarySourceOptions,
                        onValueChanged = { newSource ->
                            schedulePreferences.lastActiveScheduleSource().set(newSource.name)
                            schedulePreferences.lastScheduleSourceStatus().set("Switched — refreshing…")
                            scope.launch(Dispatchers.IO) {
                                // Per-source caches stay isolated on disk (AniList vs LiveChart never overwrite each other).
                                SchedulePosterCacheManager.shared(context).invalidateForSourceChange(
                                    newSource = newSource,
                                    imageLoader = context.imageLoader,
                                )
                                ScheduleDirectBootStore.syncPreferences(
                                    context = context,
                                    delayMinutes = schedulePreferences.customUploadDelayMinutes().get().trim().toLongOrNull() ?: 0L,
                                    primarySource = newSource.name,
                                    titleLanguage = schedulePreferences.titleLanguage().get().name,
                                )
                                ScheduleDataRefreshWorker.refreshNow(context)
                            }
                            true
                        },
                    ),
                    Preference.PreferenceItem.TextPreference(
                        title = if (isTestingSource) "Checking primary source…" else "Test primary schedule source",
                        subtitle = "Verify whether ${SchedulePreferences.sourceLabel(primarySource)} is reachable right now",
                        enabled = !isTestingSource,
                        onClick = {
                            isTestingSource = true
                            scope.launch {
                                val zone = ZoneId.systemDefault()
                                val weekStart = ZonedDateTime.now(zone)
                                    .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                                    .toLocalDate()
                                    .atStartOfDay(zone)
                                val weekEnd = weekStart.plusDays(7)
                                val probe = AiringScheduleRepository().testSource(
                                    source = primarySource,
                                    rangeStart = weekStart.toEpochSecond(),
                                    rangeEnd = weekEnd.toEpochSecond(),
                                )
                                val label = SchedulePreferences.sourceLabel(primarySource)
                                probe.onSuccess { count ->
                                    schedulePreferences.lastActiveScheduleSource().set(primarySource.name)
                                    schedulePreferences.lastScheduleSourceWorking().set(true)
                                    schedulePreferences.lastScheduleSourceCheckedAt().set(System.currentTimeMillis())
                                    schedulePreferences.lastScheduleSourceStatus()
                                        .set("Working ($count episodes loaded)")
                                    context.toast("$label is working ($count episodes)")
                                }.onFailure { err ->
                                    schedulePreferences.recordFetchFailure(primarySource, err.message)
                                    context.toast("$label failed: ${err.message ?: "Unavailable"}")
                                }
                                isTestingSource = false
                            }
                        },
                    ),
                    Preference.PreferenceItem.InfoPreference(
                        title = primarySourceSummary(
                            selectedPrimary = primarySource,
                            lastActiveSourceName = lastActiveSource,
                            status = lastSourceStatus,
                            checkedAt = lastSourceCheckedAt,
                        ),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        pref = schedulePreferences.showOnlyLibrary(),
                        title = "In Library only",
                        subtitle = "Only show scheduled anime that are already added to your library",
                    ),
                ),
            ),
            Preference.PreferenceGroup(
                title = stringResource(MR.strings.pref_schedule_upload_delay_group),
                preferenceItems = persistentListOf(
                    Preference.PreferenceItem.EditTextPreference(
                        pref = customUploadDelayPref,
                        title = "Custom delay (minutes)",
                        subtitle = customDelaySubtitle,
                        onValueChanged = { raw ->
                            raw.trim().toLongOrNull()?.let { minutes -> minutes in -24 * 60..24 * 60 } ?: false
                        },
                    ),
                ),
            ),
            Preference.PreferenceGroup(
                title = "Notifications",
                preferenceItems = persistentListOf(
                    Preference.PreferenceItem.InfoPreference(
                        title = when {
                            android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S ->
                                "Exact alarms are granted automatically on this Android version."
                            exactAlarmsAllowed ->
                                "Exact alarm permission is granted — episode alerts will fire on time, even in the background."
                            else ->
                                "Exact alarm permission is not granted. On Android 12+, episode alerts may be delayed without it."
                        },
                    ),
                    Preference.PreferenceItem.TextPreference(
                        title = "Grant exact alarm permission",
                        subtitle = when {
                            android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S -> "Granted automatically"
                            exactAlarmsAllowed -> "Already granted — tap to manage in system settings"
                            else -> "Required for reliable on-time episode alerts"
                        },
                        enabled = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S,
                        onClick = { ScheduleNotifications.requestExactAlarmPermission(context) },
                    ),
                    Preference.PreferenceItem.TextPreference(
                        title = "Unrestricted battery usage",
                        subtitle = if (ignoringBatteryOpt) {
                            "Enabled — tap to open this app's battery settings"
                        } else {
                            "Tap to open this app's battery settings and allow unrestricted usage"
                        },
                        onClick = {
                            openAppBatterySettings(context)
                        },
                    ),
                    Preference.PreferenceItem.TextPreference(
                        title = "Troubleshoot",
                        subtitle = "Checklist if scheduled notifications are delayed, missed, or cleared",
                        onClick = {
                            showTroubleshootDialog = true
                        },
                    ),
                    Preference.PreferenceItem.CustomPreference(
                        title = "",
                        content = {
                            if (showTroubleshootDialog) {
                                ScheduleTroubleshootDialog(
                                    onDismiss = { showTroubleshootDialog = false },
                                    onOpenAppSettings = {
                                        showTroubleshootDialog = false
                                        openAppBatterySettings(context)
                                    },
                                )
                            }
                        },
                    ),
                ),
            ),
            Preference.PreferenceGroup(
                title = stringResource(MR.strings.pref_schedule_display_group),
                preferenceItems = persistentListOf(
                    Preference.PreferenceItem.ListPreference(
                        pref = schedulePreferences.titleLanguage(),
                        title = "Preferred title language",
                        subtitle = "%s",
                        entries = titleLanguageOptions,
                        onValueChanged = { newLang ->
                            ScheduleDirectBootStore.syncPreferences(
                                context = context,
                                delayMinutes = schedulePreferences.customUploadDelayMinutes().get().trim().toLongOrNull() ?: 0L,
                                primarySource = schedulePreferences.primarySource().get().name,
                                titleLanguage = newLang.name,
                            )
                            true
                        },
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        pref = schedulePreferences.showAdultContent(),
                        title = "Show 18+ anime",
                        subtitle = "Include adult-only (18+) anime in both weekly and monthly schedules",
                    ),
                    Preference.PreferenceItem.CustomPreference(
                        title = "Schedule poster size",
                        content = {
                            val cardScale by schedulePreferences.posterCardScalePercent().collectAsState()
                            SchedulePosterSizePreferenceWidget(
                                scalePercent = cardScale,
                                adaptiveResolutionEnabled = false,
                                resolutionPreset = PosterResolutionPreset.AUTO,
                                onScaleChange = { updated ->
                                    val clamped = SchedulePreferences.clampPosterCardScalePercent(updated)
                                    schedulePreferences.posterCardScalePercent().set(clamped)
                                    scope.launch(Dispatchers.IO) {
                                        reconcileAdaptivePosterCache(
                                            context = context,
                                            schedulePreferences = schedulePreferences,
                                            adaptiveEnabled = false,
                                            preset = PosterResolutionPreset.AUTO,
                                            cardScalePercent = clamped,
                                        )
                                    }
                                },
                            )
                        },
                    ),
                ),
            ),
            Preference.PreferenceGroup(
                title = stringResource(MR.strings.pref_schedule_about_title),
                preferenceItems = persistentListOf(
                    Preference.PreferenceItem.InfoPreference(
                        title = "Displays anime airing times from your selected schedule source with automatic fallback. " +
                            "Tap any episode to open it or search your installed sources.",
                    ),
                ),
            ),
        )
    }

    private fun openAppBatterySettings(context: android.content.Context) {
        val pkgUri = android.net.Uri.parse("package:${context.packageName}")
        val candidates = listOf(
            android.content.Intent("android.settings.APP_BATTERY_USAGE").apply {
                data = pkgUri
            },
            android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = pkgUri
            },
            android.content.Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            android.content.Intent(android.provider.Settings.ACTION_SETTINGS),
        )
        val pm = context.packageManager
        val launched = candidates.any { intent ->
            val resolvable = runCatching {
                pm.queryIntentActivities(intent, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY).isNotEmpty()
            }.getOrDefault(false)
            if (!resolvable) return@any false
            runCatching {
                intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                true
            }.getOrDefault(false)
        }
        if (!launched) {
            context.toast("Open system Settings → Apps → Hikaru → Battery")
        }
    }

    @Composable
    private fun ScheduleTroubleshootDialog(
        onDismiss: () -> Unit,
        onOpenAppSettings: () -> Unit,
    ) {
        val tips = remember {
            listOf(
                "Don't force stop the app" to "Force stopping cancels scheduled alarms and pauses automatic recovery until you open the app again.",
                "Turn on Autostart / background launch" to "If your system includes an Autostart or background-launch toggle, keep it enabled so alarms are restored automatically after a restart.",
                "Allow Unrestricted battery usage" to "Open this app's battery settings and choose Unrestricted or Not optimized so overnight sleep mode doesn't pause scheduled alerts.",
                "Check for extra OS restrictions" to "Some devices add another layer of background, deep-sleep, or app-standby limits. Make sure this app isn't paused, restricted, or put to sleep.",
                "Keep Exact alarm permission allowed" to "Without exact alarm permission, notifications may be delayed instead of firing at the scheduled time.",
                "Check notifications and Do Not Disturb" to "Confirm app notifications and the Airing Schedule channel are enabled, and allow reminders through Do Not Disturb if needed.",
                "Avoid clearing app data" to "Clearing app data removes saved alarm subscriptions and reboot recovery backups.",
            )
        }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = onDismiss,
            title = {
                androidx.compose.material3.Text(text = "Schedule troubleshooting")
            },
            text = {
                androidx.compose.foundation.layout.Column(
                    modifier = androidx.compose.ui.Modifier.verticalScroll(
                        androidx.compose.foundation.rememberScrollState(),
                    ),
                    verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(12.dp),
                ) {
                    tips.forEach { (heading, detail) ->
                        androidx.compose.foundation.layout.Column(
                            verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(2.dp),
                        ) {
                            androidx.compose.material3.Text(
                                text = heading,
                                style = androidx.compose.material3.MaterialTheme.typography.titleSmall,
                                color = androidx.compose.material3.MaterialTheme.colorScheme.onSurface,
                            )
                            androidx.compose.material3.Text(
                                text = detail,
                                style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                                color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = onOpenAppSettings) {
                    androidx.compose.material3.Text("Open app settings")
                }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = onDismiss) {
                    androidx.compose.material3.Text("Close")
                }
            },
        )
    }

    private fun autoRefreshSummary(
        enabled: Boolean,
        frequencyLabel: String,
        lastRefresh: Long,
    ): String {
        val lastText = formatTimestamp(lastRefresh)
        return if (enabled) {
            "Auto-refresh: Active ($frequencyLabel) • Last refreshed: $lastText"
        } else {
            "Auto-refresh: Off • Last refreshed: $lastText"
        }
    }

    private fun primarySourceSummary(
        selectedPrimary: SchedulePreferences.ScheduleSource,
        lastActiveSourceName: String,
        status: String,
        checkedAt: Long,
    ): String {
        val activeSource = runCatching {
            SchedulePreferences.ScheduleSource.valueOf(lastActiveSourceName)
        }.getOrDefault(selectedPrimary)
        val activeLabel = SchedulePreferences.sourceLabel(activeSource)
        val statusText = status.ifBlank { "Not checked yet — tap Test primary schedule source" }
        val checkedText = if (checkedAt > 0L) " • Checked: ${formatTimestamp(checkedAt)}" else ""
        return "Active source: $activeLabel • $statusText$checkedText"
    }

    private fun formatTimestamp(epochMillis: Long): String {
        if (epochMillis <= 0L) return "never"
        return Instant.ofEpochMilli(epochMillis)
            .atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ofPattern("MMM d, HH:mm"))
    }

    private suspend fun reconcileAdaptivePosterCache(
        context: android.content.Context,
        schedulePreferences: SchedulePreferences,
        adaptiveEnabled: Boolean,
        preset: PosterResolutionPreset,
        cardScalePercent: Int,
    ) {
        val manager = SchedulePosterCacheManager.shared(context)
        val changed = manager.invalidateForAdaptiveChange(
            adaptiveEnabled = adaptiveEnabled,
            preset = preset,
            cardScalePercent = cardScalePercent,
            imageLoader = context.imageLoader,
        )
        if (!changed) return
        val cachedWeek = ScheduleDataRefreshWorker.readCache(context) ?: return
        if (cachedWeek.entries.isEmpty()) return
        val executor = PosterResampleExecutor.shared
            ?: PosterResampleExecutor(isLowResourceDevice = DeviceUtil.isLowRamDevice(context)).also {
                PosterResampleExecutor.shared = it
            }
        val networkHelper = Injekt.get<eu.kanade.tachiyomi.network.NetworkHelper>()
        manager.launchPreload(
            entries = cachedWeek.entries,
            weekStartEpoch = cachedWeek.weekStartEpoch,
            schedulePrefs = schedulePreferences,
            callFactory = networkHelper.client,
            executor = executor,
        )
    }
}

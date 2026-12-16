package mihon.feature.airingschedule

import android.app.Application
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import coil3.imageLoader
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.data.coil.PosterResampleExecutor
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.util.system.DeviceUtil
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import mihon.feature.airingschedule.components.BellNotifyState
import mihon.feature.airingschedule.match.ScheduleBindingRequest
import mihon.feature.airingschedule.components.SchedulePosterOptions
import mihon.feature.airingschedule.match.ScheduleLibraryMatch
import mihon.feature.airingschedule.match.ScheduleLibraryRef
import mihon.feature.airingschedule.match.ScheduleLibraryResolver
import mihon.feature.airingschedule.match.ScheduleManualMatchStore
import mihon.feature.airingschedule.match.ScheduleMatchKeys
import mihon.feature.airingschedule.notification.AiringAlertSyncWorker
import mihon.feature.airingschedule.notification.AniListNextEpisodeLookup
import mihon.feature.airingschedule.notification.ScheduleNotifications
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.domain.anime.interactor.GetAnime
import tachiyomi.domain.anime.interactor.GetLibraryAnime
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.injectLazy
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class AiringScheduleScreenModel(
    private val repository: AiringScheduleRepository = AiringScheduleRepository(),
    private val schedulePrefs: SchedulePreferences = Injekt.get(),
    private val sourcePreferences: SourcePreferences = Injekt.get(),
    private val application: Application = Injekt.get(),
    private val getLibraryAnime: GetLibraryAnime = Injekt.get(),
    private val getAnime: GetAnime = Injekt.get(),
    private val manualMatchStore: ScheduleManualMatchStore = ScheduleManualMatchStore(schedulePrefs),
) : StateScreenModel<AiringScheduleScreenModel.State>(State()) {

    private var allWeeklyEntries: List<AiringScheduleEntry> = emptyList()
    private var weeklyIncludesAdult: Boolean = false

    private var monthlyLoadJob: Job? = null
    private val networkHelper: NetworkHelper by injectLazy()
    private val posterCacheManager by lazy { SchedulePosterCacheManager.shared(application) }

    private var lastTitleLanguage = schedulePrefs.titleLanguage().get()
    private var lastPrimarySource = schedulePrefs.primarySource().get()
    private var lastObservedAutoRefresh = schedulePrefs.scheduleLastAutoRefresh().get()
    private var lastAdaptiveSignature = SchedulePosterCacheManager.buildAdaptiveSignature(
        adaptiveEnabled = schedulePrefs.adaptivePosterResolution().get(),
        preset = schedulePrefs.adaptivePosterResolutionPreset().get(),
        cardScalePercent = SchedulePreferences.clampPosterCardScalePercent(
            schedulePrefs.posterCardScalePercent().get(),
        ),
    )
    private var lastPreloadNextWeek = schedulePrefs.preloadNextWeekSchedule().get()
    private var activeWeekStartEpoch: Long = 0L

    @Volatile
    private var resolver: ScheduleLibraryResolver = ScheduleLibraryResolver.EMPTY

    init {
        loadSchedule()
        prewarmMonthlyCache()
        observePreferences()
        observeLibrary()
    }

    private fun currentPosterOptions(): SchedulePosterOptions = SchedulePosterOptions(
        adaptiveResolution = schedulePrefs.adaptivePosterResolution().get(),
        resolutionPreset = schedulePrefs.adaptivePosterResolutionPreset().get(),
        cardScalePercent = SchedulePreferences.clampPosterCardScalePercent(
            schedulePrefs.posterCardScalePercent().get(),
        ),
    )

    private fun currentMonthCacheKey(yearMonth: YearMonth): MonthCacheKey = MonthCacheKey(
        yearMonth = yearMonth,
        titleLanguage = schedulePrefs.titleLanguage().get(),
        primarySource = schedulePrefs.primarySource().get(),
    )

    private fun observeLibrary() {
        screenModelScope.launch {
            combine(
                getLibraryAnime.subscribe(),
                manualMatchStore.changes(),
                sourcePreferences.pinnedSources().changes(),
            ) { libraryAnime, manualIndex, pinned -> Triple(libraryAnime, manualIndex, pinned) }
                .collectLatest { (libraryAnime, manualIndex, pinned) ->
                    val newResolver = withIOContext {
                        val refs = libraryAnime.map { lib ->
                            ScheduleLibraryRef(
                                animeId = lib.anime.id,
                                sourceId = lib.anime.source,
                                url = lib.anime.url,
                                titles = listOf(lib.anime.title, lib.anime.ogTitle).distinct(),
                            )
                        }
                        val cachedMonthly = sharedMonthlyCache.values.flatMap { it.entries }
                        val combined = allWeeklyEntries + cachedMonthly
                        ScheduleLibraryResolver(
                            library = refs,
                            manualMatches = manualIndex,
                            pinnedSourceIds = pinned.mapNotNull { it.toLongOrNull() },
                        ).also { built ->
                            built.resolveAll(combined)
                        }
                    }
                    resolver = newResolver
                    applyWeeklyFilters()
                    applyMonthlyFilters()
                }
        }
    }

    private fun observePreferences() {
        screenModelScope.launch {
            combine(
                schedulePrefs.showOnlyLibrary().changes(),
                schedulePrefs.showAdultContent().changes(),
                schedulePrefs.titleLanguage().changes(),
                schedulePrefs.primarySource().changes(),
                schedulePrefs.customUploadDelayMinutes().changes(),
                schedulePrefs.viewMode().changes(),
                schedulePrefs.scheduleLastAutoRefresh().changes(),
                schedulePrefs.notifyOnceMediaIds().changes(),
                schedulePrefs.notifySeriesMediaIds().changes(),
                schedulePrefs.adaptivePosterResolution().changes(),
                schedulePrefs.adaptivePosterResolutionPreset().changes(),
                schedulePrefs.posterCardScalePercent().changes(),
                schedulePrefs.preloadNextWeekSchedule().changes(),
            ) { _ -> Unit }.collectLatest {
                withIOContext { runCatching { ScheduleNotifications.rearmAll(application) } }
                val titleLanguage = schedulePrefs.titleLanguage().get()
                val primarySource = schedulePrefs.primarySource().get()
                val showAdult = schedulePrefs.showAdultContent().get()
                val latestAutoRefresh = schedulePrefs.scheduleLastAutoRefresh().get()
                val currentMode = schedulePrefs.viewMode().get()
                val selectedMonth = mutableState.value.selectedYearMonth
                val adaptiveEnabled = schedulePrefs.adaptivePosterResolution().get()
                val adaptivePreset = schedulePrefs.adaptivePosterResolutionPreset().get()
                val cardScale = SchedulePreferences.clampPosterCardScalePercent(
                    schedulePrefs.posterCardScalePercent().get(),
                )
                val adaptiveSignature = SchedulePosterCacheManager.buildAdaptiveSignature(
                    adaptiveEnabled = adaptiveEnabled,
                    preset = adaptivePreset,
                    cardScalePercent = cardScale,
                )
                val preloadNextWeek = schedulePrefs.preloadNextWeekSchedule().get()

                val sourceChanged = primarySource != lastPrimarySource
                val sourceOrLangChanged = titleLanguage != lastTitleLanguage || sourceChanged
                val adaptiveChanged = adaptiveSignature != lastAdaptiveSignature

                if (adaptiveChanged) {
                    lastAdaptiveSignature = adaptiveSignature
                    posterCacheManager.invalidateForAdaptiveChange(
                        adaptiveEnabled = adaptiveEnabled,
                        preset = adaptivePreset,
                        cardScalePercent = cardScale,
                        imageLoader = application.imageLoader,
                    )
                }

                if (preloadNextWeek != lastPreloadNextWeek) {
                    lastPreloadNextWeek = preloadNextWeek
                    if (preloadNextWeek) {
                        ScheduleDataRefreshWorker.preloadNextWeekNow(application)
                    } else {
                        ScheduleDataRefreshWorker.clearNextWeekCache(application, application.imageLoader)
                    }
                }

                if (sourceOrLangChanged) {
                    lastTitleLanguage = titleLanguage
                    lastPrimarySource = primarySource
                    sharedMonthlyCache.clear()
                    if (sourceChanged) {
                        allWeeklyEntries = emptyList()
                        ScheduleDataRefreshWorker.clearAllScheduleDataCaches(application)
                        posterCacheManager.invalidateForSourceChange(
                            newSource = primarySource,
                            imageLoader = application.imageLoader,
                        )
                    }
                    loadSchedule(forceRefresh = true)
                    if (currentMode == SchedulePreferences.ViewMode.MONTHLY) {
                        loadMonthSchedule(selectedMonth, forceRefresh = true)
                    } else {
                        prewarmMonthlyCache()
                    }
                } else if (showAdult && !hasAdultSupportForCurrentView(selectedMonth)) {
                    if (!weeklyIncludesAdult) {
                        loadSchedule(forceRefresh = true)
                    }
                    val monthEntry = sharedMonthlyCache[currentMonthCacheKey(selectedMonth)]
                    if (monthEntry != null && !monthEntry.includesAdult) {
                        loadMonthSchedule(selectedMonth, forceRefresh = true)
                    } else {
                        applyMonthlyFilters(selectedMonth)
                    }
                } else if (latestAutoRefresh > lastObservedAutoRefresh) {
                    lastObservedAutoRefresh = latestAutoRefresh
                    reloadWeeklyFromDiskCache()
                    prewarmMonthlyCache()
                } else {
                    applyWeeklyFilters()
                    applyMonthlyFilters(selectedMonth)
                    if (adaptiveChanged && allWeeklyEntries.isNotEmpty() && activeWeekStartEpoch > 0L) {
                        posterCacheManager.launchPreload(
                            entries = allWeeklyEntries,
                            weekStartEpoch = activeWeekStartEpoch,
                            schedulePrefs = schedulePrefs,
                            callFactory = networkHelper.client,
                            executor = PosterResampleExecutor.shared
                                ?: PosterResampleExecutor(DeviceUtil.isLowRamDevice(application)),
                        )
                    }
                }
            }
        }
    }

    private fun hasAdultSupportForCurrentView(selectedMonth: YearMonth): Boolean {
        val monthEntry = sharedMonthlyCache[currentMonthCacheKey(selectedMonth)]
        val monthOk = monthEntry == null || monthEntry.includesAdult
        return weeklyIncludesAdult && monthOk
    }

    private fun prewarmMonthlyCache() {
        val selectedMonth = mutableState.value.selectedYearMonth
        val key = currentMonthCacheKey(selectedMonth)
        val includeAdult = schedulePrefs.showAdultContent().get()
        // Instant 0ms render if already in process memory.
        sharedMonthlyCache[key]?.takeIf { !includeAdult || it.includesAdult }?.let {
            applyMonthlyFilters(selectedMonth)
        }

        screenModelScope.launch {
            val requestedTitleLanguage = schedulePrefs.titleLanguage().get()
            val requestedPrimarySource = schedulePrefs.primarySource().get()
            val autoRefreshEnabled = schedulePrefs.scheduleAutoRefreshEnabled().get()
            val frequency = schedulePrefs.scheduleAutoRefreshFrequency().get()

            val monthsToPrewarm = listOf(
                selectedMonth,
                selectedMonth.minusMonths(1),
                selectedMonth.plusMonths(1),
            ).distinct()

            var selectedMonthCache: ScheduleMonthCacheData? = null
            for (month in monthsToPrewarm) {
                val monthKey = MonthCacheKey(month, requestedTitleLanguage, requestedPrimarySource)
                val disk = ScheduleDataRefreshWorker.readMonthCache(application, month)
                    ?.takeIf {
                        it.entries.isNotEmpty() &&
                            it.titleLanguage == requestedTitleLanguage.name &&
                            it.primarySource == requestedPrimarySource.name &&
                            (!includeAdult || it.includesAdult)
                    }
                if (disk != null) {
                    sharedMonthlyCache[monthKey] = MonthCacheEntry(
                        entries = disk.entries,
                        includesAdult = disk.includesAdult,
                        fetchedAt = disk.fetchedAt,
                    )
                    if (month == selectedMonth) {
                        selectedMonthCache = disk
                        applyMonthlyFilters(selectedMonth)
                    }
                }
            }

            val isFresh = selectedMonthCache != null && ScheduleDataRefreshWorker.isMonthCacheFresh(
                cacheData = selectedMonthCache,
                frequency = frequency,
                autoRefreshEnabled = autoRefreshEnabled,
            )
            if (!isFresh) {
                runCatching {
                    val result = repository.getMonthlySchedule(
                        yearMonth = selectedMonth,
                        includeAdult = includeAdult,
                        titleLanguage = requestedTitleLanguage,
                        primarySource = requestedPrimarySource,
                    )
                    if (result.entries.isNotEmpty()) {
                        val cachedIncludesAdult = includeAdult ||
                            result.activeSource == SchedulePreferences.ScheduleSource.ANILIST
                        ScheduleDataRefreshWorker.writeMonthCache(
                            context = application,
                            yearMonth = selectedMonth,
                            entries = result.entries,
                            titleLanguage = requestedTitleLanguage,
                            primarySource = requestedPrimarySource,
                            includesAdult = cachedIncludesAdult,
                        )
                        sharedMonthlyCache[key] = MonthCacheEntry(
                            entries = result.entries,
                            includesAdult = cachedIncludesAdult,
                            fetchedAt = System.currentTimeMillis(),
                        )
                        if (mutableState.value.selectedYearMonth == selectedMonth) {
                            applyMonthlyFilters(selectedMonth)
                        }
                    }
                }
            }
        }
    }

    private suspend fun reloadWeeklyFromDiskCache() {
        val requestedTitleLanguage = schedulePrefs.titleLanguage().get()
        val requestedPrimarySource = schedulePrefs.primarySource().get()
        val cache = ScheduleDataRefreshWorker.readCache(application)
            ?.takeIf {
                it.entries.isNotEmpty() &&
                    it.titleLanguage == requestedTitleLanguage.name &&
                    it.primarySource == requestedPrimarySource.name
            } ?: return

        val zone = ZoneId.systemDefault()
        val weekStart = Instant.ofEpochSecond(cache.weekStartEpoch).atZone(zone).toLocalDate()
        val visibleWeekEnd = weekStart.plusDays(6)
        activeWeekStartEpoch = cache.weekStartEpoch
        allWeeklyEntries = cache.entries
        weeklyIncludesAdult = cache.includesAdult
        applyWeeklyFilters(
            entries = allWeeklyEntries,
            weekStart = weekStart,
            weekEnd = visibleWeekEnd,
        )
        rescheduleSeriesAlarms()
        posterCacheManager.launchPreload(
            entries = allWeeklyEntries,
            weekStartEpoch = cache.weekStartEpoch,
            schedulePrefs = schedulePrefs,
            callFactory = networkHelper.client,
            executor = PosterResampleExecutor.shared
                ?: PosterResampleExecutor(DeviceUtil.isLowRamDevice(application)),
        )
    }

    fun refreshCurrentView() {
        if (mutableState.value.viewMode == SchedulePreferences.ViewMode.MONTHLY) {
            loadMonthSchedule(mutableState.value.selectedYearMonth, forceRefresh = true)
        } else {
            loadSchedule(forceRefresh = true)
        }
    }

    fun loadSchedule(forceRefresh: Boolean = false) {
        screenModelScope.launch {
            val zone = ZoneId.systemDefault()
            val now = ZonedDateTime.now(zone)
            val weekStart = now.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                .toLocalDate().atStartOfDay(zone)
            val weekEndExclusive = weekStart.plusDays(7)
            val visibleWeekEnd = weekEndExclusive.minusDays(1).toLocalDate()
            val currentWeekStart = weekStart.toEpochSecond()
            activeWeekStartEpoch = currentWeekStart
            val requestedTitleLanguage = schedulePrefs.titleLanguage().get()
            val requestedPrimarySource = schedulePrefs.primarySource().get()
            val includeAdult = schedulePrefs.showAdultContent().get()

            val adaptiveEnabled = schedulePrefs.adaptivePosterResolution().get()
            val adaptivePreset = schedulePrefs.adaptivePosterResolutionPreset().get()
            val cardScale = SchedulePreferences.clampPosterCardScalePercent(
                schedulePrefs.posterCardScalePercent().get(),
            )
            posterCacheManager.invalidateForAdaptiveChange(
                adaptiveEnabled = adaptiveEnabled,
                preset = adaptivePreset,
                cardScalePercent = cardScale,
                imageLoader = application.imageLoader,
            )

            val rawDiskCache = ScheduleDataRefreshWorker.readCache(application)
            if (rawDiskCache != null && rawDiskCache.primarySource != requestedPrimarySource.name) {
                ScheduleDataRefreshWorker.clearAllScheduleDataCaches(application)
                posterCacheManager.invalidateForSourceChange(
                    newSource = requestedPrimarySource,
                    imageLoader = application.imageLoader,
                )
            }

            var cache = ScheduleDataRefreshWorker.readCache(application)
                ?.takeIf {
                    it.titleLanguage == requestedTitleLanguage.name &&
                        it.primarySource == requestedPrimarySource.name &&
                        (!includeAdult || it.includesAdult)
                }

            if (cache == null || cache.weekStartEpoch < currentWeekStart) {
                val promoted = ScheduleDataRefreshWorker.promoteNextWeekCacheIfMatching(
                    context = application,
                    currentWeekStartEpoch = currentWeekStart,
                    titleLanguage = requestedTitleLanguage,
                    primarySource = requestedPrimarySource,
                    includeAdult = includeAdult,
                )
                if (promoted != null) {
                    cache = promoted
                }
            }

            val executor = PosterResampleExecutor.shared
                ?: PosterResampleExecutor(DeviceUtil.isLowRamDevice(application))
            val nextWeekCachedUrls = ScheduleDataRefreshWorker.readNextWeekCache(application)
                ?.takeIf { it.weekStartEpoch >= weekEndExclusive.toEpochSecond() }
                ?.entries
                ?.mapNotNull { it.coverImageUrl.takeIf(String::isNotBlank) }
                ?.toSet()
                .orEmpty()

            val cachedEntries = cache?.entries?.takeIf { it.isNotEmpty() }
            val isCacheForCurrentWeek = cache != null && cache.weekStartEpoch == currentWeekStart
            if (cachedEntries != null && isCacheForCurrentWeek && !forceRefresh) {
                allWeeklyEntries = cachedEntries
                weeklyIncludesAdult = cache.includesAdult
                applyWeeklyFilters(
                    entries = allWeeklyEntries,
                    weekStart = weekStart.toLocalDate(),
                    weekEnd = visibleWeekEnd,
                )
                val activeUrls = cachedEntries.mapNotNull { it.coverImageUrl.takeIf(String::isNotBlank) }.toSet()
                posterCacheManager.purgeEndedWeeks(
                    currentWeekStartEpoch = currentWeekStart,
                    activeWeekUrls = activeUrls,
                    nextWeekUrls = nextWeekCachedUrls,
                    imageLoader = application.imageLoader,
                )
                posterCacheManager.launchPreload(
                    entries = cachedEntries,
                    weekStartEpoch = currentWeekStart,
                    schedulePrefs = schedulePrefs,
                    callFactory = networkHelper.client,
                    executor = executor,
                )
                val isFresh = if (schedulePrefs.scheduleAutoRefreshEnabled().get()) {
                    ScheduleDataRefreshWorker.isCacheFresh(
                        cacheData = cache,
                        frequency = schedulePrefs.scheduleAutoRefreshFrequency().get(),
                    )
                } else {
                    (System.currentTimeMillis() - cache.fetchedAt) < TimeUnit.HOURS.toMillis(12)
                }
                if (isFresh) {
                    rescheduleSeriesAlarms()
                    if (schedulePrefs.preloadNextWeekSchedule().get() && nextWeekCachedUrls.isEmpty()) {
                        ScheduleDataRefreshWorker.preloadNextWeekNow(application)
                    }
                    return@launch
                }
            }

            if (allWeeklyEntries.isEmpty()) {
                mutableState.update { it.copy(isLoading = true, error = null) }
            }
            try {
                val result = repository.getScheduleWithStatus(
                    rangeStart = currentWeekStart,
                    rangeEnd = weekEndExclusive.toEpochSecond(),
                    includeAdult = includeAdult,
                    titleLanguage = requestedTitleLanguage,
                    primarySource = requestedPrimarySource,
                )
                schedulePrefs.recordFetchResult(result)
                val cachedIncludesAdult = includeAdult ||
                    result.activeSource == SchedulePreferences.ScheduleSource.ANILIST
                ScheduleDataRefreshWorker.writeCache(
                    context = application,
                    weekStartEpoch = currentWeekStart,
                    entries = result.entries,
                    titleLanguage = requestedTitleLanguage,
                    primarySource = requestedPrimarySource,
                    includesAdult = cachedIncludesAdult,
                )
                allWeeklyEntries = result.entries
                weeklyIncludesAdult = cachedIncludesAdult
                rescheduleSeriesAlarms()
                applyWeeklyFilters(
                    entries = allWeeklyEntries,
                    weekStart = weekStart.toLocalDate(),
                    weekEnd = visibleWeekEnd,
                )
                val activeUrls = result.entries.mapNotNull { it.coverImageUrl.takeIf(String::isNotBlank) }.toSet()
                posterCacheManager.purgeEndedWeeks(
                    currentWeekStartEpoch = currentWeekStart,
                    activeWeekUrls = activeUrls,
                    nextWeekUrls = nextWeekCachedUrls,
                    imageLoader = application.imageLoader,
                )
                posterCacheManager.launchPreload(
                    entries = result.entries,
                    weekStartEpoch = currentWeekStart,
                    schedulePrefs = schedulePrefs,
                    callFactory = networkHelper.client,
                    executor = executor,
                )
                if (schedulePrefs.preloadNextWeekSchedule().get()) {
                    val existingNext = ScheduleDataRefreshWorker.readNextWeekCache(application)
                    val nextWeekStart = weekEndExclusive.toEpochSecond()
                    val isNextMatching = existingNext != null &&
                        existingNext.weekStartEpoch == nextWeekStart &&
                        existingNext.primarySource == requestedPrimarySource.name
                    val isNextFresh = isNextMatching && ScheduleDataRefreshWorker.isCacheFresh(
                        existingNext,
                        schedulePrefs.scheduleAutoRefreshFrequency().get(),
                    )
                    val needsNextWeek = !isNextFresh
                    if (needsNextWeek) {
                        ScheduleDataRefreshWorker.preloadNextWeekNow(application)
                    }
                }
            } catch (e: Exception) {
                schedulePrefs.recordFetchFailure(requestedPrimarySource, e.message)
                if (allWeeklyEntries.isEmpty()) {
                    val fallback = cache?.takeIf { it.weekStartEpoch == currentWeekStart }
                        ?: cache?.takeIf { it.entries.isNotEmpty() }
                    if (fallback != null) {
                        allWeeklyEntries = fallback.entries
                        weeklyIncludesAdult = fallback.includesAdult
                        applyWeeklyFilters(
                            entries = allWeeklyEntries,
                            weekStart = weekStart.toLocalDate(),
                            weekEnd = visibleWeekEnd,
                        )
                    } else {
                        mutableState.update { it.copy(isLoading = false, error = e.message) }
                    }
                } else {
                    mutableState.update { it.copy(isLoading = false) }
                }
            }
        }
    }

    fun selectMonth(yearMonth: YearMonth) {
        mutableState.update { it.copy(selectedYearMonth = yearMonth, monthlyError = null) }
        val key = currentMonthCacheKey(yearMonth)
        val includeAdult = schedulePrefs.showAdultContent().get()
        if (sharedMonthlyCache[key]?.takeIf { !includeAdult || it.includesAdult } != null) {
            applyMonthlyFilters(yearMonth)
        }
        loadMonthSchedule(yearMonth, forceRefresh = false)
    }

    /**
     * Loads the full calendar month [yearMonth] independently of the 7-day weekly schedule,
     * serving in-memory and disk caches immediately so opening Monthly Calendar feels instant.
     */
    fun loadMonthSchedule(yearMonth: YearMonth, forceRefresh: Boolean = false) {
        val requestedTitleLanguage = schedulePrefs.titleLanguage().get()
        val requestedPrimarySource = schedulePrefs.primarySource().get()
        val includeAdult = schedulePrefs.showAdultContent().get()
        val key = MonthCacheKey(yearMonth, requestedTitleLanguage, requestedPrimarySource)
        val autoRefreshEnabled = schedulePrefs.scheduleAutoRefreshEnabled().get()
        val frequency = schedulePrefs.scheduleAutoRefreshFrequency().get()

        // 1. Instant synchronous in-memory hit before launching coroutines
        val memCache = sharedMonthlyCache[key]?.takeIf { !includeAdult || it.includesAdult }
        if (!forceRefresh && memCache != null) {
            applyMonthlyFilters(yearMonth)
            val memFresh = isCacheTimestampFresh(memCache.fetchedAt, frequency, autoRefreshEnabled)
            if (memFresh) {
                monthlyLoadJob?.cancel()
                return
            }
        }

        monthlyLoadJob?.cancel()
        monthlyLoadJob = screenModelScope.launch {
            // 2. Separate monthly disk cache (independent from weekly schedule_cache.json)
            val diskCache = ScheduleDataRefreshWorker.readMonthCache(application, yearMonth)
                ?.takeIf {
                    it.entries.isNotEmpty() &&
                        it.titleLanguage == requestedTitleLanguage.name &&
                        it.primarySource == requestedPrimarySource.name &&
                        (!includeAdult || it.includesAdult)
                }

            if (diskCache != null && !forceRefresh) {
                sharedMonthlyCache[key] = MonthCacheEntry(
                    entries = diskCache.entries,
                    includesAdult = diskCache.includesAdult,
                    fetchedAt = diskCache.fetchedAt,
                )
                applyMonthlyFilters(yearMonth)
                val isFresh = ScheduleDataRefreshWorker.isMonthCacheFresh(
                    cacheData = diskCache,
                    frequency = frequency,
                    autoRefreshEnabled = autoRefreshEnabled,
                )
                if (isFresh) return@launch
            }

            // Show cached entries immediately while stale-while-revalidate refreshes quietly
            val hasVisibleCache = sharedMonthlyCache[key] != null
            if (!hasVisibleCache) {
                mutableState.update {
                    it.copy(
                        selectedYearMonth = yearMonth,
                        monthlyEntries = emptyList(),
                        isMonthlyLoading = true,
                        monthlyError = null,
                    )
                }
            }

            try {
                val result = repository.getMonthlySchedule(
                    yearMonth = yearMonth,
                    includeAdult = includeAdult,
                    titleLanguage = requestedTitleLanguage,
                    primarySource = requestedPrimarySource,
                )
                schedulePrefs.recordFetchResult(result)
                val cachedIncludesAdult = includeAdult ||
                    result.activeSource == SchedulePreferences.ScheduleSource.ANILIST
                ScheduleDataRefreshWorker.writeMonthCache(
                    context = application,
                    yearMonth = yearMonth,
                    entries = result.entries,
                    titleLanguage = requestedTitleLanguage,
                    primarySource = requestedPrimarySource,
                    includesAdult = cachedIncludesAdult,
                )
                posterCacheManager.registerMonthEntries(result.entries)
                sharedMonthlyCache[key] = MonthCacheEntry(
                    entries = result.entries,
                    includesAdult = cachedIncludesAdult,
                    fetchedAt = System.currentTimeMillis(),
                )
                applyMonthlyFilters(yearMonth)
            } catch (e: Exception) {
                if (sharedMonthlyCache[key] == null) {
                    if (diskCache != null) {
                        sharedMonthlyCache[key] = MonthCacheEntry(
                            entries = diskCache.entries,
                            includesAdult = diskCache.includesAdult,
                            fetchedAt = diskCache.fetchedAt,
                        )
                        applyMonthlyFilters(yearMonth)
                    } else {
                        mutableState.update {
                            it.copy(
                                isMonthlyLoading = false,
                                monthlyError = e.message ?: "Failed to load monthly schedule",
                            )
                        }
                    }
                } else {
                    mutableState.update { it.copy(isMonthlyLoading = false) }
                }
            }
        }
    }

    private fun isCacheTimestampFresh(
        fetchedAtMillis: Long,
        frequency: SchedulePreferences.AutoRefreshFrequency,
        autoRefreshEnabled: Boolean,
    ): Boolean {
        val maxAgeMillis = if (autoRefreshEnabled) {
            val days = when (frequency) {
                SchedulePreferences.AutoRefreshFrequency.EVERY_1_DAY -> 1L
                SchedulePreferences.AutoRefreshFrequency.EVERY_2_DAYS -> 2L
                SchedulePreferences.AutoRefreshFrequency.EVERY_3_DAYS -> 3L
                SchedulePreferences.AutoRefreshFrequency.EVERY_4_DAYS -> 4L
                SchedulePreferences.AutoRefreshFrequency.EVERY_5_DAYS -> 5L
                SchedulePreferences.AutoRefreshFrequency.EVERY_6_DAYS -> 6L
                SchedulePreferences.AutoRefreshFrequency.EVERY_7_DAYS -> 7L
            }
            TimeUnit.DAYS.toMillis(days)
        } else {
            TimeUnit.HOURS.toMillis(12)
        }
        return (System.currentTimeMillis() - fetchedAtMillis) < maxAgeMillis
    }

    private fun isEntryInLibrary(
        entry: AiringScheduleEntry,
        resolver: ScheduleLibraryResolver,
    ): Boolean = resolver.resolve(entry)?.inLibrary == true

    private fun filterEntries(
        entries: List<AiringScheduleEntry>,
        showAdult: Boolean,
        onlyLibrary: Boolean,
        hideAired: Boolean,
        selectedFormats: Set<String>,
        customDelayMinutes: Long?,
        resolver: ScheduleLibraryResolver,
    ): List<AiringScheduleEntry> {
        val nowEpoch = System.currentTimeMillis() / 1000L
        return entries.filter { entry ->
            if (!showAdult && entry.isAdult) return@filter false
            if (hideAired) {
                val effectiveAirAt = customDelayMinutes?.let {
                    SchedulePreferences.adjustedAirTime(entry.airingAt, it)
                } ?: entry.airingAt
                if (effectiveAirAt <= nowEpoch) return@filter false
            }
            if (selectedFormats.isNotEmpty() && (entry.format == null || entry.format !in selectedFormats)) {
                return@filter false
            }
            if (onlyLibrary && !isEntryInLibrary(entry, resolver)) {
                return@filter false
            }
            true
        }
    }

    private fun groupByDelayAdjustedDay(
        entries: List<AiringScheduleEntry>,
        customDelayMinutes: Long?,
        zone: ZoneId,
    ): Map<DayOfWeek, List<AiringScheduleEntry>> = entries.groupBy { entry ->
        val airTime = customDelayMinutes?.let {
            SchedulePreferences.adjustedAirTime(entry.airingAt, it)
        } ?: entry.airingAt
        ZonedDateTime.ofInstant(Instant.ofEpochSecond(airTime), zone).dayOfWeek
    }

    private fun applyWeeklyFilters(
        entries: List<AiringScheduleEntry> = allWeeklyEntries,
        weekStart: LocalDate? = mutableState.value.weekStartDate,
        weekEnd: LocalDate? = mutableState.value.weekEndDate,
    ) {
        val onlyLibrary = schedulePrefs.showOnlyLibrary().get()
        val showAdult = schedulePrefs.showAdultContent().get()
        val titleLang = schedulePrefs.titleLanguage().get()
        val resolver = this.resolver
        val hideAired = mutableState.value.hideAired
        val selectedFormats = mutableState.value.selectedFormats
        val customDelayMinutes = schedulePrefs.effectiveCustomDelayMinutes()

        val filtered = filterEntries(
            entries = entries,
            showAdult = showAdult,
            onlyLibrary = onlyLibrary,
            hideAired = hideAired,
            selectedFormats = selectedFormats,
            customDelayMinutes = customDelayMinutes,
            resolver = resolver,
        )

        val grouped = groupByDelayAdjustedDay(
            entries = filtered,
            customDelayMinutes = customDelayMinutes,
            zone = ZoneId.systemDefault(),
        )

        val activeDelayLabel = customDelayMinutes?.let { mins ->
            val sign = if (mins > 0) "+" else ""
            "Delay ${sign}${mins}m"
        }

        val combinedMatches = resolver.resolveAll(filtered + mutableState.value.monthlyEntries)

        mutableState.update {
            it.copy(
                isLoading = false,
                scheduleByDay = grouped,
                allFilteredEntries = filtered,
                libraryMatches = combinedMatches,
                viewMode = schedulePrefs.viewMode().get(),
                weekStartDate = weekStart,
                weekEndDate = weekEnd,
                titleLanguage = titleLang,
                customDelayMinutes = customDelayMinutes,
                activeDelayLabel = activeDelayLabel,
                onlyLibrary = onlyLibrary,
                showAdult = showAdult,
                posterOptions = currentPosterOptions(),
                notifyOnceMediaIds = schedulePrefs.notifyOnceMediaIds().get(),
                notifySeriesMediaIds = schedulePrefs.notifySeriesMediaIds().get(),
            )
        }
    }

    private fun applyMonthlyFilters(
        yearMonth: YearMonth = mutableState.value.selectedYearMonth,
    ) {
        val raw = sharedMonthlyCache[currentMonthCacheKey(yearMonth)]?.entries.orEmpty()
        val onlyLibrary = schedulePrefs.showOnlyLibrary().get()
        val showAdult = schedulePrefs.showAdultContent().get()
        val hideAired = mutableState.value.hideAired
        val selectedFormats = mutableState.value.selectedFormats
        val customDelayMinutes = schedulePrefs.effectiveCustomDelayMinutes()
        val resolver = this.resolver

        val filtered = filterEntries(
            entries = raw,
            showAdult = showAdult,
            onlyLibrary = onlyLibrary,
            hideAired = hideAired,
            selectedFormats = selectedFormats,
            customDelayMinutes = customDelayMinutes,
            resolver = resolver,
        )

        val combinedMatches = resolver.resolveAll(mutableState.value.allFilteredEntries + filtered)

        mutableState.update {
            it.copy(
                selectedYearMonth = yearMonth,
                isMonthlyLoading = false,
                monthlyError = null,
                monthlyEntries = filtered,
                libraryMatches = combinedMatches,
                customDelayMinutes = customDelayMinutes,
                onlyLibrary = onlyLibrary,
                showAdult = showAdult,
                posterOptions = currentPosterOptions(),
                notifyOnceMediaIds = schedulePrefs.notifyOnceMediaIds().get(),
                notifySeriesMediaIds = schedulePrefs.notifySeriesMediaIds().get(),
            )
        }
    }

    fun setFilterOnlyLibrary(value: Boolean) {
        schedulePrefs.showOnlyLibrary().set(value)
    }

    fun setFilterHideAired(value: Boolean) {
        mutableState.update { it.copy(hideAired = value) }
        applyWeeklyFilters()
        applyMonthlyFilters()
    }

    fun setFilterShowAdult(value: Boolean) {
        schedulePrefs.showAdultContent().set(value)
    }

    fun toggleFilterFormat(format: String) {
        mutableState.update {
            val next = if (format in it.selectedFormats) {
                it.selectedFormats - format
            } else {
                it.selectedFormats + format
            }
            it.copy(selectedFormats = next)
        }
        applyWeeklyFilters()
        applyMonthlyFilters()
    }

    fun resetFilters() {
        schedulePrefs.showOnlyLibrary().set(false)
        schedulePrefs.showAdultContent().set(false)
        mutableState.update {
            it.copy(
                onlyLibrary = false,
                hideAired = false,
                showAdult = false,
                selectedFormats = emptySet(),
            )
        }
        applyWeeklyFilters()
        applyMonthlyFilters()
    }

    fun toggleNotifyOnce(entry: AiringScheduleEntry) {
        val mediaId = entry.mediaId
        val title = entry.displayTitle(schedulePrefs.titleLanguage().get())
        if (ScheduleNotifications.isOnce(mediaId) && !ScheduleNotifications.isSeries(mediaId)) {
            ScheduleNotifications.setOnce(mediaId, false)
            ScheduleNotifications.cancelAllForMedia(application, mediaId)
            application.toast("Alert cancelled for $title")
            applyWeeklyFilters()
            applyMonthlyFilters()
            return
        }
        val wasSeries = ScheduleNotifications.isSeries(mediaId)
        screenModelScope.launch {
            val target = resolveNextAlertTarget(entry)
            if (wasSeries) {
                ScheduleNotifications.setSeries(mediaId, false)
                if (ScheduleNotifications.seriesMediaIds().isEmpty()) {
                    AiringAlertSyncWorker.cancelAll(application)
                }
            }
            ScheduleNotifications.cancelAllForMedia(application, mediaId)
            if (target != null && ScheduleNotifications.ensureScheduled(application, target)) {
                ScheduleNotifications.setOnce(mediaId, true)
                application.toast(
                    if (wasSeries) {
                        "Stopped alerts for every episode. You'll still be notified for episode ${target.episode}"
                    } else {
                        "You'll be notified when episode ${target.episode} of $title airs"
                    },
                )
            } else {
                ScheduleNotifications.setOnce(mediaId, false)
                application.toast(
                    if (wasSeries) "Alerts turned off for $title" else "No upcoming episode of $title to notify about",
                )
            }
            applyWeeklyFilters()
            applyMonthlyFilters()
        }
    }

    fun toggleNotifySeries(entry: AiringScheduleEntry) {
        val mediaId = entry.mediaId
        val title = entry.displayTitle(schedulePrefs.titleLanguage().get())
        if (ScheduleNotifications.isSeries(mediaId)) {
            ScheduleNotifications.endSeries(application, mediaId)
            ScheduleNotifications.setOnce(mediaId, false)
            application.toast("Stopped alerts for every episode of $title")
            applyWeeklyFilters()
            applyMonthlyFilters()
            return
        }
        ScheduleNotifications.setOnce(mediaId, false)
        ScheduleNotifications.setSeries(mediaId, true)
        val delay = ScheduleNotifications.currentDelayMinutes()
        val combined = (allWeeklyEntries + sharedMonthlyCache.values.flatMap { it.entries })
            .distinctBy { it.scheduleId }
        combined
            .filter { it.mediaId == mediaId && ScheduleNotifications.isUpcoming(it, delay) }
            .forEach { ScheduleNotifications.ensureScheduled(application, it) }
        AiringAlertSyncWorker.ensurePeriodic(application)
        AiringAlertSyncWorker.enqueueNow(application)
        application.toast("You'll be notified for every new episode of $title until it finishes airing")
        applyWeeklyFilters()
        applyMonthlyFilters()
    }

    private suspend fun resolveNextAlertTarget(entry: AiringScheduleEntry): AiringScheduleEntry? {
        val delay = ScheduleNotifications.currentDelayMinutes()
        if (ScheduleNotifications.isUpcoming(entry, delay)) return entry
        val combined = allWeeklyEntries + sharedMonthlyCache.values.flatMap { it.entries }
        combined
            .filter { it.mediaId == entry.mediaId && ScheduleNotifications.isUpcoming(it, delay) }
            .minByOrNull { it.airingAt }
            ?.let { return it }
        if (entry.mediaId <= 0) return null
        return withIOContext {
            runCatching {
                AniListNextEpisodeLookup().fetch(listOf(entry.mediaId))[entry.mediaId]?.nextEpisode
            }.getOrNull()
        }?.takeIf { ScheduleNotifications.isUpcoming(it, delay) }
    }

    private fun rescheduleSeriesAlarms() {
        val seriesIds = ScheduleNotifications.seriesMediaIds()
        if (seriesIds.isEmpty()) return
        val delay = ScheduleNotifications.currentDelayMinutes()
        allWeeklyEntries
            .filter { it.mediaId in seriesIds && ScheduleNotifications.isUpcoming(it, delay) }
            .forEach { ScheduleNotifications.ensureScheduled(application, it) }
    }

    fun selectDay(day: DayOfWeek) {
        mutableState.update { it.copy(selectedDay = day) }
    }

    fun toggleViewMode() {
        val current = schedulePrefs.viewMode().get()
        val next = if (current == SchedulePreferences.ViewMode.WEEKLY) {
            SchedulePreferences.ViewMode.MONTHLY
        } else {
            SchedulePreferences.ViewMode.WEEKLY
        }
        setViewMode(next)
    }

    fun setViewMode(mode: SchedulePreferences.ViewMode) {
        schedulePrefs.viewMode().set(mode)
        mutableState.update { it.copy(viewMode = mode) }
        if (mode == SchedulePreferences.ViewMode.MONTHLY) {
            val selectedMonth = mutableState.value.selectedYearMonth
            val key = currentMonthCacheKey(selectedMonth)
            val includeAdult = schedulePrefs.showAdultContent().get()
            if (sharedMonthlyCache[key]?.takeIf { !includeAdult || it.includesAdult } != null) {
                applyMonthlyFilters(selectedMonth)
            }
            loadMonthSchedule(selectedMonth, forceRefresh = false)
        }
    }

    suspend fun resolveTap(entry: AiringScheduleEntry, displayTitle: String): ScheduleTapAction {
        val match = resolver.resolve(entry)
        if (match != null) {
            val manual = match.manual
            if (!match.isManual || match.inLibrary || manual == null) {
                return ScheduleTapAction.OpenAnime(match.animeId)
            }
            val local = withIOContext { runCatching { getAnime.await(manual.url, manual.sourceId) }.getOrNull() }
            if (local != null) {
                if (local.id != manual.animeId) {
                    withIOContext { manualMatchStore.updateAnimeId(manual, local.id) }
                }
                return ScheduleTapAction.OpenAnime(local.id)
            }
            return ScheduleTapAction.GlobalSearch(
                query = displayTitle,
                binding = ScheduleManualMatchStore.encodeRequest(bindingRequest(entry, displayTitle)),
            )
        }
        return ScheduleTapAction.GlobalSearch(
            query = displayTitle,
            binding = ScheduleManualMatchStore.encodeRequest(bindingRequest(entry, displayTitle)),
        )
    }

    fun repickAction(entry: AiringScheduleEntry, displayTitle: String): ScheduleTapAction.GlobalSearch =
        ScheduleTapAction.GlobalSearch(
            query = displayTitle,
            binding = ScheduleManualMatchStore.encodeRequest(bindingRequest(entry, displayTitle)),
        )

    private fun bindingRequest(entry: AiringScheduleEntry, displayTitle: String): ScheduleBindingRequest =
        ScheduleMatchKeys.bindingRequest(entry, displayTitle)

    sealed interface ScheduleTapAction {
        data class OpenAnime(val animeId: Long) : ScheduleTapAction
        data class GlobalSearch(val query: String, val binding: String) : ScheduleTapAction
    }

    data class State(
        val isLoading: Boolean = true,
        val scheduleByDay: Map<DayOfWeek, List<AiringScheduleEntry>> = emptyMap(),
        val allFilteredEntries: List<AiringScheduleEntry> = emptyList(),
        // Independent full-month calendar state
        val selectedYearMonth: YearMonth = YearMonth.now(),
        val monthlyEntries: List<AiringScheduleEntry> = emptyList(),
        val isMonthlyLoading: Boolean = false,
        val monthlyError: String? = null,
        val viewMode: SchedulePreferences.ViewMode = SchedulePreferences.ViewMode.WEEKLY,
        val selectedDay: DayOfWeek = ZonedDateTime.now().dayOfWeek,
        val weekStartDate: LocalDate? = null,
        val weekEndDate: LocalDate? = null,
        val error: String? = null,
        val titleLanguage: SchedulePreferences.TitleLanguage = SchedulePreferences.TitleLanguage.USER_PREFERRED,
        val customDelayMinutes: Long? = null,
        val activeDelayLabel: String? = null,
        val notifyOnceMediaIds: Set<String> = emptySet(),
        val notifySeriesMediaIds: Set<String> = emptySet(),
        val libraryMatches: Map<Int, ScheduleLibraryMatch> = emptyMap(),
        val onlyLibrary: Boolean = false,
        val hideAired: Boolean = false,
        val showAdult: Boolean = false,
        val posterOptions: SchedulePosterOptions = SchedulePosterOptions(),
        val selectedFormats: Set<String> = emptySet(),
    ) {
        val hasActiveFilters: Boolean
            get() = onlyLibrary || hideAired || showAdult || selectedFormats.isNotEmpty()
    }

    private data class MonthCacheKey(
        val yearMonth: YearMonth,
        val titleLanguage: SchedulePreferences.TitleLanguage,
        val primarySource: SchedulePreferences.ScheduleSource,
    )

    private data class MonthCacheEntry(
        val entries: List<AiringScheduleEntry>,
        val includesAdult: Boolean,
        val fetchedAt: Long,
    )

    companion object {
        private val sharedMonthlyCache = ConcurrentHashMap<MonthCacheKey, MonthCacheEntry>()
    }
}

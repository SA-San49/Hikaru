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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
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
import tachiyomi.domain.library.model.PosterResolutionPreset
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
    private var activeWeekStartEpoch: Long = 0L
    private var hasLoadedWeeklyData: Boolean = false
    @Volatile
    private var hasInitializedResolver: Boolean = false
    private var monthlyPrewarmStarted: Boolean = false

    private var monthlyLoadJob: Job? = null
    private val networkHelper: NetworkHelper by injectLazy()
    private val posterCacheManager by lazy { SchedulePosterCacheManager.shared(application) }

    private var lastTitleLanguage = schedulePrefs.titleLanguage().get()
    private var lastPrimarySource = schedulePrefs.primarySource().get()
    private var lastObservedAutoRefresh = schedulePrefs.scheduleLastAutoRefresh().get()
    private var lastPreloadNextWeek = schedulePrefs.preloadNextWeekSchedule().get()
    private var lastAdaptiveSignature = SchedulePosterCacheManager.buildAdaptiveSignature(
        adaptiveEnabled = false,
        preset = PosterResolutionPreset.AUTO,
        cardScalePercent = SchedulePreferences.clampPosterCardScalePercent(
            schedulePrefs.posterCardScalePercent().get(),
        ),
    )

    @Volatile
    private var resolver: ScheduleLibraryResolver = ScheduleLibraryResolver.EMPTY

    init {
        applyInMemoryWeeklyCacheIfValid()
        loadSchedule()
        observePreferences()
        observeLibrary()
    }

    private fun applyInMemoryWeeklyCacheIfValid() {
        val mem = sharedWeeklyCache ?: return
        val zone = ZoneId.systemDefault()
        val now = ZonedDateTime.now(zone)
        val weekStart = now.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            .toLocalDate().atStartOfDay(zone)
        val currentWeekStart = weekStart.toEpochSecond()
        val visibleWeekEnd = weekStart.plusDays(DAYS_OFFSET_WEEK_END).toLocalDate()
        val requestedTitleLanguage = schedulePrefs.titleLanguage().get()
        val requestedPrimarySource = schedulePrefs.primarySource().get()
        val includeAdult = schedulePrefs.showAdultContent().get()
        val matches = mem.weekStartEpoch == currentWeekStart &&
            mem.titleLanguage == requestedTitleLanguage &&
            mem.primarySource == requestedPrimarySource &&
            (!includeAdult || mem.includesAdult) &&
            mem.entries.isNotEmpty()
        if (matches) {
            activeWeekStartEpoch = currentWeekStart
            allWeeklyEntries = mem.entries
            weeklyIncludesAdult = mem.includesAdult
            hasLoadedWeeklyData = true
            applyWeeklyFilters(
                entries = allWeeklyEntries,
                weekStart = weekStart.toLocalDate(),
                weekEnd = visibleWeekEnd,
            )
        }
    }

    private fun scheduleMonthlyPrewarmOnce() {
        if (monthlyPrewarmStarted) return
        monthlyPrewarmStarted = true
        prewarmMonthlyCache()
    }

    private fun currentPosterOptions(): SchedulePosterOptions = SchedulePosterOptions(
        adaptiveResolution = false,
        resolutionPreset = PosterResolutionPreset.AUTO,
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
                    hasInitializedResolver = true
                    applyWeeklyFilters()
                    applyMonthlyFilters()
                }
        }
    }

    private fun observePreferences() {
        screenModelScope.launch {
            var isFirstEmission = true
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
                schedulePrefs.posterCardScalePercent().changes(),
                schedulePrefs.preloadNextWeekSchedule().changes(),
            ) { _ -> Unit }.collectLatest {
                if (isFirstEmission) {
                    isFirstEmission = false
                    return@collectLatest
                }
                withIOContext { runCatching { ScheduleNotifications.rearmAll(application) } }
                val titleLanguage = schedulePrefs.titleLanguage().get()
                val primarySource = schedulePrefs.primarySource().get()
                val showAdult = schedulePrefs.showAdultContent().get()
                val latestAutoRefresh = schedulePrefs.scheduleLastAutoRefresh().get()
                val currentMode = schedulePrefs.viewMode().get()
                val selectedMonth = mutableState.value.selectedYearMonth
                val preloadNextWeek = schedulePrefs.preloadNextWeekSchedule().get()
                val cardScale = SchedulePreferences.clampPosterCardScalePercent(
                    schedulePrefs.posterCardScalePercent().get(),
                )
                val adaptiveSignature = SchedulePosterCacheManager.buildAdaptiveSignature(
                    adaptiveEnabled = false,
                    preset = PosterResolutionPreset.AUTO,
                    cardScalePercent = cardScale,
                )
                val adaptiveChanged = adaptiveSignature != lastAdaptiveSignature
                if (adaptiveChanged) {
                    lastAdaptiveSignature = adaptiveSignature
                    withIOContext {
                        posterCacheManager.invalidateForAdaptiveChange(
                            adaptiveEnabled = false,
                            preset = PosterResolutionPreset.AUTO,
                            cardScalePercent = cardScale,
                            imageLoader = application.imageLoader,
                        )
                    }
                }
                val sourceChanged = primarySource != lastPrimarySource
                val sourceOrLangChanged = titleLanguage != lastTitleLanguage || sourceChanged
                if (preloadNextWeek != lastPreloadNextWeek) {
                    lastPreloadNextWeek = preloadNextWeek
                    if (preloadNextWeek) {
                        ScheduleDataRefreshWorker.preloadNextWeekNow(application)
                    } else {
                        withIOContext {
                            ScheduleDataRefreshWorker.clearNextWeekCache(application, application.imageLoader)
                        }
                    }
                } else if (sourceOrLangChanged && preloadNextWeek) {
                    ScheduleDataRefreshWorker.preloadNextWeekNow(application)
                }
                if (sourceOrLangChanged) {
                    lastTitleLanguage = titleLanguage
                    lastPrimarySource = primarySource
                    sharedWeeklyCache = null
                    sharedMonthlyCache.clear()
                    if (sourceChanged) {
                        allWeeklyEntries = emptyList()
                        hasLoadedWeeklyData = false
                        mutableState.update {
                            it.copy(
                                isLoading = true,
                                hasLoadedWeekly = false,
                                scheduleByDay = emptyMap(),
                                allFilteredEntries = emptyList(),
                                error = null,
                            )
                        }
                        // Per-source caches stay isolated on disk (AniList vs LiveChart never overwrite each other).
                        withIOContext {
                            posterCacheManager.invalidateForSourceChange(
                                newSource = primarySource,
                                imageLoader = application.imageLoader,
                            )
                        }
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
                                ?: PosterResampleExecutor(DeviceUtil.isLowRamDevice(application)).also {
                                    PosterResampleExecutor.shared = it
                                },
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
                val disk = ScheduleDataRefreshWorker.readMonthCache(application, month, requestedPrimarySource)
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
        val cache = ScheduleDataRefreshWorker.readCache(application, requestedPrimarySource)
            ?.takeIf {
                it.entries.isNotEmpty() &&
                    it.titleLanguage == requestedTitleLanguage.name &&
                    it.primarySource == requestedPrimarySource.name
            } ?: return
        val zone = ZoneId.systemDefault()
        val weekStart = Instant.ofEpochSecond(cache.weekStartEpoch).atZone(zone).toLocalDate()
        val visibleWeekEnd = weekStart.plusDays(DAYS_OFFSET_WEEK_END)
        activeWeekStartEpoch = cache.weekStartEpoch
        allWeeklyEntries = cache.entries
        weeklyIncludesAdult = cache.includesAdult
        hasLoadedWeeklyData = true
        sharedWeeklyCache = WeeklyCacheEntry(
            weekStartEpoch = cache.weekStartEpoch,
            entries = cache.entries,
            includesAdult = cache.includesAdult,
            fetchedAt = cache.fetchedAt,
            titleLanguage = requestedTitleLanguage,
            primarySource = requestedPrimarySource,
        )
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
                ?: PosterResampleExecutor(DeviceUtil.isLowRamDevice(application)).also {
                    PosterResampleExecutor.shared = it
                },
        )
    }

    fun refreshCurrentView() {
        if (mutableState.value.isManualRefreshing) return
        if (mutableState.value.viewMode == SchedulePreferences.ViewMode.MONTHLY) {
            loadMonthSchedule(mutableState.value.selectedYearMonth, forceRefresh = true)
        } else {
            loadSchedule(forceRefresh = true, notifyUser = true)
        }
    }

    fun loadSchedule(forceRefresh: Boolean = false, notifyUser: Boolean = false) {
        if (forceRefresh && mutableState.value.isManualRefreshing) return
        screenModelScope.launch {
            if (forceRefresh) {
                mutableState.update { it.copy(isManualRefreshing = true) }
            }
            val zone = ZoneId.systemDefault()
            val now = ZonedDateTime.now(zone)
            val weekStart = now.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                .toLocalDate().atStartOfDay(zone)
            val weekEndExclusive = weekStart.plusDays(DAYS_PER_WEEK)
            val visibleWeekEnd = weekEndExclusive.minusDays(1).toLocalDate()
            val currentWeekStart = weekStart.toEpochSecond()
            activeWeekStartEpoch = currentWeekStart
            val nextWeekStart = weekEndExclusive.toEpochSecond()
            val cardScale = SchedulePreferences.clampPosterCardScalePercent(
                schedulePrefs.posterCardScalePercent().get(),
            )
            val executor = PosterResampleExecutor.shared
                ?: PosterResampleExecutor(DeviceUtil.isLowRamDevice(application)).also {
                    PosterResampleExecutor.shared = it
                }
            withIOContext {
                posterCacheManager.invalidateForAdaptiveChange(
                    adaptiveEnabled = false,
                    preset = PosterResolutionPreset.AUTO,
                    cardScalePercent = cardScale,
                    imageLoader = application.imageLoader,
                )
            }
            val requestedTitleLanguage = schedulePrefs.titleLanguage().get()
            val requestedPrimarySource = schedulePrefs.primarySource().get()
            val includeAdult = schedulePrefs.showAdultContent().get()
            val autoRefreshEnabled = schedulePrefs.scheduleAutoRefreshEnabled().get()
            val autoRefreshFrequency = schedulePrefs.scheduleAutoRefreshFrequency().get()
            val preloadEnabled = schedulePrefs.preloadNextWeekSchedule().get()

            val memHit = if (!forceRefresh) {
                sharedWeeklyCache?.takeIf {
                    it.weekStartEpoch == currentWeekStart &&
                        it.titleLanguage == requestedTitleLanguage &&
                        it.primarySource == requestedPrimarySource &&
                        (!includeAdult || it.includesAdult) &&
                        it.entries.isNotEmpty()
                }
            } else {
                null
            }
            if (memHit != null) {
                val memFresh = isCacheTimestampFresh(memHit.fetchedAt, autoRefreshFrequency, autoRefreshEnabled)
                if (memFresh) {
                    scheduleMonthlyPrewarmOnce()
                    posterCacheManager.launchPreload(
                        entries = memHit.entries,
                        weekStartEpoch = currentWeekStart,
                        schedulePrefs = schedulePrefs,
                        callFactory = networkHelper.client,
                        executor = executor,
                    )
                    if (preloadEnabled) {
                        val existingNext = ScheduleDataRefreshWorker.readNextWeekCache(application, requestedPrimarySource)
                        val nextReady = ScheduleDataRefreshWorker.isNextWeekCacheReady(
                            cache = existingNext,
                            nextWeekStartEpoch = nextWeekStart,
                            titleLanguage = requestedTitleLanguage,
                            primarySource = requestedPrimarySource,
                            includeAdult = includeAdult,
                            frequency = autoRefreshFrequency,
                        )
                        if (!nextReady) {
                            ScheduleDataRefreshWorker.preloadNextWeekNow(application)
                        }
                    }
                    return@launch
                }
            }

            val rawDiskCache = ScheduleDataRefreshWorker.readCache(application, requestedPrimarySource)
            var cache = rawDiskCache?.takeIf {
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
            val nextWeekCache = if (preloadEnabled) {
                ScheduleDataRefreshWorker.readNextWeekCache(application, requestedPrimarySource)
            } else {
                null
            }
            val nextWeekCachedUrls = nextWeekCache
                ?.takeIf { it.weekStartEpoch >= nextWeekStart }
                ?.entries
                ?.mapNotNull { it.coverImageUrl.takeIf(String::isNotBlank) }
                ?.toSet()
                .orEmpty()
            val cachedEntries = cache?.entries?.takeIf { it.isNotEmpty() }
            val isCacheForCurrentWeek = cache != null && cache.weekStartEpoch == currentWeekStart
            if (cachedEntries != null && isCacheForCurrentWeek && !forceRefresh) {
                allWeeklyEntries = cachedEntries
                weeklyIncludesAdult = cache.includesAdult
                hasLoadedWeeklyData = true
                sharedWeeklyCache = WeeklyCacheEntry(
                    weekStartEpoch = currentWeekStart,
                    entries = cachedEntries,
                    includesAdult = cache.includesAdult,
                    fetchedAt = cache.fetchedAt,
                    titleLanguage = requestedTitleLanguage,
                    primarySource = requestedPrimarySource,
                )
                applyWeeklyFilters(
                    entries = allWeeklyEntries,
                    weekStart = weekStart.toLocalDate(),
                    weekEnd = visibleWeekEnd,
                )
                scheduleMonthlyPrewarmOnce()
                val activeUrls = cachedEntries.mapNotNull { it.coverImageUrl.takeIf(String::isNotBlank) }.toSet()
                screenModelScope.launch(Dispatchers.IO) {
                    posterCacheManager.purgeEndedWeeks(
                        currentWeekStartEpoch = currentWeekStart,
                        activeWeekUrls = activeUrls,
                        nextWeekUrls = nextWeekCachedUrls,
                        imageLoader = application.imageLoader,
                    )
                }
                posterCacheManager.launchPreload(
                    entries = cachedEntries,
                    weekStartEpoch = currentWeekStart,
                    schedulePrefs = schedulePrefs,
                    callFactory = networkHelper.client,
                    executor = executor,
                )
                val isFresh = if (autoRefreshEnabled) {
                    ScheduleDataRefreshWorker.isCacheFresh(
                        cacheData = cache,
                        frequency = autoRefreshFrequency,
                    )
                } else {
                    (System.currentTimeMillis() - cache.fetchedAt) < TimeUnit.HOURS.toMillis(DEFAULT_FRESH_HOURS)
                }
                if (isFresh) {
                    rescheduleSeriesAlarms()
                    if (preloadEnabled) {
                        val nextReady = ScheduleDataRefreshWorker.isNextWeekCacheReady(
                            cache = nextWeekCache,
                            nextWeekStartEpoch = nextWeekStart,
                            titleLanguage = requestedTitleLanguage,
                            primarySource = requestedPrimarySource,
                            includeAdult = includeAdult,
                            frequency = autoRefreshFrequency,
                        )
                        if (!nextReady) {
                            ScheduleDataRefreshWorker.preloadNextWeekNow(application)
                        }
                    }
                    return@launch
                }
            }

            if (allWeeklyEntries.isEmpty()) {
                hasLoadedWeeklyData = false
                mutableState.update { it.copy(isLoading = true, hasLoadedWeekly = false, error = null) }
            }
            try {
                val result = repository.getScheduleWithStatus(
                    rangeStart = currentWeekStart,
                    rangeEnd = nextWeekStart,
                    includeAdult = includeAdult,
                    titleLanguage = requestedTitleLanguage,
                    primarySource = requestedPrimarySource,
                )
                schedulePrefs.recordFetchResult(result)
                val cachedIncludesAdult = includeAdult ||
                    result.activeSource == SchedulePreferences.ScheduleSource.ANILIST
                allWeeklyEntries = result.entries
                weeklyIncludesAdult = cachedIncludesAdult
                hasLoadedWeeklyData = true
                sharedWeeklyCache = WeeklyCacheEntry(
                    weekStartEpoch = currentWeekStart,
                    entries = result.entries,
                    includesAdult = cachedIncludesAdult,
                    fetchedAt = result.fetchedAtMillis,
                    titleLanguage = requestedTitleLanguage,
                    primarySource = requestedPrimarySource,
                )
                applyWeeklyFilters(
                    entries = allWeeklyEntries,
                    weekStart = weekStart.toLocalDate(),
                    weekEnd = visibleWeekEnd,
                )
                rescheduleSeriesAlarms()
                scheduleMonthlyPrewarmOnce()
                if (forceRefresh) {
                    mutableState.update { it.copy(isManualRefreshing = false) }
                    if (notifyUser) {
                        application.toast("Schedule refreshed (${result.entries.size} episodes)")
                    }
                }
                screenModelScope.launch(Dispatchers.IO) {
                    ScheduleDataRefreshWorker.writeCache(
                        context = application,
                        weekStartEpoch = currentWeekStart,
                        entries = result.entries,
                        titleLanguage = requestedTitleLanguage,
                        primarySource = requestedPrimarySource,
                        includesAdult = cachedIncludesAdult,
                    )
                }
                val activeUrls = result.entries.mapNotNull { it.coverImageUrl.takeIf(String::isNotBlank) }.toSet()
                screenModelScope.launch(Dispatchers.IO) {
                    posterCacheManager.purgeEndedWeeks(
                        currentWeekStartEpoch = currentWeekStart,
                        activeWeekUrls = activeUrls,
                        nextWeekUrls = nextWeekCachedUrls,
                        imageLoader = application.imageLoader,
                    )
                }
                posterCacheManager.launchPreload(
                    entries = result.entries,
                    weekStartEpoch = currentWeekStart,
                    schedulePrefs = schedulePrefs,
                    callFactory = networkHelper.client,
                    executor = executor,
                )
                if (preloadEnabled) {
                    val nextReady = ScheduleDataRefreshWorker.isNextWeekCacheReady(
                        cache = nextWeekCache,
                        nextWeekStartEpoch = nextWeekStart,
                        titleLanguage = requestedTitleLanguage,
                        primarySource = requestedPrimarySource,
                        includeAdult = includeAdult,
                        frequency = autoRefreshFrequency,
                    )
                    if (!nextReady) {
                        ScheduleDataRefreshWorker.preloadNextWeekNow(application)
                    }
                }
            } catch (e: Exception) {
                schedulePrefs.recordFetchFailure(requestedPrimarySource, e.message)
                if (forceRefresh) {
                    mutableState.update { it.copy(isManualRefreshing = false) }
                    if (notifyUser) {
                        application.toast("Couldn't refresh schedule — showing saved data")
                    }
                }
                if (allWeeklyEntries.isEmpty()) {
                    val fallback = cache?.takeIf { it.weekStartEpoch == currentWeekStart }
                        ?: cache?.takeIf { it.entries.isNotEmpty() }
                    if (fallback != null) {
                        allWeeklyEntries = fallback.entries
                        weeklyIncludesAdult = fallback.includesAdult
                        hasLoadedWeeklyData = true
                        applyWeeklyFilters(
                            entries = allWeeklyEntries,
                            weekStart = weekStart.toLocalDate(),
                            weekEnd = visibleWeekEnd,
                        )
                    } else {
                        hasLoadedWeeklyData = true
                        mutableState.update {
                            it.copy(
                                isLoading = false,
                                hasLoadedWeekly = true,
                                error = e.message,
                            )
                        }
                    }
                } else {
                    hasLoadedWeeklyData = true
                    mutableState.update { it.copy(isLoading = false, hasLoadedWeekly = true) }
                }
                scheduleMonthlyPrewarmOnce()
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
            val diskCache = ScheduleDataRefreshWorker.readMonthCache(application, yearMonth, requestedPrimarySource)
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

        val waitingForLibrary = onlyLibrary && !hasInitializedResolver
        val weeklyReady = hasLoadedWeeklyData && !waitingForLibrary
        mutableState.update {
            it.copy(
                isLoading = !weeklyReady,
                hasLoadedWeekly = weeklyReady,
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
                notifyOnceMediaIds = ScheduleNotifications.effectiveOnceIds(filtered),
                notifySeriesMediaIds = ScheduleNotifications.effectiveSeriesIds(filtered),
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
                notifyOnceMediaIds = ScheduleNotifications.effectiveOnceIds(filtered),
                notifySeriesMediaIds = ScheduleNotifications.effectiveSeriesIds(filtered),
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
        val matchedOnce = ScheduleNotifications.matchesSubscribedOnce(entry)
        val matchedSeries = ScheduleNotifications.matchesSubscribedSeries(entry)
        if (matchedOnce && !matchedSeries) {
            ScheduleNotifications.cancelMatching(application, entry)
            application.toast("Alert cancelled for $title")
            applyWeeklyFilters()
            applyMonthlyFilters()
            return
        }
        val wasSeries = matchedSeries
        screenModelScope.launch {
            val mappedAniListId = if (entry.mediaId < 0) {
                LiveChartAniListIdMap.resolveAndPersist(
                    context = application,
                    liveChartId = -entry.mediaId,
                    titleCandidates = mihon.feature.airingschedule.util.ScheduleTitleMatcher.candidateTitlesFromEntry(entry),
                )
            } else {
                null
            }
            val canonicalEntry = if (mappedAniListId != null && mappedAniListId > 0) {
                entry.copy(mediaId = mappedAniListId)
            } else {
                entry
            }
            val target = resolveNextAlertTarget(canonicalEntry)
            if (wasSeries) {
                ScheduleNotifications.matchingSeriesIds(entry).forEach { id ->
                    ScheduleNotifications.setSeries(id, false)
                }
                if (ScheduleNotifications.seriesMediaIds().isEmpty()) {
                    AiringAlertSyncWorker.cancelAll(application)
                }
            }
            ScheduleNotifications.cancelMatching(application, entry)
            if (target != null && ScheduleNotifications.ensureScheduled(application, target)) {
                ScheduleNotifications.rememberMeta(entry)
                ScheduleNotifications.rememberMeta(target)
                ScheduleNotifications.setOnce(target.mediaId, true)
                application.toast(
                    buildString {
                        if (wasSeries) {
                            append("Stopped alerts for every episode. You'll still be notified for episode ${target.episode}")
                        } else {
                            append("You'll be notified when episode ${target.episode} of $title airs")
                        }
                        if (!ScheduleNotifications.canScheduleExactAlarms(application)) {
                            append(" (Enable Exact Alarms in Schedule settings for pinpoint timing)")
                        }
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
        val cachedAniListId = if (entry.mediaId < 0) LiveChartAniListIdMap.get(-entry.mediaId) else null
        val canonicalEntry = if (cachedAniListId != null && cachedAniListId > 0) {
            entry.copy(mediaId = cachedAniListId)
        } else {
            entry
        }
        val mediaId = canonicalEntry.mediaId
        val title = canonicalEntry.displayTitle(schedulePrefs.titleLanguage().get())
        if (ScheduleNotifications.matchesSubscribedSeries(entry) ||
            ScheduleNotifications.matchesSubscribedSeries(canonicalEntry)
        ) {
            ScheduleNotifications.cancelMatching(application, entry)
            if (canonicalEntry.mediaId != entry.mediaId) {
                ScheduleNotifications.cancelMatching(application, canonicalEntry)
            }
            if (ScheduleNotifications.seriesMediaIds().isEmpty()) {
                AiringAlertSyncWorker.cancelAll(application)
            }
            application.toast("Stopped alerts for every episode of $title")
            applyWeeklyFilters()
            applyMonthlyFilters()
            return
        }
        ScheduleNotifications.cancelMatching(application, entry)
        ScheduleNotifications.rememberMeta(entry)
        ScheduleNotifications.rememberMeta(canonicalEntry)
        ScheduleNotifications.setOnce(mediaId, false)
        ScheduleNotifications.setSeries(mediaId, true)
        val delay = ScheduleNotifications.currentDelayMinutes()
        val combined = (allWeeklyEntries + sharedMonthlyCache.values.flatMap { it.entries })
            .distinctBy { it.scheduleId }
        combined
            .filter {
                ScheduleNotifications.isUpcoming(it, delay) &&
                    (it.mediaId == mediaId || ScheduleNotifications.matchesSubscribedSeries(it))
            }
            .forEach {
                val target = if (it.mediaId != mediaId && mediaId > 0) it.copy(mediaId = mediaId) else it
                ScheduleNotifications.ensureScheduled(application, target)
            }
        if (mediaId < 0) {
            screenModelScope.launch {
                val resolvedId = withIOContext {
                    runCatching {
                        LiveChartAniListIdMap.resolveAndPersist(
                            context = application,
                            liveChartId = -mediaId,
                            titleCandidates = mihon.feature.airingschedule.util.ScheduleTitleMatcher.candidateTitlesFromEntry(entry),
                        )
                    }.getOrNull()
                }
                if (resolvedId != null && resolvedId > 0) {
                    val upgraded = entry.copy(mediaId = resolvedId)
                    ScheduleNotifications.migrateCrossSourceAlarm(application, mediaId, upgraded)
                    if (ScheduleNotifications.isUpcoming(upgraded, delay)) {
                        ScheduleNotifications.ensureScheduled(application, upgraded)
                    }
                    applyWeeklyFilters()
                    applyMonthlyFilters()
                }
            }
        }
        AiringAlertSyncWorker.ensurePeriodic(application)
        AiringAlertSyncWorker.enqueueNow(application)
        val seriesMsg = if (ScheduleNotifications.canScheduleExactAlarms(application)) {
            "You'll be notified for every new episode of $title until it finishes airing"
        } else {
            "Alerts active for every new episode of $title (enable Exact Alarms in Schedule settings for pinpoint timing)"
        }
        application.toast(seriesMsg)
        applyWeeklyFilters()
        applyMonthlyFilters()
    }

    private suspend fun resolveNextAlertTarget(entry: AiringScheduleEntry): AiringScheduleEntry? {
        val delay = ScheduleNotifications.currentDelayMinutes()
        if (ScheduleNotifications.isUpcoming(entry, delay)) return entry
        val entryTitles = mihon.feature.airingschedule.util.ScheduleTitleMatcher.candidateTitlesFromEntry(entry)
        val combined = allWeeklyEntries + sharedMonthlyCache.values.flatMap { it.entries }
        combined
            .filter { candidate ->
                ScheduleNotifications.isUpcoming(candidate, delay) &&
                    (
                        candidate.mediaId == entry.mediaId ||
                            mihon.feature.airingschedule.util.ScheduleTitleMatcher
                                .candidateTitlesFromEntry(candidate)
                                .any { name ->
                                    mihon.feature.airingschedule.util.ScheduleTitleMatcher.matchesAny(name, entryTitles)
                                }
                        )
            }
            .minByOrNull { it.airingAt }
            ?.let { return it }
        return withIOContext {
            runCatching {
                val lookup = AniListNextEpisodeLookup()
                if (entry.mediaId > 0) {
                    lookup.fetch(listOf(entry.mediaId))[entry.mediaId]?.nextEpisode
                } else {
                    lookup.resolveByTitle(entryTitles)?.nextEpisode
                }
            }.getOrNull()
        }?.takeIf { ScheduleNotifications.isUpcoming(it, delay) }
    }

    private fun rescheduleSeriesAlarms() {
        val hasAny = ScheduleNotifications.seriesMediaIds().isNotEmpty() ||
            ScheduleNotifications.onceMediaIds().isNotEmpty()
        if (!hasAny) return
        val delay = ScheduleNotifications.currentDelayMinutes()
        allWeeklyEntries
            .filter {
                ScheduleNotifications.isUpcoming(it, delay) &&
                    (
                        ScheduleNotifications.matchesSubscribedSeries(it) ||
                            ScheduleNotifications.matchesSubscribedOnce(it)
                        )
            }
            .forEach { entry ->
                val matchedIds = ScheduleNotifications.matchingSeriesIds(entry) +
                    ScheduleNotifications.matchingOnceIds(entry)
                matchedIds.forEach { oldId ->
                    ScheduleNotifications.migrateCrossSourceAlarm(application, oldId, entry)
                }
                ScheduleNotifications.ensureScheduled(application, entry)
            }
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
        val isManualRefreshing: Boolean = false,
        val hasLoadedWeekly: Boolean = false,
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

        val showWeeklyLoading: Boolean
            get() = isWaitingForWeekly && scheduleByDay.isEmpty()

        private val isWaitingForWeekly: Boolean
            get() = (isLoading || !hasLoadedWeekly) && error == null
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

    private data class WeeklyCacheEntry(
        val weekStartEpoch: Long,
        val entries: List<AiringScheduleEntry>,
        val includesAdult: Boolean,
        val fetchedAt: Long,
        val titleLanguage: SchedulePreferences.TitleLanguage,
        val primarySource: SchedulePreferences.ScheduleSource,
    )

    companion object {
        private const val DAYS_OFFSET_WEEK_END = 6L
        private const val DAYS_PER_WEEK = 7L
        private const val DEFAULT_FRESH_HOURS = 12L

        @Volatile
        private var sharedWeeklyCache: WeeklyCacheEntry? = null
        private val sharedMonthlyCache = ConcurrentHashMap<MonthCacheKey, MonthCacheEntry>()
    }
}

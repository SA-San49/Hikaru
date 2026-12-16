package mihon.feature.airingschedule

import eu.kanade.tachiyomi.data.coil.AdaptivePosterRequest
import tachiyomi.domain.library.model.PosterResolutionPreset
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.DayOfWeek
import java.util.concurrent.TimeUnit

class SchedulePreloadAndCacheTest {

    @Test
    fun nextWeekCacheReadyMatchesAllCriteria() {
        val cache = sampleNextWeekCache()
        val ready = ScheduleDataRefreshWorker.isNextWeekCacheReady(
            cache = cache,
            nextWeekStartEpoch = NEXT_WEEK_EPOCH,
            titleLanguage = SchedulePreferences.TitleLanguage.ENGLISH,
            primarySource = SchedulePreferences.ScheduleSource.ANILIST,
            includeAdult = true,
            frequency = SchedulePreferences.AutoRefreshFrequency.EVERY_7_DAYS,
        )
        assertTrue(ready)
    }

    @Test
    fun nextWeekCacheRejectsWrongWeekOrMetadata() {
        val cache = sampleNextWeekCache()
        assertFalse(
            ScheduleDataRefreshWorker.isNextWeekCacheReady(
                cache = cache,
                nextWeekStartEpoch = OTHER_WEEK_EPOCH,
                titleLanguage = SchedulePreferences.TitleLanguage.ENGLISH,
                primarySource = SchedulePreferences.ScheduleSource.ANILIST,
                includeAdult = false,
                frequency = SchedulePreferences.AutoRefreshFrequency.EVERY_7_DAYS,
            ),
        )
        assertFalse(
            ScheduleDataRefreshWorker.isNextWeekCacheReady(
                cache = cache,
                nextWeekStartEpoch = NEXT_WEEK_EPOCH,
                titleLanguage = SchedulePreferences.TitleLanguage.ROMAJI,
                primarySource = SchedulePreferences.ScheduleSource.ANILIST,
                includeAdult = false,
                frequency = SchedulePreferences.AutoRefreshFrequency.EVERY_7_DAYS,
            ),
        )
        assertFalse(
            ScheduleDataRefreshWorker.isNextWeekCacheReady(
                cache = cache,
                nextWeekStartEpoch = NEXT_WEEK_EPOCH,
                titleLanguage = SchedulePreferences.TitleLanguage.ENGLISH,
                primarySource = SchedulePreferences.ScheduleSource.LIVECHART,
                includeAdult = false,
                frequency = SchedulePreferences.AutoRefreshFrequency.EVERY_7_DAYS,
            ),
        )
    }

    @Test
    fun nextWeekCacheRejectsMissingAdultOrStaleTimestamp() {
        val noAdultCache = sampleNextWeekCache(includesAdult = false)
        assertFalse(
            ScheduleDataRefreshWorker.isNextWeekCacheReady(
                cache = noAdultCache,
                nextWeekStartEpoch = NEXT_WEEK_EPOCH,
                titleLanguage = SchedulePreferences.TitleLanguage.ENGLISH,
                primarySource = SchedulePreferences.ScheduleSource.ANILIST,
                includeAdult = true,
                frequency = SchedulePreferences.AutoRefreshFrequency.EVERY_7_DAYS,
            ),
        )
        val staleCache = sampleNextWeekCache(
            fetchedAt = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(STALE_AGE_DAYS),
        )
        assertFalse(
            ScheduleDataRefreshWorker.isNextWeekCacheReady(
                cache = staleCache,
                nextWeekStartEpoch = NEXT_WEEK_EPOCH,
                titleLanguage = SchedulePreferences.TitleLanguage.ENGLISH,
                primarySource = SchedulePreferences.ScheduleSource.ANILIST,
                includeAdult = false,
                frequency = SchedulePreferences.AutoRefreshFrequency.EVERY_1_DAY,
            ),
        )
    }

    @Test
    fun stateShowWeeklyLoadingPreventsEmptyFlashUntilWeeklyReady() {
        val initialState = AiringScheduleScreenModel.State()
        assertTrue(initialState.showWeeklyLoading)

        val libraryEmittedBeforeWeekly = initialState.copy(isLoading = true, hasLoadedWeekly = false)
        assertTrue(libraryEmittedBeforeWeekly.showWeeklyLoading)

        val emptyAfterWeeklyLoad = AiringScheduleScreenModel.State(
            isLoading = false,
            hasLoadedWeekly = true,
            scheduleByDay = emptyMap(),
        )
        assertFalse(emptyAfterWeeklyLoad.showWeeklyLoading)

        val errorState = AiringScheduleScreenModel.State(
            isLoading = false,
            hasLoadedWeekly = false,
            error = "Network unavailable",
        )
        assertFalse(errorState.showWeeklyLoading)

        val populatedState = AiringScheduleScreenModel.State(
            isLoading = false,
            hasLoadedWeekly = true,
            scheduleByDay = mapOf(DayOfWeek.MONDAY to listOf(sampleEntry())),
        )
        assertFalse(populatedState.showWeeklyLoading)
    }

    @Test
    fun adaptivePosterRequestDefaultsToAutoEnabledAndDeterministicKey() {
        val request = AdaptivePosterRequest(
            url = SAMPLE_COVER_URL,
            targetWidthPx = SAMPLE_WIDTH_PX,
            targetHeightPx = SAMPLE_HEIGHT_PX,
        )
        assertTrue(request.adaptiveEnabled)
        assertEquals(PosterResolutionPreset.AUTO.name, request.presetKey)
        assertTrue(request.processedCacheKey().startsWith(AdaptivePosterRequest.PROCESSED_KEY_PREFIX))
    }

    private fun sampleNextWeekCache(
        includesAdult: Boolean = true,
        fetchedAt: Long = System.currentTimeMillis(),
    ): ScheduleCacheData = ScheduleCacheData(
        cacheVersion = ScheduleCacheData.CURRENT_VERSION,
        fetchedAt = fetchedAt,
        weekStartEpoch = NEXT_WEEK_EPOCH,
        entries = listOf(sampleEntry()),
        titleLanguage = SchedulePreferences.TitleLanguage.ENGLISH.name,
        primarySource = SchedulePreferences.ScheduleSource.ANILIST.name,
        includesAdult = includesAdult,
    )

    private fun sampleEntry(): AiringScheduleEntry = AiringScheduleEntry(
        scheduleId = 1,
        airingAt = NEXT_WEEK_EPOCH,
        episode = 1,
        mediaId = 2,
        titleUserPreferred = "Sample Anime",
        coverImageUrl = SAMPLE_COVER_URL,
    )

    private companion object {
        private const val NEXT_WEEK_EPOCH = 1_700_000_000L
        private const val OTHER_WEEK_EPOCH = 1_700_604_800L
        private const val STALE_AGE_DAYS = 3L
        private const val SAMPLE_WIDTH_PX = 168
        private const val SAMPLE_HEIGHT_PX = 240
        private const val SAMPLE_COVER_URL = "https://s4.anilist.co/file/anilistcdn/media/anime/cover/large/bx1.jpg"
    }
}

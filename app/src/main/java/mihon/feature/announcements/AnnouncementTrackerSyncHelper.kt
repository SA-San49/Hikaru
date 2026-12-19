package mihon.feature.announcements

import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.AnimeTracker
import eu.kanade.tachiyomi.data.track.BaseTracker
import eu.kanade.tachiyomi.data.track.EnhancedTracker
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import logcat.LogPriority
import mihon.feature.airingschedule.util.ScheduleDeepTitleMatcher
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class AnnouncementTrackerSyncHelper(
    private val trackerManager: TrackerManager = Injekt.get(),
) {

    data class SyncItemResult(
        val trackerId: Long,
        val trackerName: String,
        val status: SyncStatus,
        val message: String? = null,
    )

    enum class SyncStatus {
        ADDED,
        NOT_FOUND,
        FAILED,
    }

    fun availableLoggedInTrackers(): List<BaseTracker> =
        trackerManager.loggedInTrackers().filter { it is AnimeTracker && it !is EnhancedTracker }

    suspend fun addToTrackers(
        entry: AnnouncementEntry,
        trackerIds: Set<Long>,
    ): List<SyncItemResult> = withIOContext {
        if (trackerIds.isEmpty()) return@withIOContext emptyList()
        val targets = availableLoggedInTrackers().filter { it.id in trackerIds }
        if (targets.isEmpty()) return@withIOContext emptyList()

        coroutineScope {
            targets.map { tracker ->
                async { syncSingleTracker(entry, tracker) }
            }.awaitAll()
        }
    }

    private suspend fun syncSingleTracker(
        entry: AnnouncementEntry,
        tracker: BaseTracker,
    ): SyncItemResult {
        val animeTracker = tracker as? AnimeTracker
            ?: return SyncItemResult(tracker.id, tracker.name, SyncStatus.FAILED, "Unsupported tracker")
        return try {
            val candidateTrack = resolveTrackForTracker(entry, tracker, animeTracker)
                ?: return SyncItemResult(tracker.id, tracker.name, SyncStatus.NOT_FOUND, "No match found")
            animeTracker.bind(candidateTrack, hasSeenEpisodes = false)
            SyncItemResult(tracker.id, tracker.name, SyncStatus.ADDED)
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) {
                "AnnouncementTrackerSyncHelper: Failed syncing mediaId=${entry.mediaId} to ${tracker.name}"
            }
            SyncItemResult(
                tracker.id,
                tracker.name,
                SyncStatus.FAILED,
                e.message ?: "Request failed",
            )
        }
    }

    private suspend fun resolveTrackForTracker(
        entry: AnnouncementEntry,
        tracker: BaseTracker,
        animeTracker: AnimeTracker,
    ): Track? {
        if (tracker.id == TrackerManager.ANILIST && entry.mediaId > 0) {
            return Track.create(TrackerManager.ANILIST).apply {
                remote_id = entry.mediaId.toLong()
                title = entry.title
                total_episodes = (entry.episodes ?: 0).toLong()
                tracking_url = entry.siteUrl ?: "https://anilist.co/anime/${entry.mediaId}"
            }
        }

        if (tracker.id == trackerManager.myAnimeList.id && entry.idMal != null && entry.idMal > 0) {
            val direct = runCatching { animeTracker.searchAnime("id:${entry.idMal}") }.getOrNull()
                ?.firstOrNull()
            if (direct != null) return direct
        }

        val queries = listOfNotNull(entry.title, entry.romajiTitle)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        val entryTitles = (listOfNotNull(entry.title, entry.romajiTitle, entry.nativeTitle) + entry.synonyms)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

        for (query in queries) {
            val results = runCatching { animeTracker.searchAnime(query) }.getOrElse { emptyList() }
            if (results.isEmpty()) continue
            val matched = selectBestSearchResult(results, entryTitles)
            if (matched != null) return matched
        }
        return null
    }

    private fun selectBestSearchResult(
        results: List<TrackSearch>,
        entryTitles: List<String>,
    ): TrackSearch? {
        if (results.isEmpty()) return null
        val index = ScheduleDeepTitleMatcher.Index(
            items = results.map { it to listOf(it.title) },
        )
        return index.find(entryTitles)?.items?.firstOrNull() ?: results.first()
    }
}

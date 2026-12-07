package mihon.feature.anilistcomments

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Singleton store retaining active [AniListCommentsStateHolder] instances keyed by anime ID so
 * closing and reopening the Comments sheet preserves loaded threads, comments, scroll position,
 * and active composer state without triggering cold reloads.
 */
class AniListCommentsSessionStore(
    private val preferences: AniListCommentsPreferences,
) {
    private val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val holders = LinkedHashMap<Long, AniListCommentsStateHolder>(MAX_RETAINED_SESSIONS, LOAD_FACTOR, true)

    @Synchronized
    fun getOrCreate(
        animeId: Long,
        animeTitle: String,
        trackedAniListId: Int?,
        currentEpisodeNumber: Int?,
    ): AniListCommentsStateHolder {
        val existing = holders[animeId]
        if (existing != null) {
            existing.updateScreenContext(
                newTrackedAniListId = trackedAniListId,
                newEpisodeNumber = currentEpisodeNumber,
            )
            return existing
        }
        val created = AniListCommentsStateHolder(
            scope = storeScope,
            animeId = animeId,
            animeTitle = animeTitle,
            initialTrackedAniListId = trackedAniListId,
            initialEpisodeNumber = currentEpisodeNumber,
            preferences = preferences,
        )
        holders[animeId] = created
        if (holders.size > MAX_RETAINED_SESSIONS) {
            val eldestKey = holders.keys.firstOrNull()
            if (eldestKey != null && eldestKey != animeId) {
                holders.remove(eldestKey)
            }
        }
        return created
    }

    companion object {
        private const val MAX_RETAINED_SESSIONS = 12
        private const val LOAD_FACTOR = 0.75f
    }
}

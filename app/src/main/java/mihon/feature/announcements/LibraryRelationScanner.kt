package mihon.feature.announcements

import android.content.Context
import eu.kanade.tachiyomi.data.track.TrackerManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import mihon.feature.airingschedule.util.ScheduleDeepTitleMatcher
import tachiyomi.core.common.storage.CompressedJsonCache
import tachiyomi.domain.anime.interactor.GetLibraryAnime
import tachiyomi.domain.track.interactor.GetTracksPerAnime
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File

class LibraryRelationScanner(
    private val context: Context = Injekt.get(),
    private val api: AnnouncementsApi,
    private val getLibraryAnime: GetLibraryAnime = Injekt.get(),
    private val getTracksPerAnime: GetTracksPerAnime = Injekt.get(),
    private val trackerManager: TrackerManager = Injekt.get(),
) {

    @Serializable
    data class ReverseRelationEnvelope(
        val fetchedAt: Long,
        val relationsByLibraryMediaId: Map<Int, List<AnnouncementRelation>>,
    )

    @Volatile
    private var memoryReverseRelations: ReverseRelationEnvelope? = null
    private val mutex = Mutex()

    suspend fun scanAndMatch(
        entries: List<AnnouncementEntry>,
        forceRefreshRelations: Boolean = false,
    ): Map<Int, LibraryRelationMatch> = withContext(Dispatchers.IO) {
        if (entries.isEmpty()) return@withContext emptyMap()
        val libraryAnime = runCatching { getLibraryAnime.await() }.getOrDefault(emptyList())
        if (libraryAnime.isEmpty()) return@withContext emptyMap()

        val tracksPerAnime = runCatching { getTracksPerAnime.subscribe().first() }.getOrDefault(emptyMap())
        val aniListIdByLibraryTitle = LinkedHashMap<String, Int>()
        val libraryIds = mutableSetOf<Int>()
        val normalizedLibraryTitles = LinkedHashMap<String, String>()

        for (item in libraryAnime) {
            val anime = item.anime
            val cleanTitle = anime.title.trim()
            if (cleanTitle.isEmpty()) continue
            val norm = ScheduleDeepTitleMatcher.parse(cleanTitle).core
            if (norm.isNotEmpty()) {
                normalizedLibraryTitles.putIfAbsent(norm, cleanTitle)
            }
            val aniListTrack = tracksPerAnime[anime.id]
                ?.firstOrNull { it.trackerId == TrackerManager.ANILIST || it.trackerId == trackerManager.aniList.id }
            val alId = aniListTrack?.remoteId?.toInt()
            if (alId != null && alId > 0) {
                libraryIds += alId
                aniListIdByLibraryTitle[cleanTitle] = alId
            }
        }

        val reverseRelations = if (libraryIds.isNotEmpty()) {
            loadOrFetchReverseRelations(libraryIds, forceRefreshRelations)
        } else {
            emptyMap()
        }

        matchEntries(
            entries = entries,
            libraryMediaIdToTitle = aniListIdByLibraryTitle.entries.associate { (t, id) -> id to t },
            libraryNormalizedTitleToTitle = normalizedLibraryTitles,
            reverseRelationsByLibraryMediaId = reverseRelations,
        )
    }

    private suspend fun loadOrFetchReverseRelations(
        libraryMediaIds: Set<Int>,
        forceRefresh: Boolean,
    ): Map<Int, List<AnnouncementRelation>> = mutex.withLock {
        val cacheFile = File(File(context.filesDir, CACHE_DIR_NAME), REVERSE_CACHE_FILE)
        val now = System.currentTimeMillis()

        val existing = memoryReverseRelations ?: CompressedJsonCache.readGzip(
            file = cacheFile,
            serializer = ReverseRelationEnvelope.serializer(),
        )?.also { memoryReverseRelations = it }

        val cachedMap = existing?.relationsByLibraryMediaId.orEmpty()
        val cacheFresh = existing != null && (now - existing.fetchedAt) < REVERSE_CACHE_TTL_MS
        val missingIds = if (forceRefresh || !cacheFresh) {
            libraryMediaIds.toList()
        } else {
            libraryMediaIds.filter { !cachedMap.containsKey(it) }
        }

        if (missingIds.isEmpty()) {
            return@withLock cachedMap
        }

        val fetched = runCatching { api.fetchReverseRelationsBatch(missingIds) }.getOrDefault(emptyMap())
        val merged = LinkedHashMap(if (cacheFresh && !forceRefresh) cachedMap else emptyMap())
        merged.putAll(fetched)
        val updatedEnvelope = ReverseRelationEnvelope(
            fetchedAt = now,
            relationsByLibraryMediaId = merged,
        )
        memoryReverseRelations = updatedEnvelope
        runCatching {
            CompressedJsonCache.writeGzip(
                targetFile = cacheFile,
                serializer = ReverseRelationEnvelope.serializer(),
                value = updatedEnvelope,
            )
        }
        merged
    }

    companion object {
        private const val CACHE_DIR_NAME = "announcements_cache_v5"
        private const val REVERSE_CACHE_FILE = "library_relations.json.gz"
        private const val REVERSE_CACHE_TTL_MS = 12L * 60L * 60L * 1000L

        /**
         * Matches [entries] against user library items dynamically using ALL AniList relation edges
         * (forward announcement->library edges, reverse library->announcement edges, and
         * normalized title/franchise matching) without hardcoding specific relation categories.
         */
        fun matchEntries(
            entries: List<AnnouncementEntry>,
            libraryMediaIdToTitle: Map<Int, String>,
            libraryNormalizedTitleToTitle: Map<String, String>,
            reverseRelationsByLibraryMediaId: Map<Int, List<AnnouncementRelation>>,
        ): Map<Int, LibraryRelationMatch> {
            if (entries.isEmpty()) return emptyMap()
            if (libraryMediaIdToTitle.isEmpty() && libraryNormalizedTitleToTitle.isEmpty()) return emptyMap()

            val reverseIndex = HashMap<Int, Pair<String, String>>()
            for ((libMediaId, rels) in reverseRelationsByLibraryMediaId) {
                val libTitle = libraryMediaIdToTitle[libMediaId] ?: continue
                for (rel in rels) {
                    if (rel.mediaType != null && rel.mediaType != "ANIME") continue
                    reverseIndex.putIfAbsent(rel.mediaId, libTitle to rel.relationType)
                }
            }

            val libraryTitleItems = libraryNormalizedTitleToTitle.values.map { libTitle ->
                libTitle to listOf(libTitle)
            }
            val deepIndex = if (libraryTitleItems.isNotEmpty()) {
                ScheduleDeepTitleMatcher.Index(items = libraryTitleItems)
            } else {
                null
            }

            val matches = LinkedHashMap<Int, LibraryRelationMatch>()
            for (entry in entries) {
                findDirectOrTitleRelationMatch(
                    entry = entry,
                    libraryMediaIdToTitle = libraryMediaIdToTitle,
                    libraryNormalizedTitleToTitle = libraryNormalizedTitleToTitle,
                    reverseIndex = reverseIndex,
                    deepIndex = deepIndex,
                )?.let { matches[entry.mediaId] = it }
            }
            return matches
        }

        private fun findDirectOrTitleRelationMatch(
            entry: AnnouncementEntry,
            libraryMediaIdToTitle: Map<Int, String>,
            libraryNormalizedTitleToTitle: Map<String, String>,
            reverseIndex: Map<Int, Pair<String, String>>,
            deepIndex: ScheduleDeepTitleMatcher.Index<String>?,
        ): LibraryRelationMatch? {
            if (entry.mediaId in libraryMediaIdToTitle) {
                val libTitle = libraryMediaIdToTitle[entry.mediaId].orEmpty()
                return LibraryRelationMatch(
                    libraryTitle = libTitle,
                    relationLabel = "In Library",
                    badgeText = "In Library · $libTitle",
                )
            }

            for (rel in entry.relations) {
                if (rel.mediaType != null && rel.mediaType != "ANIME") continue
                val libTitle = libraryMediaIdToTitle[rel.mediaId]
                if (libTitle != null) {
                    val label = formatPerspectiveLabel(rel.relationType)
                    return LibraryRelationMatch(
                        libraryTitle = libTitle,
                        relationLabel = label,
                        badgeText = "$label · $libTitle",
                    )
                }
            }

            reverseIndex[entry.mediaId]?.let { (libTitle, edgeFromLib) ->
                val label = AnnouncementTextBuilder.relationLabel(edgeFromLib)
                return LibraryRelationMatch(
                    libraryTitle = libTitle,
                    relationLabel = label,
                    badgeText = "$label · $libTitle",
                )
            }

            if (deepIndex != null) {
                for (rel in entry.relations) {
                    if (rel.mediaType != null && rel.mediaType != "ANIME") continue
                    val candidates = listOfNotNull(rel.title, rel.romajiTitle)
                    val hit = deepIndex.find(candidates)?.items?.firstOrNull()
                    if (hit != null) {
                        val label = formatPerspectiveLabel(rel.relationType)
                        return LibraryRelationMatch(
                            libraryTitle = hit,
                            relationLabel = label,
                            badgeText = "$label · $hit",
                        )
                    }
                }
                val entryTitles = (listOfNotNull(entry.title, entry.romajiTitle, entry.relatedTitle) + entry.synonyms)
                    .filter { it.isNotBlank() }
                for (titleCandidate in entryTitles) {
                    val norm = ScheduleDeepTitleMatcher.parse(titleCandidate).core
                    val directNormTitle = libraryNormalizedTitleToTitle[norm]
                    if (directNormTitle != null) {
                        return LibraryRelationMatch(
                            libraryTitle = directNormTitle,
                            relationLabel = "Related",
                            badgeText = "Related · $directNormTitle",
                        )
                    }
                }
                deepIndex.find(entryTitles)?.items?.firstOrNull()?.let { matchedTitle ->
                    val label = if (entry.relationKind == AnnouncementRelationKind.SEQUEL) "Sequel" else "Related"
                    return LibraryRelationMatch(
                        libraryTitle = matchedTitle,
                        relationLabel = label,
                        badgeText = "$label · $matchedTitle",
                    )
                }
            }
            return null
        }

        internal fun formatPerspectiveLabel(edgeFromAnnouncementToLibrary: String?): String =
            when (edgeFromAnnouncementToLibrary?.uppercase()) {
                "PREQUEL" -> "Sequel"
                "SEQUEL" -> "Prequel"
                "PARENT" -> "Related"
                "SIDE_STORY" -> "Side Story"
                "SPIN_OFF" -> "Spin-off"
                else -> AnnouncementTextBuilder.relationLabel(edgeFromAnnouncementToLibrary)
            }
    }
}

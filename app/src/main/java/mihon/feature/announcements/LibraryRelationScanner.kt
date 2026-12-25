package mihon.feature.announcements

import android.content.Context
import eu.kanade.tachiyomi.data.track.TrackerManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import mihon.feature.airingschedule.util.ScheduleDeepTitleMatcher
import tachiyomi.core.common.storage.CompressedJsonCache
import tachiyomi.domain.anime.interactor.GetLibraryAnime
import tachiyomi.domain.track.interactor.GetTracksPerAnime
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.util.Locale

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
        val malToAniListCache: Map<Int, Int> = emptyMap(),
        val fetchedAtByMediaId: Map<Int, Long> = emptyMap(),
    )

    data class ScanProgress(
        val checkedCount: Int,
        val totalCount: Int,
        val matchesFound: Int,
        val isComplete: Boolean,
    )

    @Volatile
    private var memoryReverseRelations: ReverseRelationEnvelope? = null
    private val mutex = Mutex()

    suspend fun scanAndMatch(
        entries: List<AnnouncementEntry>,
        forceRefreshRelations: Boolean = false,
        onProgress: ((ScanProgress, Map<Int, LibraryRelationMatch>) -> Unit)? = null,
    ): Map<Int, LibraryRelationMatch> = withContext(Dispatchers.IO) {
        if (entries.isEmpty()) return@withContext emptyMap()
        val libraryAnime = runCatching { getLibraryAnime.await() }.getOrDefault(emptyList())
        if (libraryAnime.isEmpty()) return@withContext emptyMap()

        val tracksPerAnime = runCatching { getTracksPerAnime.subscribe().first() }.getOrDefault(emptyMap())
        val aniListIdByLibraryTitle = LinkedHashMap<String, Int>()
        val malPendingByTitle = LinkedHashMap<Int, String>()
        val libraryIds = LinkedHashSet<Int>()
        val normalizedLibraryTitles = LinkedHashMap<String, String>()
        val franchiseKeysToTitle = LinkedHashMap<String, String>()

        val aniListTrackerId = runCatching { trackerManager.aniList.id }.getOrDefault(TrackerManager.ANILIST)
        val malTrackerId = runCatching { trackerManager.myAnimeList.id }.getOrDefault(MY_ANIME_LIST_ID)

        for (item in libraryAnime) {
            val anime = item.anime
            val cleanTitle = anime.title.trim()
            if (cleanTitle.isEmpty()) continue
            val norm = ScheduleDeepTitleMatcher.parse(cleanTitle).core
            if (norm.isNotEmpty()) {
                normalizedLibraryTitles.putIfAbsent(norm, cleanTitle)
            }
            for (key in extractFranchiseKeys(cleanTitle)) {
                franchiseKeysToTitle.putIfAbsent(key, cleanTitle)
            }

            val tracks = tracksPerAnime[anime.id].orEmpty()
            val aniListTrack = tracks.firstOrNull {
                it.trackerId == TrackerManager.ANILIST || it.trackerId == aniListTrackerId
            }
            val alId = aniListTrack?.remoteId?.toInt()
            if (alId != null && alId > 0) {
                libraryIds += alId
                aniListIdByLibraryTitle[cleanTitle] = alId
            } else {
                val malTrack = tracks.firstOrNull {
                    it.trackerId == malTrackerId
                }
                val malId = malTrack?.remoteId?.toInt()
                if (malId != null && malId > 0) {
                    malPendingByTitle.putIfAbsent(malId, cleanTitle)
                }
            }
        }

        val existingEnv = loadEnvelope()
        val cachedMalMap = LinkedHashMap(existingEnv?.malToAniListCache.orEmpty())
        val cachedRelations = LinkedHashMap(existingEnv?.relationsByLibraryMediaId.orEmpty())
        val cachedTimestamps = LinkedHashMap(existingEnv?.fetchedAtByMediaId.orEmpty())
        val now = System.currentTimeMillis()

        // Apply cached MAL -> AniList mappings immediately with zero network wait.
        val uncachedMalIds = mutableListOf<Int>()
        for ((malId, title) in malPendingByTitle) {
            val cachedAl = cachedMalMap[malId]
            if (cachedAl != null) {
                if (cachedAl > 0) {
                    libraryIds += cachedAl
                    aniListIdByLibraryTitle.putIfAbsent(title, cachedAl)
                }
            } else {
                uncachedMalIds += malId
            }
        }

        // Instant Phase 1: match right away using cached relations + franchise stems!
        val initialTitleMap = aniListIdByLibraryTitle.entries.associate { (title, id) -> id to title }
        var currentMatches = matchEntries(
            entries = entries,
            libraryMediaIdToTitle = initialTitleMap,
            libraryNormalizedTitleToTitle = normalizedLibraryTitles,
            reverseRelationsByLibraryMediaId = cachedRelations,
            libraryFranchiseKeysToTitle = franchiseKeysToTitle,
        )
        val cachedCount = libraryIds.count { id ->
            val ts = cachedTimestamps[id] ?: existingEnv?.fetchedAt ?: 0L
            cachedRelations.containsKey(id) && (now - ts) < REVERSE_CACHE_TTL_MS
        }
        onProgress?.invoke(
            ScanProgress(
                checkedCount = cachedCount,
                totalCount = libraryIds.size + uncachedMalIds.size,
                matchesFound = currentMatches.size,
                isComplete = uncachedMalIds.isEmpty() && cachedCount >= libraryIds.size && !forceRefreshRelations,
            ),
            currentMatches,
        )

        var cacheDirty = false
        if (uncachedMalIds.isNotEmpty()) {
            val resolvedFromMal = runCatching {
                api.fetchAniListIdsByMal(uncachedMalIds)
            }.getOrDefault(emptyMap())
            for (malId in uncachedMalIds) {
                val alId = resolvedFromMal[malId] ?: 0
                cachedMalMap[malId] = alId
                cacheDirty = true
                if (alId > 0) {
                    val title = malPendingByTitle[malId] ?: continue
                    libraryIds += alId
                    aniListIdByLibraryTitle.putIfAbsent(title, alId)
                }
            }
        }

        // Per-title-ID incremental caching: only fetch titles not already cached & fresh.
        val missingIds = libraryIds.filter { id ->
            if (forceRefreshRelations) return@filter true
            if (!cachedRelations.containsKey(id)) return@filter true
            val ts = cachedTimestamps[id] ?: existingEnv?.fetchedAt ?: 0L
            (now - ts) >= REVERSE_CACHE_TTL_MS
        }

        val totalWork = libraryIds.size.coerceAtLeast(1)
        val alreadyCached = (libraryIds.size - missingIds.size).coerceAtLeast(0)
        var doneCount = alreadyCached
        if (missingIds.isNotEmpty()) {
            val chunks = missingIds.chunked(BATCH_SIZE)
            for (chunk in chunks) {
                val fetched = runCatching { api.fetchReverseRelationsBatch(chunk) }.getOrDefault(emptyMap())
                val batchNow = System.currentTimeMillis()
                chunk.forEach { id ->
                    cachedRelations[id] = fetched[id].orEmpty()
                    cachedTimestamps[id] = batchNow
                }
                cacheDirty = true
                doneCount += chunk.size
                val updatedTitleMap = aniListIdByLibraryTitle.entries.associate { (title, id) -> id to title }
                currentMatches = matchEntries(
                    entries = entries,
                    libraryMediaIdToTitle = updatedTitleMap,
                    libraryNormalizedTitleToTitle = normalizedLibraryTitles,
                    reverseRelationsByLibraryMediaId = cachedRelations,
                    libraryFranchiseKeysToTitle = franchiseKeysToTitle,
                )
                onProgress?.invoke(
                    ScanProgress(
                        checkedCount = doneCount.coerceAtMost(totalWork),
                        totalCount = totalWork,
                        matchesFound = currentMatches.size,
                        isComplete = doneCount >= totalWork,
                    ),
                    currentMatches,
                )
            }
        }

        if (cacheDirty) {
            saveEnvelope(
                ReverseRelationEnvelope(
                    fetchedAt = System.currentTimeMillis(),
                    relationsByLibraryMediaId = cachedRelations,
                    malToAniListCache = cachedMalMap,
                    fetchedAtByMediaId = cachedTimestamps,
                ),
            )
        }

        onProgress?.invoke(
            ScanProgress(
                checkedCount = if (libraryIds.isEmpty()) 0 else totalWork,
                totalCount = libraryIds.size,
                matchesFound = currentMatches.size,
                isComplete = true,
            ),
            currentMatches,
        )
        currentMatches
    }

    private suspend fun loadEnvelope(): ReverseRelationEnvelope? = mutex.withLock {
        val cacheFile = File(File(context.filesDir, CACHE_DIR_NAME), REVERSE_CACHE_FILE)
        memoryReverseRelations ?: CompressedJsonCache.readGzip(
            file = cacheFile,
            serializer = ReverseRelationEnvelope.serializer(),
        )?.also { memoryReverseRelations = it }
    }

    private suspend fun saveEnvelope(envelope: ReverseRelationEnvelope) = mutex.withLock {
        memoryReverseRelations = envelope
        val cacheFile = File(File(context.filesDir, CACHE_DIR_NAME), REVERSE_CACHE_FILE)
        runCatching {
            CompressedJsonCache.writeGzip(
                targetFile = cacheFile,
                serializer = ReverseRelationEnvelope.serializer(),
                value = envelope,
            )
        }
    }

    companion object {
        private const val MY_ANIME_LIST_ID = 1L
        private const val CACHE_DIR_NAME = "announcements_cache_v5"
        private const val REVERSE_CACHE_FILE = "library_relations.json.gz"
        private const val REVERSE_CACHE_TTL_MS = 7L * 24L * 60L * 60L * 1000L
        private const val BATCH_SIZE = 50
        private const val MIN_FRANCHISE_KEY_LENGTH = 4
        private const val MIN_SUBTITLE_STEM_LENGTH = 7
        private const val MIN_SUBTITLE_STEM_LENGTH_MULTIWORD = 5
        private const val MIN_WORDS_MULTI = 2

        private val BRACKET_CONTENT_REGEX = Regex("\\[[^\\]]*]|\\([^)]*\\)|【[^】]*】")
        private val SEASON_PART_SUFFIX_REGEX = Regex(
            "(?i)(?:\\s*[:\\-–—~]\\s*)?\\b(?:" +
                "the\\s+final\\s+season|" +
                "final\\s+season|" +
                "season\\s+\\d+|" +
                "\\d+(?:st|nd|rd|th)\\s+season|" +
                "part\\s+\\d+|" +
                "cour\\s+\\d+|" +
                "s\\d+|" +
                "the\\s+movie|" +
                "movie\\s*\\d*|" +
                "ova|" +
                "ona|" +
                "specials?" +
                ")\\b.*$",
        )
        private val TRAILING_ROMAN_OR_NUM_REGEX = Regex("(?i)(?:\\s+(?:ii|iii|iv|v|vi|vii|viii|\\d{1,2}))\\s*$")
        private val SUBTITLE_SPLIT_REGEX = Regex("\\s*(?::| - | – | — | ~ )\\s*")
        private val NON_ALNUM_REGEX = Regex("[^a-z0-9]+")
        private val STEM_STOPWORDS = setOf(
            "anime",
            "season",
            "part",
            "movie",
            "special",
            "edition",
            "series",
            "story",
            "the",
            "one",
            "love",
        )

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
            libraryFranchiseKeysToTitle: Map<String, String> = buildFranchiseMapFromNormalized(libraryNormalizedTitleToTitle),
        ): Map<Int, LibraryRelationMatch> {
            if (entries.isEmpty()) return emptyMap()
            if (
                libraryMediaIdToTitle.isEmpty() &&
                libraryNormalizedTitleToTitle.isEmpty() &&
                libraryFranchiseKeysToTitle.isEmpty()
            ) {
                return emptyMap()
            }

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
                    libraryFranchiseKeysToTitle = libraryFranchiseKeysToTitle,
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
            libraryFranchiseKeysToTitle: Map<String, String>,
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

            for (rel in entry.relations) {
                if (rel.mediaType != null && rel.mediaType != "ANIME") continue
                val candidates = listOfNotNull(rel.title, rel.romajiTitle).filter { it.isNotBlank() }
                val hit = deepIndex?.find(candidates)?.items?.firstOrNull()
                    ?: findByFranchiseKeys(candidates, libraryFranchiseKeysToTitle)
                if (hit != null) {
                    val label = formatPerspectiveLabel(rel.relationType)
                    return LibraryRelationMatch(
                        libraryTitle = hit,
                        relationLabel = label,
                        badgeText = "$label · $hit",
                    )
                }
            }

            val entryTitles = (
                listOfNotNull(
                    entry.title,
                    entry.romajiTitle,
                    entry.relatedTitle,
                    entry.adaptationSourceTitle,
                ) + entry.synonyms
                ).filter { it.isNotBlank() }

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

            deepIndex?.find(entryTitles)?.items?.firstOrNull()?.let { matchedTitle ->
                val label = if (entry.relationKind == AnnouncementRelationKind.SEQUEL) "Sequel" else "Related"
                return LibraryRelationMatch(
                    libraryTitle = matchedTitle,
                    relationLabel = label,
                    badgeText = "$label · $matchedTitle",
                )
            }

            findByFranchiseKeys(entryTitles, libraryFranchiseKeysToTitle)?.let { franchiseTitle ->
                val label = if (entry.relationKind == AnnouncementRelationKind.SEQUEL) "Sequel" else "Related"
                return LibraryRelationMatch(
                    libraryTitle = franchiseTitle,
                    relationLabel = label,
                    badgeText = "$label · $franchiseTitle",
                )
            }

            return null
        }

        private fun findByFranchiseKeys(
            candidates: List<String>,
            franchiseKeysToTitle: Map<String, String>,
        ): String? {
            if (franchiseKeysToTitle.isEmpty()) return null
            for (candidate in candidates) {
                for (key in extractFranchiseKeys(candidate)) {
                    franchiseKeysToTitle[key]?.let { return it }
                }
            }
            return null
        }

        internal fun extractFranchiseKeys(rawTitle: String): List<String> {
            val trimmed = rawTitle.trim()
            if (trimmed.isEmpty()) return emptyList()
            val result = LinkedHashSet<String>()

            val withoutBrackets = trimmed.replace(BRACKET_CONTENT_REGEX, " ").trim()
            val core = ScheduleDeepTitleMatcher.parse(trimmed).core
            if (core.length >= MIN_FRANCHISE_KEY_LENGTH) {
                result += core
            }

            val stem = stripFranchiseSuffixes(withoutBrackets)
            val normalizedStem = normalizeKey(stem)
            if (normalizedStem.length >= MIN_FRANCHISE_KEY_LENGTH && normalizedStem !in STEM_STOPWORDS) {
                result += normalizedStem
            }

            val prefixRaw = SUBTITLE_SPLIT_REGEX.split(withoutBrackets, limit = MIN_WORDS_MULTI)
                .firstOrNull()
                ?.let(::stripFranchiseSuffixes)
                .orEmpty()
            val normalizedPrefix = normalizeKey(prefixRaw)
            val wordCount = normalizedPrefix.split(' ').count { it.isNotEmpty() }
            val prefixQualified = normalizedPrefix.length >= MIN_SUBTITLE_STEM_LENGTH ||
                (wordCount >= MIN_WORDS_MULTI && normalizedPrefix.length >= MIN_SUBTITLE_STEM_LENGTH_MULTIWORD)
            if (prefixQualified && normalizedPrefix !in STEM_STOPWORDS) {
                result += normalizedPrefix
            }

            return result.toList()
        }

        private fun stripFranchiseSuffixes(input: String): String {
            var current = input.trim()
            var previous: String
            do {
                previous = current
                current = current
                    .replace(SEASON_PART_SUFFIX_REGEX, "")
                    .replace(TRAILING_ROMAN_OR_NUM_REGEX, "")
                    .trim()
            } while (current != previous && current.isNotEmpty())
            return current
        }

        private fun normalizeKey(text: String): String =
            text.lowercase(Locale.ENGLISH)
                .replace(NON_ALNUM_REGEX, " ")
                .trim()

        private fun buildFranchiseMapFromNormalized(
            normalizedMap: Map<String, String>,
        ): Map<String, String> {
            if (normalizedMap.isEmpty()) return emptyMap()
            val map = LinkedHashMap<String, String>(normalizedMap.size * MIN_WORDS_MULTI)
            for ((_, title) in normalizedMap) {
                for (key in extractFranchiseKeys(title)) {
                    map.putIfAbsent(key, title)
                }
            }
            return map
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

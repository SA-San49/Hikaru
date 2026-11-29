package eu.kanade.domain.episode.interactor

import eu.kanade.domain.anime.interactor.UpdateAnime
import eu.kanade.domain.episode.model.copyFromSEpisode
import eu.kanade.domain.episode.model.toSEpisode
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.telegram.TelegramCatalogueSource
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.SEpisode
import eu.kanade.tachiyomi.source.online.HttpSource
import tachiyomi.data.episode.EpisodeSanitizer
import tachiyomi.data.source.NoResultsException
import tachiyomi.domain.anime.model.Anime
import tachiyomi.domain.anime.model.toSAnime
import tachiyomi.domain.episode.interactor.GetEpisodesByAnimeId
import tachiyomi.domain.episode.interactor.ShouldUpdateDbEpisode
import tachiyomi.domain.episode.interactor.UpdateEpisode
import tachiyomi.domain.episode.model.Episode
import tachiyomi.domain.episode.model.toEpisodeUpdate
import tachiyomi.domain.episode.repository.EpisodeRepository
import tachiyomi.domain.episode.service.EpisodeRecognition
import tachiyomi.source.localanime.isLocal
import java.lang.Long.max
import java.time.ZonedDateTime
import java.util.TreeSet

class SyncEpisodesWithSource(
    private val downloadManager: DownloadManager,
    private val downloadProvider: DownloadProvider,
    private val episodeRepository: EpisodeRepository,
    private val shouldUpdateDbEpisode: ShouldUpdateDbEpisode,
    private val updateAnime: UpdateAnime,
    private val updateEpisode: UpdateEpisode,
    private val getEpisodesByAnimeId: GetEpisodesByAnimeId,
) {

    private data class RecognizedEpisodeKey(
        val episodeNumber: Double,
        val scanlator: String?,
        val cleanName: String,
    )

    /**
     * Method to synchronize db episodes with source ones
     *
     * @param rawSourceEpisodes the episodes from the source.
     * @param anime the anime the episodes belong to.
     * @param source the source the anime belongs to.
     * @return Newly added episodes
     */
    suspend fun await(
        rawSourceEpisodes: List<SEpisode>,
        anime: Anime,
        source: Source,
        manualFetch: Boolean = false,
        fetchWindow: Pair<Long, Long> = Pair(0, 0),
    ): List<Episode> {
        val isLocalSource = source.isLocal()
        if (rawSourceEpisodes.isEmpty() && !isLocalSource) {
            throw NoResultsException()
        }

        val now = ZonedDateTime.now()
        val nowMillis = now.toInstant().toEpochMilli()

        val keepRawTelegramName = (source as? TelegramCatalogueSource)?.useOriginalFileNameForEpisodes() == true
        val sourceEpisodes = rawSourceEpisodes
            .distinctBy { it.url }
            .mapIndexed { i, sEpisode ->
                val normalizedName = if (keepRawTelegramName) {
                    sEpisode.name.trim()
                } else {
                    with(EpisodeSanitizer) { sEpisode.name.sanitize(anime.title) }.ifBlank { sEpisode.name.trim() }
                }
                Episode.create()
                    .copyFromSEpisode(sEpisode)
                    .copy(name = normalizedName)
                    .copy(animeId = anime.id, sourceOrder = i.toLong())
            }

        val dbEpisodes = getEpisodesByAnimeId.await(anime.id)

        val newEpisodes = mutableListOf<Episode>()
        val updatedEpisodes = mutableListOf<Episode>()

        // O(N) lookups prevent quadratic stalls on anime with hundreds of episodes
        val sourceEpisodeUrls = sourceEpisodes.mapTo(HashSet(sourceEpisodes.size)) { it.url }
        val removedEpisodes = dbEpisodes.filterNotTo(mutableListOf()) { dbEpisode ->
            dbEpisode.url in sourceEpisodeUrls
        }

        val dbEpisodesByUrl = HashMap<String, Episode>(dbEpisodes.size)
        val dbEpisodesByRecognizedKey = HashMap<RecognizedEpisodeKey, Episode>(dbEpisodes.size)
        for (dbEp in dbEpisodes) {
            dbEpisodesByUrl.putIfAbsent(dbEp.url, dbEp)
            if (dbEp.isRecognizedNumber) {
                val cleanName = if (keepRawTelegramName) {
                    dbEp.name.trim()
                } else {
                    with(EpisodeSanitizer) { dbEp.name.sanitize(anime.title) }
                }
                val key = RecognizedEpisodeKey(dbEp.episodeNumber, dbEp.scanlator, cleanName)
                dbEpisodesByRecognizedKey.putIfAbsent(key, dbEp)
            }
        }

        // Used to not set upload date of older episodes
        // to a higher value than newer episodes
        var maxSeenUploadDate = 0L

        for (sourceEpisode in sourceEpisodes) {
            var episode = sourceEpisode

            // Update metadata from source if necessary.
            if (source is HttpSource) {
                val sEpisode = episode.toSEpisode()
                source.prepareNewEpisode(sEpisode, anime.toSAnime())
                episode = episode.copyFromSEpisode(sEpisode)
            }

            // Recognize episode number for the episode.
            val episodeNumber = EpisodeRecognition.parseEpisodeNumber(
                anime.title,
                episode.name,
                episode.episodeNumber,
            )
            episode = episode.copy(episodeNumber = episodeNumber)

            val dbEpisode = dbEpisodesByUrl[episode.url]
                ?: run {
                    val incomingCleanName = if (source is HttpSource && !keepRawTelegramName) {
                        with(EpisodeSanitizer) { episode.name.sanitize(anime.title) }
                    } else {
                        episode.name.trim()
                    }
                    dbEpisodesByRecognizedKey[
                        RecognizedEpisodeKey(episode.episodeNumber, episode.scanlator, incomingCleanName),
                    ]
                }

            if (dbEpisode == null) {
                val toAddEpisode = if (episode.dateUpload == 0L) {
                    val altDateUpload = if (maxSeenUploadDate == 0L) nowMillis else maxSeenUploadDate
                    episode.copy(dateUpload = altDateUpload)
                } else {
                    maxSeenUploadDate = max(maxSeenUploadDate, sourceEpisode.dateUpload)
                    episode
                }
                newEpisodes.add(toAddEpisode)
            } else {
                if (shouldUpdateDbEpisode.await(dbEpisode, episode)) {
                    val shouldRenameEpisode = !isLocalSource &&
                        downloadProvider.isEpisodeDirNameChanged(
                            dbEpisode,
                            episode,
                        ) &&
                        downloadManager.isEpisodeDownloaded(
                            dbEpisode.name,
                            dbEpisode.scanlator,
                            // SY -->
                            anime.ogTitle,
                            // SY <--
                            anime.source,
                        )

                    if (shouldRenameEpisode) {
                        downloadManager.renameEpisode(source, anime, dbEpisode, episode)
                    }
                    var toChangeEpisode = dbEpisode.copy(
                        url = episode.url,
                        name = episode.name,
                        episodeNumber = episode.episodeNumber,
                        scanlator = episode.scanlator,
                        sourceOrder = episode.sourceOrder,
                        summary = episode.summary,
                        previewUrl = episode.previewUrl,
                    )
                    if (episode.dateUpload != 0L) {
                        toChangeEpisode = toChangeEpisode.copy(dateUpload = episode.dateUpload)
                    }
                    updatedEpisodes.add(toChangeEpisode)
                }
            }
        }

        // Return if there's nothing to add, delete, or update to avoid unnecessary db transactions.
        if (newEpisodes.isEmpty() && removedEpisodes.isEmpty() && updatedEpisodes.isEmpty()) {
            if (manualFetch || anime.fetchInterval == 0 || anime.nextUpdate < fetchWindow.first) {
                updateAnime.awaitUpdateFetchInterval(
                    anime,
                    now,
                    fetchWindow,
                )
            }
            return emptyList()
        }

        val reAdded = mutableListOf<Episode>()

        val deletedEpisodeNumbers = TreeSet<Double>()
        val deletedSeenEpisodeNumbers = TreeSet<Double>()
        val deletedBookmarkedEpisodeNumbers = TreeSet<Double>()

        removedEpisodes.forEach { episode ->
            if (episode.seen) deletedSeenEpisodeNumbers.add(episode.episodeNumber)
            if (episode.bookmark) deletedBookmarkedEpisodeNumbers.add(episode.episodeNumber)
            deletedEpisodeNumbers.add(episode.episodeNumber)
        }

        val deletedEpisodeNumberDateFetchMap = removedEpisodes.sortedByDescending { it.dateFetch }
            .associate { it.episodeNumber to it.dateFetch }

        // Date fetch is set in such a way that the upper ones will have bigger value than the lower ones
        // Sources MUST return the episodes from most to less recent, which is common.
        var itemCount = newEpisodes.size
        var updatedToAdd = newEpisodes.map { toAddItem ->
            var episode = toAddItem.copy(dateFetch = nowMillis + itemCount--)

            if (!episode.isRecognizedNumber || episode.episodeNumber !in deletedEpisodeNumbers) return@map episode

            episode = episode.copy(
                seen = episode.episodeNumber in deletedSeenEpisodeNumbers,
                bookmark = episode.episodeNumber in deletedBookmarkedEpisodeNumbers,
            )

            // Try to to use the fetch date of the original entry to not pollute 'Updates' tab
            deletedEpisodeNumberDateFetchMap[episode.episodeNumber]?.let {
                episode = episode.copy(dateFetch = it)
            }

            reAdded.add(episode)

            episode
        }

        if (removedEpisodes.isNotEmpty()) {
            val toDeleteIds = removedEpisodes.map { it.id }
            episodeRepository.removeEpisodesWithIds(toDeleteIds)
        }

        if (updatedToAdd.isNotEmpty()) {
            updatedToAdd = episodeRepository.addAll(updatedToAdd)
        }

        if (updatedEpisodes.isNotEmpty()) {
            val episodeUpdates = updatedEpisodes.map { it.toEpisodeUpdate() }
            updateEpisode.awaitAll(episodeUpdates)
        }
        updateAnime.awaitUpdateFetchInterval(anime, now, fetchWindow)

        // Set this anime as updated since episodes were changed
        // Note that last_update actually represents last time the episode list changed at all
        updateAnime.awaitUpdateLastUpdate(anime.id)

        val reAddedUrls = reAdded.map { it.url }.toHashSet()

        return updatedToAdd.filterNot { it.url in reAddedUrls }
    }
}

package eu.kanade.tachiyomi.ui.player.loader

import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.ui.player.controls.components.sheets.HosterState
import eu.kanade.tachiyomi.ui.player.controls.components.sheets.getChangedAt
import eu.kanade.tachiyomi.ui.player.utils.DefaultStreamSelector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

class HosterLoader {
    companion object {
        /**
         * Check for the best video from the current hosterState.
         *
         * The first video with the `preferred` attribute is selected, however
         * if no such video is selected the first video with a non-empty url is selected.
         * If there are no viable videos at all, an error is thrown.
         *
         * @return the indices of the hoster & video
         */
        fun selectBestVideo(hosterState: List<HosterState>): Pair<Int, Int> {
            val availableHosters = hosterState.withIndex()
                .filter { (_, state) -> state is HosterState.Ready }

            // Check for first preferred
            val isPreferred: (Pair<Video, Video.State>) -> Boolean = { (v, s) ->
                v.preferred && (s == Video.State.READY || s == Video.State.QUEUE)
            }
            val prefHosterIdx = availableHosters.indexOfFirst {
                (it.value as HosterState.Ready).let { hoster ->
                    hoster.videoList zip hoster.videoState
                }.any(isPreferred)
            }
            if (prefHosterIdx != -1) {
                val videoList = (availableHosters[prefHosterIdx].value as HosterState.Ready).let { hoster ->
                    hoster.videoList zip hoster.videoState
                }
                val prefVideoIdx = videoList.indexOfFirst(isPreferred)
                return availableHosters[prefHosterIdx].index to prefVideoIdx
            }

            // Check for first video (we no longer require videoUrl to be non-empty,
            // because unresolved videos from extensions like Torrent/Stremio
            // intentionally have empty URLs until they are clicked/resolved).
            val firstValid: (Pair<Video, Video.State>) -> Boolean = { (v, s) ->
                s == Video.State.READY || s == Video.State.QUEUE
            }
            val firstAvailableHosterIdx = availableHosters.indexOfFirst {
                (it.value as HosterState.Ready).let { hoster ->
                    hoster.videoList zip hoster.videoState
                }.any(firstValid)
            }
            if (firstAvailableHosterIdx != -1) {
                val videoList = (availableHosters[firstAvailableHosterIdx].value as HosterState.Ready).let { hoster ->
                    hoster.videoList zip hoster.videoState
                }
                val firstVideoIdx = videoList.indexOfFirst(firstValid)
                return availableHosters[firstAvailableHosterIdx].index to firstVideoIdx
            }

            // No success
            return Pair(-1, -1)
        }

        class EarlyReturnException(val video: Video) : Exception()

        /**
         * Return the first loaded and valid "best" video, based on the criteria in the function `selectBestVideo` above.
         *
         * @param source The source for the episode
         * @param hosterList the list of hosters
         * @return the video, or null if no valid video was found
         */
        private const val HOSTER_LOAD_CONCURRENCY = 3

        suspend fun resolveDefaultStream(
            source: AnimeSource,
            hosterList: List<Hoster>,
            defaultSelector: String,
            quickStream: Boolean = false,
        ): Video? {
            if (defaultSelector.isBlank()) return null
            if (quickStream) {
                return resolveQuickStream(source, hosterList, defaultSelector)
            }
            val hosterStates = MutableList<HosterState>(hosterList.size) { HosterState.Idle("") }
            val semaphore = Semaphore(HOSTER_LOAD_CONCURRENCY)
            // Prioritize hosters whose name matches the default selector so we hit early-return immediately
            val prioritizedIndices = hosterList.indices.sortedByDescending { idx ->
                val name = hosterList[idx].hosterName
                if (name.isNotBlank() && defaultSelector.contains(name, ignoreCase = true)) 1 else 0
            }
            return try {
                withContext<Video?>(Dispatchers.IO) {
                    prioritizedIndices.map { hosterIdx ->
                        val hoster = hosterList[hosterIdx]
                        async {
                            val hosterState = semaphore.withPermit {
                                EpisodeLoader.loadHosterVideos(source, hoster)
                            }
                            hosterStates[hosterIdx] = hosterState

                            if (hosterState is HosterState.Ready) {
                                val strictMatches = DefaultStreamSelector.findRankedInHosters(
                                    defaultSelector,
                                    listOf(hosterState),
                                )
                                for ((_, videoIdx) in strictMatches) {
                                    val video = hosterState.videoList.getOrNull(videoIdx) ?: continue
                                    val resolved = getResolvedVideo(source, video)
                                    if (resolved?.videoUrl?.isNotEmpty() == true) {
                                        coroutineContext.cancelChildren()
                                        throw EarlyReturnException(resolved)
                                    }
                                }
                            }
                        }
                    }.awaitAll()

                    val strictRanked = DefaultStreamSelector.findRankedInHosters(defaultSelector, hosterStates)
                    val ranked = strictRanked +
                        DefaultStreamSelector.findRankedInHostersRelaxed(defaultSelector, hosterStates)
                            .filter { it !in strictRanked }

                    for ((hosterIdx, videoIdx) in ranked.distinct()) {
                        val ready = hosterStates[hosterIdx] as? HosterState.Ready ?: continue
                        val video = ready.videoList.getOrNull(videoIdx) ?: continue
                        val resolved = getResolvedVideo(source, video)
                        if (resolved?.videoUrl?.isNotEmpty() == true) {
                            return@withContext resolved
                        }
                    }
                    null
                }
            } catch (e: EarlyReturnException) {
                e.video
            } catch (e: CancellationException) {
                throw e
            }
        }

        suspend fun getBestVideo(
            source: AnimeSource,
            hosterList: List<Hoster>,
            quickStream: Boolean = false,
        ): Video? {
            if (quickStream) {
                return resolveQuickStream(source, hosterList, defaultSelector = "")
            }
            val hosterStates = MutableList<HosterState>(hosterList.size) { HosterState.Idle("") }
            val semaphore = Semaphore(HOSTER_LOAD_CONCURRENCY)

            return try {
                withContext<Video?>(Dispatchers.IO) {
                    hosterList.mapIndexed { hosterIdx, hoster ->
                        async {
                            val hosterState = semaphore.withPermit {
                                EpisodeLoader.loadHosterVideos(source, hoster)
                            }
                            hosterStates[hosterIdx] = hosterState

                            if (hosterState is HosterState.Ready) {
                                val prefIndex = hosterState.videoList.indexOfFirst { it.preferred }
                                if (prefIndex != -1) {
                                    val video = hosterState.videoList[prefIndex]
                                    hosterStates[hosterIdx] =
                                        (hosterStates[hosterIdx] as HosterState.Ready).getChangedAt(
                                            prefIndex,
                                            video,
                                            Video.State.LOAD_VIDEO,
                                        )

                                    val resolvedVideo = getResolvedVideo(source, video)
                                    if (resolvedVideo?.videoUrl?.isNotEmpty() == true) {
                                        coroutineContext.cancelChildren()
                                        throw EarlyReturnException(resolvedVideo)
                                    }

                                    hosterStates[hosterIdx] =
                                        (hosterStates[hosterIdx] as HosterState.Ready).getChangedAt(
                                            prefIndex,
                                            video,
                                            Video.State.ERROR,
                                        )
                                }
                            }
                        }
                    }.awaitAll()

                    var (hosterIdx, videoIdx) = selectBestVideo(hosterStates)
                    while (hosterIdx != -1) {
                        val hosterState = hosterStates[hosterIdx] as HosterState.Ready
                        val video = hosterState.videoList[videoIdx]
                        hosterStates[hosterIdx] =
                            (hosterStates[hosterIdx] as HosterState.Ready).getChangedAt(
                                videoIdx,
                                video,
                                Video.State.LOAD_VIDEO,
                            )

                        val resolvedVideo = getResolvedVideo(source, video)
                        if (resolvedVideo?.videoUrl?.isNotEmpty() == true) {
                            coroutineContext.cancelChildren()
                            return@withContext resolvedVideo
                        }

                        hosterStates[hosterIdx] =
                            (hosterStates[hosterIdx] as HosterState.Ready).getChangedAt(
                                videoIdx,
                                video,
                                Video.State.ERROR,
                            )
                        val newResult = selectBestVideo(hosterStates)
                        hosterIdx = newResult.first
                        videoIdx = newResult.second
                    }

                    coroutineContext.cancelChildren()
                    return@withContext null
                }
            } catch (e: EarlyReturnException) {
                e.video
            } finally {
                // Ensure everything is cleaned up
            }
        }

        /**
         * QuickStream sequential loader: loads ONLY the prioritized server selected in extension
         * settings (index 0 after sortHosters()) first; fallback servers are never fetched unless
         * the prioritized server fails to return a playable video.
         */
        private suspend fun resolveQuickStream(
            source: AnimeSource,
            hosterList: List<Hoster>,
            defaultSelector: String,
        ): Video? {
            if (hosterList.isEmpty()) return null
            val prioritizedIndices = hosterList.indices.sortedBy { idx ->
                when {
                    idx == 0 -> 0
                    defaultSelector.isNotBlank() &&
                        hosterList[idx].hosterName.isNotBlank() &&
                        defaultSelector.contains(hosterList[idx].hosterName, ignoreCase = true) -> 1
                    else -> 2 + idx
                }
            }
            return withContext(Dispatchers.IO) {
                for (hosterIdx in prioritizedIndices) {
                    val hosterState = EpisodeLoader.loadHosterVideos(source, hosterList[hosterIdx])
                    if (hosterState !is HosterState.Ready || hosterState.videoList.isEmpty()) continue

                    val candidateIndices = buildList {
                        if (defaultSelector.isNotBlank()) {
                            DefaultStreamSelector.findRankedInHosters(defaultSelector, listOf(hosterState))
                                .forEach { (_, vIdx) -> add(vIdx) }
                        }
                        hosterState.videoList.forEachIndexed { vIdx, video ->
                            if (video.preferred) add(vIdx)
                        }
                        hosterState.videoList.indices.forEach { add(it) }
                    }.distinct()

                    for (videoIdx in candidateIndices) {
                        val video = hosterState.videoList.getOrNull(videoIdx) ?: continue
                        val resolved = getResolvedVideo(source, video)
                        if (resolved?.videoUrl?.isNotEmpty() == true) {
                            return@withContext resolved
                        }
                    }
                }
                null
            }
        }

        suspend fun getResolvedVideo(source: AnimeSource?, video: Video): Video? {
            val resolvedVideo = if (source is AnimeHttpSource && !video.initialized) {
                try {
                    source.resolveVideo(video)
                } catch (e: Exception) {
                    if (e is CancellationException) {
                        throw e
                    }

                    null
                }
            } else {
                video
            }

            return resolvedVideo?.copy(initialized = true)
        }
    }
}

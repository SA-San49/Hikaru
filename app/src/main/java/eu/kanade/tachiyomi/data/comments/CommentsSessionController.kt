package eu.kanade.tachiyomi.data.comments

import android.net.Uri
import androidx.compose.runtime.Immutable
import eu.kanade.tachiyomi.data.comments.model.CommentAttachment
import eu.kanade.tachiyomi.data.comments.model.CommentEpisodeOption
import eu.kanade.tachiyomi.data.comments.model.CommentFilterState
import eu.kanade.tachiyomi.data.comments.model.CommentSort
import eu.kanade.tachiyomi.data.comments.model.CommentThreadUi
import eu.kanade.tachiyomi.data.comments.model.DantotsuComment
import eu.kanade.tachiyomi.data.comments.model.DantotsuUser
import eu.kanade.tachiyomi.data.comments.model.ResolvedCommentMedia
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.ui.anime.track.TrackItem
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.anime.model.Anime
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

enum class CommentAuthStep {
    CHECKING,
    NEEDS_ANILIST_LOGIN,
    READY_TO_EXCHANGE,
    NEEDS_RULES_ACCEPTANCE,
    BANNED,
    READY,
}

@Immutable
data class CommentsUiState(
    val isOpen: Boolean = false,
    val authStep: CommentAuthStep = CommentAuthStep.CHECKING,
    val authError: String? = null,
    val currentUser: DantotsuUser? = null,
    val resolvedMedia: ResolvedCommentMedia? = null,
    val isResolvingMedia: Boolean = false,
    val mediaResolveFailed: Boolean = false,
    val isLoadingFeed: Boolean = false,
    val isLoadingMore: Boolean = false,
    val feedError: String? = null,
    val threads: ImmutableList<CommentThreadUi> = persistentListOf(),
    val page: Int = 1,
    val totalPages: Int = 1,
    // ANZ -->
    val hasMorePages: Boolean = false,
    val isCountExact: Boolean = false,
    val loadMoreError: String? = null,
    // ANZ <--
    val filter: CommentFilterState = CommentFilterState(),
    val episodeOptions: ImmutableList<CommentEpisodeOption> = persistentListOf(),
    val currentWatchingEpisode: Int? = null,
    val replyingTo: DantotsuComment? = null,
    val editingComment: DantotsuComment? = null,
    val attachments: ImmutableList<CommentAttachment> = persistentListOf(),
    val isSubmitting: Boolean = false,
    val pendingWarning: CommentProfanityFilter.PreSubmitWarning? = null,
    val pendingSubmitText: String? = null,
    val statusMessage: String? = null,
    val scrollToTopNonce: Int = 0,
    // ANZ -->
    val composerEpisodeTag: Int? = null,
    val composerClearNonce: Int = 0,
    val composerRestoreText: String? = null,
    val composerRestoreNonce: Int = 0,
    val recentGifs: ImmutableList<KlipyGifItem> = persistentListOf(),
    val favoriteGifs: ImmutableList<KlipyGifItem> = persistentListOf(),
    // ANZ <--
)

// ANZ -->
// ANZ <--
@Suppress("TooManyFunctions")
class CommentsSessionController(
    private val scope: CoroutineScope,
    private val api: DantotsuCommentsApi,
    private val prefs: CommentsPreferences,
    private val mediaResolver: CommentMediaResolver,
    private val imageUploader: CommentImageUploader,
    private val klipyGifClient: KlipyGifClient,
    private val trackerManager: TrackerManager,
) {

    private val feedLoader = CommentFeedLoader(api, prefs, trackerManager)

    private val _state = MutableStateFlow(
        CommentsUiState(
            filter = CommentFilterState(blurProfanity = prefs.blurProfanity().get()),
            recentGifs = prefs.loadRecentGifs().map { it.toGifItem() }.toImmutableList(),
            favoriteGifs = prefs.loadFavoriteGifs().map { it.toGifItem() }.toImmutableList(),
        ),
    )
    val state: StateFlow<CommentsUiState> = _state.asStateFlow()

    private var currentAnime: Anime? = null
    private var currentTrackItems: List<TrackItem> = emptyList()
    private var loadJob: Job? = null

    // ANZ -->
    private var loadMoreJob: Job? = null
    private var exhaustedEpisodeTags: Set<Int> = emptySet()
    private var hasExplicitComposerTag: Boolean = false
    private val feedCache = ConcurrentHashMap<FeedCacheKey, FeedCacheEntry>()
    private var lastUserVerifiedAtMs: Long = 0L

    // ANZ <--
    private val nextOptimisticId = AtomicLong(-1L)

    private data class FeedCacheKey(
        val mediaId: Long,
        val sort: CommentSort,
        val episodes: List<Int>,
    )

    private data class FeedCacheEntry(
        val result: CommentPageFetchResult,
        val cachedAtMs: Long,
    )

    fun open(
        anime: Anime,
        trackItems: List<TrackItem>,
        episodeOptions: List<CommentEpisodeOption>,
        currentEpisode: Int?,
    ) {
        // ANZ -->
        val switchingAnime = currentAnime?.id != anime.id
        if (switchingAnime) {
            exhaustedEpisodeTags = emptySet()
            hasExplicitComposerTag = false
        }
        // ANZ <--
        currentAnime = anime
        currentTrackItems = trackItems
        _state.update {
            // ANZ -->
            val base = if (switchingAnime) {
                it.copy(
                    resolvedMedia = null,
                    threads = persistentListOf(),
                    page = 1,
                    totalPages = 1,
                    hasMorePages = false,
                    isCountExact = false,
                    replyingTo = null,
                    editingComment = null,
                    attachments = persistentListOf(),
                    composerEpisodeTag = null,
                    composerRestoreText = null,
                )
            } else {
                it
            }
            base.copy(
                isOpen = true,
                authError = null,
                feedError = null,
                loadMoreError = null,
                mediaResolveFailed = false,
                episodeOptions = episodeOptions.toImmutableList(),
                currentWatchingEpisode = currentEpisode,
                filter = it.filter.copy(blurProfanity = prefs.blurProfanity().get()),
                recentGifs = prefs.loadRecentGifs().map { g -> g.toGifItem() }.toImmutableList(),
                favoriteGifs = prefs.loadFavoriteGifs().map { g -> g.toGifItem() }.toImmutableList(),
            )
            // ANZ <--
        }
        evaluateSessionAndLoad(skipResolveIfReady = !switchingAnime && _state.value.resolvedMedia != null)
    }

    fun close() {
        _state.update {
            it.copy(
                isOpen = false,
                pendingWarning = null,
                pendingSubmitText = null,
                statusMessage = null,
                // ANZ -->
                composerRestoreText = null,
                // ANZ <--
            )
        }
    }

    fun syncAnilistAuth() {
        val anilistToken = feedLoader.loadAnilistAccessToken()
        if (anilistToken.isNullOrBlank()) {
            _state.update { it.copy(authStep = CommentAuthStep.NEEDS_ANILIST_LOGIN, authError = null) }
            return
        }
        scope.launch {
            _state.update { it.copy(authStep = CommentAuthStep.CHECKING, authError = null) }
            runCatching {
                val auth = api.authenticate(anilistToken)
                prefs.saveSession(auth.authToken, auth.user)
                auth.user
            }.onSuccess { user ->
                applyAuthenticatedUser(user)
            }.onFailure { err ->
                logcat(LogPriority.ERROR, err)
                _state.update {
                    it.copy(
                        authStep = CommentAuthStep.READY_TO_EXCHANGE,
                        authError = err.message ?: "Failed to connect to comment server.",
                    )
                }
            }
        }
    }

    fun acceptRules() {
        prefs.markRulesAccepted()
        _state.update { it.copy(authStep = CommentAuthStep.READY) }
        resolveMediaAndLoadFirstPage()
    }

    fun refreshFeed() {
        if (_state.value.authStep != CommentAuthStep.READY) {
            evaluateSessionAndLoad(forceRefresh = true)
        } else {
            _state.value.resolvedMedia?.mediaId?.let(::invalidateFeedCache)
            resolveMediaAndLoadFirstPage(
                skipResolve = _state.value.resolvedMedia != null,
                forceRefresh = true,
            )
        }
    }

    // ANZ -->
    fun loadNextPage() {
        val snapshot = _state.value
        if (snapshot.isLoadingFeed || snapshot.isLoadingMore || snapshot.loadMoreError != null) return
        if (!snapshot.hasMorePages || snapshot.page >= snapshot.totalPages) return
        val mediaId = snapshot.resolvedMedia?.mediaId ?: return
        val token = prefs.authToken().get().takeIf { it.isNotBlank() } ?: return
        val nextPage = snapshot.page + 1

        loadMoreJob?.cancel()
        loadMoreJob = scope.launch {
            _state.update { it.copy(isLoadingMore = true, loadMoreError = null) }
            runCatching {
                feedLoader.fetchPageWithFilter(
                    token = token,
                    mediaId = mediaId,
                    page = nextPage,
                    filter = snapshot.filter,
                    exhaustedTags = exhaustedEpisodeTags,
                )
            }.onSuccess { result ->
                val latest = _state.value
                if (latest.resolvedMedia?.mediaId != mediaId ||
                    latest.filter.sort != snapshot.filter.sort ||
                    latest.filter.selectedEpisodes != snapshot.filter.selectedEpisodes
                ) {
                    return@onSuccess
                }
                exhaustedEpisodeTags = result.perTagExhausted
                val isClientSideFiltered =
                    snapshot.filter.selectedEpisodes.size > CommentFeedLoader.MAX_DIRECT_MULTI_TAG_REQUESTS
                val visibleComments = result.comments.filterNot { it.isDeleted }
                val merged = (latest.threads + visibleComments.map { CommentThreadUi(comment = it) })
                    .distinctBy { it.comment.commentId }
                    .toImmutableList()
                val hasNewItems = merged.size > latest.threads.size
                val allDeletedOnPage = result.comments.isNotEmpty() && visibleComments.isEmpty()
                if (visibleComments.isEmpty() || !hasNewItems) {
                    if ((isClientSideFiltered || allDeletedOnPage) && result.hasMore) {
                        _state.update {
                            it.copy(
                                isLoadingMore = false,
                                page = nextPage,
                                totalPages = result.totalPages.coerceAtLeast(nextPage),
                                hasMorePages = true,
                                isCountExact = false,
                                loadMoreError = null,
                            )
                        }
                    } else {
                        _state.update {
                            it.copy(
                                isLoadingMore = false,
                                hasMorePages = false,
                                isCountExact = !isClientSideFiltered,
                                totalPages = snapshot.page,
                                loadMoreError = null,
                            )
                        }
                    }
                } else {
                    _state.update {
                        it.copy(
                            isLoadingMore = false,
                            threads = merged,
                            page = nextPage,
                            totalPages = result.totalPages.coerceAtLeast(nextPage),
                            hasMorePages = result.hasMore,
                            isCountExact = !result.hasMore && !isClientSideFiltered,
                            loadMoreError = null,
                        )
                    }
                }
            }.onFailure { err ->
                handleApiError(err, isInitialLoad = false)
            }
        }
    }

    fun retryLoadMore() {
        _state.update { it.copy(loadMoreError = null) }
        loadNextPage()
    }

    fun loadReplies(parentCommentId: Long, loadNextPage: Boolean = false) {
        val current = _state.value.threads.firstOrNull { it.comment.commentId == parentCommentId } ?: return
        if (!loadNextPage && current.repliesExpanded) {
            updateThread(parentCommentId) { it.copy(repliesExpanded = false) }
            return
        }
        if (current.isLoadingReplies) return
        if (!loadNextPage && current.replies.isNotEmpty()) {
            updateThread(parentCommentId) { it.copy(repliesExpanded = true) }
            return
        }
        val targetPage = if (loadNextPage) {
            if (current.repliesPage >= current.repliesTotalPages) return
            current.repliesPage + 1
        } else {
            1
        }
        loadRepliesPage(parentCommentId, page = targetPage)
    }

    fun retryReplies(parentCommentId: Long) {
        val current = _state.value.threads.firstOrNull { it.comment.commentId == parentCommentId } ?: return
        if (current.isLoadingReplies) return
        val targetPage = if (current.replies.isEmpty()) 1 else current.repliesPage + 1
        loadRepliesPage(parentCommentId, page = targetPage)
    }

    fun applyFilter(sort: CommentSort, selectedEpisodes: List<Int>, blurProfanity: Boolean) {
        prefs.blurProfanity().set(blurProfanity)
        val normalizedEpisodes = selectedEpisodes.distinct().sorted().toImmutableList()
        val prev = _state.value.filter
        val episodesChanged = prev.selectedEpisodes != normalizedEpisodes
        val needsReload = prev.sort != sort || episodesChanged
        _state.update {
            val nextComposerTag = if (episodesChanged && !hasExplicitComposerTag) {
                normalizedEpisodes.singleOrNull()
            } else {
                it.composerEpisodeTag
            }
            it.copy(
                filter = it.filter.copy(
                    sort = sort,
                    selectedEpisodes = normalizedEpisodes,
                    blurProfanity = blurProfanity,
                ),
                composerEpisodeTag = nextComposerTag,
            )
        }
        if (needsReload && _state.value.authStep == CommentAuthStep.READY) {
            resolveMediaAndLoadFirstPage(skipResolve = _state.value.resolvedMedia != null)
        }
    }
    // ANZ <--

    fun setSearchQuery(query: String) {
        _state.update { it.copy(filter = it.filter.copy(searchQuery = query.trim())) }
    }

    suspend fun searchMediaCandidates(query: String): List<ResolvedCommentMedia> {
        return mediaResolver.searchCandidates(query)
    }

    fun selectMediaOverride(media: ResolvedCommentMedia) {
        val anime = currentAnime ?: return
        mediaResolver.saveManualOverride(anime.id, media)
        invalidateFeedCache(media.mediaId)
        _state.update {
            it.copy(
                resolvedMedia = media.copy(isManualOverride = true),
                mediaResolveFailed = false,
            )
        }
        resolveMediaAndLoadFirstPage(skipResolve = true)
    }

    fun vote(commentId: Long, targetVote: Int) {
        if (commentId <= 0L) return
        val token = prefs.authToken().get().takeIf { it.isNotBlank() } ?: return
        val prevThreads = _state.value.threads
        val prevVote = CommentThreadMutations.findComment(prevThreads, commentId)?.userVoteType ?: DantotsuComment.VOTE_NONE
        val finalVote = if (prevVote == targetVote) DantotsuComment.VOTE_NONE else targetVote

        _state.update { state ->
            state.copy(threads = CommentThreadMutations.applyVote(state.threads, commentId, prevVote, finalVote))
        }

        scope.launch {
            runCatching {
                api.vote(token, commentId, finalVote)
            }.onFailure { err ->
                logcat(LogPriority.WARN, err)
                _state.update {
                    it.copy(
                        threads = prevThreads,
                        statusMessage = err.message ?: "Failed to update vote.",
                    )
                }
            }
        }
    }

    fun setComposerContext(
        replyingTo: DantotsuComment? = null,
        editingComment: DantotsuComment? = null,
    ) {
        if ((replyingTo != null && replyingTo.commentId <= 0L) ||
            (editingComment != null && editingComment.commentId <= 0L)
        ) {
            return
        }
        _state.update { it.copy(replyingTo = replyingTo, editingComment = editingComment) }
    }

    // ANZ -->
    fun setComposerEpisodeTag(tag: Int?) {
        hasExplicitComposerTag = tag != null
        _state.update { it.copy(composerEpisodeTag = tag) }
    }

    fun attachImageUri(uri: Uri) {
        val id = UUID.randomUUID().toString()
        val placeholder = CommentAttachment(
            id = id,
            fileName = "Image",
            mimeType = "image/*",
            previewUri = uri,
            isUploading = true,
        )
        _state.update { it.copy(attachments = (it.attachments + placeholder).toImmutableList()) }
        uploadAttachment(id, uri)
    }

    fun retryAttachmentUpload(id: String) {
        val target = _state.value.attachments.firstOrNull { it.id == id } ?: return
        if (target.isUploading) return
        val uri = target.previewUri ?: return
        _state.update { state ->
            state.copy(
                attachments = state.attachments.map { att ->
                    if (att.id == id) att.copy(isUploading = true, errorMessage = null) else att
                }.toImmutableList(),
            )
        }
        uploadAttachment(id, uri)
    }

    private fun uploadAttachment(id: String, uri: Uri) {
        scope.launch {
            val result = imageUploader.uploadFromUri(uri)
            _state.update { state ->
                val updated = state.attachments.map { att ->
                    if (att.id != id) {
                        att
                    } else {
                        result.fold(
                            onSuccess = { url ->
                                att.copy(uploadedUrl = url, isUploading = false, errorMessage = null)
                            },
                            onFailure = { err ->
                                att.copy(isUploading = false, errorMessage = err.message ?: "Upload failed")
                            },
                        )
                    }
                }.toImmutableList()
                state.copy(
                    attachments = updated,
                    statusMessage = result.exceptionOrNull()?.message ?: state.statusMessage,
                )
            }
        }
    }
    // ANZ <--

    fun attachGifUrl(url: String) {
        val trimmed = url.trim()
        if (!trimmed.startsWith("https://") && !trimmed.startsWith("http://")) return
        val attachment = CommentAttachment(
            id = UUID.randomUUID().toString(),
            fileName = "GIF",
            mimeType = "image/gif",
            previewUri = Uri.parse(trimmed),
            uploadedUrl = trimmed,
            markdownAlt = "gif",
            isUploading = false,
        )
        _state.update { it.copy(attachments = (it.attachments + attachment).toImmutableList()) }
    }

    suspend fun searchGifs(query: String): Result<List<KlipyGifItem>> {
        return klipyGifClient.loadGifs(query)
    }

    suspend fun searchGifsCatalog(request: GifSearchRequest): Result<GifSearchPage> {
        return klipyGifClient.searchCatalog(request)
    }

    suspend fun loadGifSuggestions(query: String): List<String> {
        return klipyGifClient.loadSuggestions(query)
    }

    fun selectGifItem(item: KlipyGifItem) {
        attachGifUrl(item.url)
        val updated = prefs.recordRecentGif(item.toSavedEntry()).map { it.toGifItem() }.toImmutableList()
        _state.update { it.copy(recentGifs = updated) }
    }

    fun toggleFavoriteGif(item: KlipyGifItem) {
        val updated = prefs.toggleFavoriteGif(item.toSavedEntry()).map { it.toGifItem() }.toImmutableList()
        _state.update { it.copy(favoriteGifs = updated) }
    }

    fun removeAttachment(id: String) {
        _state.update { state ->
            state.copy(attachments = state.attachments.filterNot { it.id == id }.toImmutableList())
        }
    }

    fun submit(rawText: String, bypassWarning: Boolean = false) {
        val snapshot = _state.value
        if (snapshot.isSubmitting) return
        if (snapshot.attachments.any { it.isUploading }) {
            _state.update { it.copy(statusMessage = "Please wait for image upload to finish.") }
            return
        }
        // ANZ -->
        if (snapshot.attachments.any { it.errorMessage != null }) {
            _state.update { it.copy(statusMessage = "Remove or retry failed image attachments before posting.") }
            return
        }
        // ANZ <--

        val combinedContent = CommentThreadMutations.buildFinalContent(rawText, snapshot.attachments)
        if (combinedContent.isBlank()) return

        if (!bypassWarning) {
            val warning = CommentProfanityFilter.inspectBeforeSubmit(combinedContent)
            if (warning.hasAnyIssue) {
                _state.update {
                    it.copy(
                        pendingWarning = warning,
                        pendingSubmitText = rawText,
                    )
                }
                return
            }
        }

        val token = prefs.authToken().get().takeIf { it.isNotBlank() } ?: return
        val user = snapshot.currentUser ?: return
        val mediaId = snapshot.resolvedMedia?.mediaId ?: return
        val editing = snapshot.editingComment
        // ANZ -->
        val prevAttachments = snapshot.attachments
        val prevReplyingTo = snapshot.replyingTo
        val prevTag = snapshot.composerEpisodeTag
        val prevWasExplicitTag = hasExplicitComposerTag
        // ANZ <--

        if (editing != null) {
            scope.launch {
                _state.update {
                    it.copy(
                        isSubmitting = true,
                        pendingWarning = null,
                        pendingSubmitText = null,
                    )
                }
                runCatching {
                    api.editComment(token, editing.commentId, combinedContent)
                }.onSuccess {
                    invalidateFeedCache(mediaId)
                    _state.update { state ->
                        state.copy(
                            isSubmitting = false,
                            editingComment = null,
                            attachments = persistentListOf(),
                            // ANZ -->
                            composerClearNonce = state.composerClearNonce + 1,
                            composerRestoreText = null,
                            // ANZ <--
                            threads = CommentThreadMutations.updateContent(
                                state.threads,
                                editing.commentId,
                                combinedContent,
                            ),
                        )
                    }
                }.onFailure { err ->
                    _state.update {
                        it.copy(isSubmitting = false, statusMessage = err.message ?: "Failed to edit comment.")
                    }
                }
            }
            return
        }

        // ANZ -->
        // Keep 2-level YouTube threading: replies to a nested reply anchor to its root parent
        val rootParentId = prevReplyingTo?.let { it.parentCommentId ?: it.commentId }
        val activeTag = prevTag ?: CommentThreadMutations.extractEpisodeTag(combinedContent)
        val optimisticId = nextOptimisticId.getAndDecrement()
        val optimisticComment = DantotsuComment(
            commentId = optimisticId,
            userId = user.userId,
            mediaId = mediaId,
            parentCommentId = rootParentId,
            content = combinedContent,
            timestamp = Instant.now().toString(),
            tag = activeTag,
            username = user.username,
            profilePictureUrl = user.profilePictureUrl,
            isMod = user.isMod,
            isAdmin = user.isAdmin,
            totalVotes = user.totalVotes,
        )

        hasExplicitComposerTag = false

        // Insert optimistically right away (TikTok/YouTube/Discord feel) with no full-feed reload.
        _state.update { state ->
            val updatedThreads = if (rootParentId != null) {
                CommentThreadMutations.appendReply(state.threads, rootParentId, optimisticComment)
            } else {
                (listOf(CommentThreadUi(comment = optimisticComment)) + state.threads)
                    .distinctBy { it.comment.commentId }
                    .toImmutableList()
            }
            state.copy(
                replyingTo = null,
                attachments = persistentListOf(),
                composerEpisodeTag = state.filter.selectedEpisodes.singleOrNull(),
                pendingWarning = null,
                pendingSubmitText = null,
                composerClearNonce = state.composerClearNonce + 1,
                composerRestoreText = null,
                threads = updatedThreads,
                scrollToTopNonce = if (rootParentId == null) state.scrollToTopNonce + 1 else state.scrollToTopNonce,
            )
        }

        scope.launch {
            runCatching {
                api.postComment(
                    authToken = token,
                    userId = user.userId,
                    mediaId = mediaId,
                    content = combinedContent,
                    tag = activeTag,
                    parentCommentId = rootParentId,
                )
            }.onSuccess { created ->
                invalidateFeedCache(mediaId)
                if (created != null) {
                    val confirmed = created.copy(
                        username = created.username?.takeIf { it.isNotBlank() } ?: user.username,
                        profilePictureUrl = created.profilePictureUrl ?: user.profilePictureUrl,
                        tag = created.tag ?: activeTag,
                        isMod = if (created.isMod != 0) created.isMod else user.isMod,
                        isAdmin = if (created.isAdmin != 0) created.isAdmin else user.isAdmin,
                        totalVotes = if (created.totalVotes != 0) created.totalVotes else user.totalVotes,
                    )
                    _state.update { state ->
                        state.copy(
                            threads = CommentThreadMutations.replaceOptimisticComment(
                                state.threads,
                                optimisticId,
                                confirmed,
                            ),
                        )
                    }
                }
            }.onFailure { err ->
                hasExplicitComposerTag = prevWasExplicitTag
                _state.update { state ->
                    state.copy(
                        threads = CommentThreadMutations.removeOptimisticComment(state.threads, optimisticId),
                        composerRestoreText = rawText,
                        composerRestoreNonce = state.composerRestoreNonce + 1,
                        attachments = prevAttachments,
                        replyingTo = prevReplyingTo,
                        composerEpisodeTag = prevTag,
                        statusMessage = err.message ?: "Failed to post comment.",
                    )
                }
            }
        }
        // ANZ <--
    }

    // ANZ -->
    fun clearStatusMessage() {
        _state.update { it.copy(statusMessage = null) }
    }
    // ANZ <--

    fun clearTransientAlerts() {
        _state.update { it.copy(pendingWarning = null, pendingSubmitText = null, statusMessage = null) }
    }

    fun deleteComment(commentId: Long) {
        if (commentId <= 0L) return
        val token = prefs.authToken().get().takeIf { it.isNotBlank() } ?: return
        scope.launch {
            runCatching {
                api.deleteComment(token, commentId)
            }.onSuccess {
                _state.value.resolvedMedia?.mediaId?.let(::invalidateFeedCache)
                _state.update { state ->
                    state.copy(threads = CommentThreadMutations.markDeleted(state.threads, commentId))
                }
            }.onFailure { err ->
                _state.update { it.copy(statusMessage = err.message ?: "Failed to delete comment.") }
            }
        }
    }

    // ANZ -->
    fun banUser(userId: String, username: String? = null) {
        val targetId = userId.trim()
        if (targetId.isBlank()) return
        val token = prefs.authToken().get().takeIf { it.isNotBlank() } ?: return
        scope.launch {
            runCatching {
                api.banUser(token, targetId)
            }.onSuccess {
                _state.value.resolvedMedia?.mediaId?.let(::invalidateFeedCache)
                val label = username?.takeIf { it.isNotBlank() }?.let { "@$it" } ?: "User"
                _state.update { it.copy(statusMessage = "$label banned.") }
            }.onFailure { err ->
                _state.update { it.copy(statusMessage = err.message ?: "Failed to ban user.") }
            }
        }
    }
    // ANZ <--

    fun reportComment(comment: DantotsuComment) {
        if (comment.commentId <= 0L) return
        val token = prefs.authToken().get().takeIf { it.isNotBlank() } ?: return
        val reporter = _state.value.currentUser?.username ?: return
        val mediaName = _state.value.resolvedMedia?.title ?: currentAnime?.title ?: "Unknown"
        scope.launch {
            runCatching {
                api.reportComment(
                    authToken = token,
                    commentId = comment.commentId,
                    username = comment.resolvedUsername,
                    mediaName = mediaName,
                    reporter = reporter,
                    reportedId = comment.userId,
                )
            }.onSuccess {
                _state.update { it.copy(statusMessage = "Comment reported.") }
            }.onFailure { err ->
                _state.update { it.copy(statusMessage = err.message ?: "Failed to report comment.") }
            }
        }
    }

    private fun evaluateSessionAndLoad(
        skipResolveIfReady: Boolean = false,
        forceRefresh: Boolean = false,
    ) {
        val cachedToken = prefs.authToken().get()
        val cachedUser = prefs.loadCachedUser()
        if (cachedToken.isNotBlank() && cachedUser != null) {
            applyAuthenticatedUser(
                user = cachedUser,
                skipResolve = skipResolveIfReady,
                forceRefresh = forceRefresh,
            )
            val now = System.currentTimeMillis()
            if (forceRefresh || now - lastUserVerifiedAtMs >= USER_VERIFY_INTERVAL_MS) {
                lastUserVerifiedAtMs = now
                scope.launch {
                    runCatching { api.getCurrentUser(cachedToken) }
                        .onSuccess { fresh ->
                            prefs.saveUser(fresh)
                            if (fresh.banned) {
                                _state.update { it.copy(currentUser = fresh, authStep = CommentAuthStep.BANNED) }
                            } else {
                                _state.update { it.copy(currentUser = fresh) }
                            }
                        }
                        .onFailure { err ->
                            if (err is DantotsuUnauthorizedException) {
                                lastUserVerifiedAtMs = 0L
                                prefs.clearSession()
                                syncAnilistAuth()
                            }
                        }
                }
            }
            return
        }

        val anilistToken = feedLoader.loadAnilistAccessToken()
        if (anilistToken.isNullOrBlank()) {
            _state.update { it.copy(authStep = CommentAuthStep.NEEDS_ANILIST_LOGIN) }
        } else {
            syncAnilistAuth()
        }
    }

    private fun applyAuthenticatedUser(
        user: DantotsuUser,
        skipResolve: Boolean = false,
        forceRefresh: Boolean = false,
    ) {
        val step = when {
            user.banned -> CommentAuthStep.BANNED
            !prefs.hasAcceptedCurrentRules() -> CommentAuthStep.NEEDS_RULES_ACCEPTANCE
            else -> CommentAuthStep.READY
        }
        _state.update { it.copy(currentUser = user, authStep = step) }
        if (step == CommentAuthStep.READY) {
            resolveMediaAndLoadFirstPage(skipResolve = skipResolve, forceRefresh = forceRefresh)
        }
    }

    private fun resolveMediaAndLoadFirstPage(
        skipResolve: Boolean = false,
        forceRefresh: Boolean = false,
    ) {
        val anime = currentAnime ?: return
        loadJob?.cancel()
        loadMoreJob?.cancel()
        exhaustedEpisodeTags = emptySet()
        loadJob = scope.launch {
            val resolved = if (skipResolve && _state.value.resolvedMedia != null) {
                _state.value.resolvedMedia
            } else {
                _state.update {
                    it.copy(
                        isResolvingMedia = true,
                        isLoadingFeed = true,
                        isLoadingMore = false,
                        mediaResolveFailed = false,
                        feedError = null,
                        loadMoreError = null,
                    )
                }
                mediaResolver.resolve(anime, currentTrackItems)
            }
            if (resolved == null) {
                _state.update {
                    it.copy(
                        isResolvingMedia = false,
                        isLoadingFeed = false,
                        mediaResolveFailed = true,
                        resolvedMedia = null,
                        hasMorePages = false,
                        isCountExact = false,
                    )
                }
                return@launch
            }
            _state.update { it.copy(isResolvingMedia = false, resolvedMedia = resolved) }
            val token = prefs.authToken().get()
            if (token.isBlank()) {
                _state.update { it.copy(isLoadingFeed = false, authStep = CommentAuthStep.NEEDS_ANILIST_LOGIN) }
                return@launch
            }
            val activeFilter = _state.value.filter
            val isClientSideFiltered =
                activeFilter.selectedEpisodes.size > CommentFeedLoader.MAX_DIRECT_MULTI_TAG_REQUESTS
            val cacheKey = FeedCacheKey(resolved.mediaId, activeFilter.sort, activeFilter.selectedEpisodes)
            val cached = if (forceRefresh) null else feedCache[cacheKey]
            val now = System.currentTimeMillis()
            if (cached != null && now - cached.cachedAtMs < FEED_CACHE_STALE_MS) {
                val isFresh = now - cached.cachedAtMs < FEED_CACHE_FRESH_MS
                exhaustedEpisodeTags = cached.result.perTagExhausted
                _state.update {
                    it.copy(
                        isLoadingFeed = !isFresh,
                        threads = cached.result.comments
                            .filterNot { c -> c.isDeleted }
                            .map { c -> CommentThreadUi(comment = c) }
                            .toImmutableList(),
                        page = 1,
                        totalPages = cached.result.totalPages.coerceAtLeast(1),
                        hasMorePages = cached.result.hasMore,
                        isCountExact = !cached.result.hasMore && !isClientSideFiltered,
                        feedError = null,
                        loadMoreError = null,
                        scrollToTopNonce = it.scrollToTopNonce + 1,
                    )
                }
                if (isFresh) return@launch
            } else {
                _state.update {
                    it.copy(
                        isLoadingFeed = true,
                        isLoadingMore = false,
                        feedError = null,
                        loadMoreError = null,
                    )
                }
            }

            runCatching {
                feedLoader.fetchPageWithFilter(token, resolved.mediaId, page = 1, filter = activeFilter)
            }.onSuccess { result ->
                if (feedCache.size >= MAX_FEED_CACHE_ENTRIES) {
                    feedCache.clear()
                }
                feedCache[cacheKey] = FeedCacheEntry(result = result, cachedAtMs = System.currentTimeMillis())
                exhaustedEpisodeTags = result.perTagExhausted
                _state.update {
                    it.copy(
                        isLoadingFeed = false,
                        threads = result.comments
                            .filterNot { c -> c.isDeleted }
                            .map { c -> CommentThreadUi(comment = c) }
                            .toImmutableList(),
                        page = 1,
                        totalPages = result.totalPages.coerceAtLeast(1),
                        hasMorePages = result.hasMore,
                        isCountExact = !result.hasMore && !isClientSideFiltered,
                        loadMoreError = null,
                        scrollToTopNonce = it.scrollToTopNonce + 1,
                    )
                }
            }.onFailure { err ->
                if (cached != null) {
                    _state.update { it.copy(isLoadingFeed = false) }
                } else {
                    handleApiError(err, isInitialLoad = true)
                }
            }
        }
    }

    private fun invalidateFeedCache(mediaId: Long) {
        feedCache.keys.removeAll { it.mediaId == mediaId }
    }

    // ANZ -->
    private fun loadRepliesPage(parentCommentId: Long, page: Int) {
        val token = prefs.authToken().get().takeIf { it.isNotBlank() } ?: return
        scope.launch {
            updateThread(parentCommentId) {
                it.copy(repliesExpanded = true, isLoadingReplies = true, repliesError = null)
            }
            runCatching {
                api.getReplies(token, parentCommentId, page)
            }.onSuccess { res ->
                val visibleReplies = res.comments.filterNot { it.isDeleted }
                updateThread(parentCommentId) { thread ->
                    if (res.comments.isEmpty()) {
                        thread.copy(
                            repliesExpanded = true,
                            isLoadingReplies = false,
                            repliesPage = page,
                            repliesTotalPages = page,
                            repliesError = null,
                            repliesExhausted = true,
                        )
                    } else {
                        val combined = (if (page == 1) visibleReplies else thread.replies + visibleReplies)
                            .distinctBy { it.commentId }
                            .toImmutableList()
                        val hasNewReplies = page == 1 || combined.size > thread.replies.size
                        val hasMoreOnServer = page < res.totalPages
                        val resolvedTotal = if (hasNewReplies || hasMoreOnServer) {
                            res.totalPages.coerceAtLeast(page)
                        } else {
                            page
                        }
                        thread.copy(
                            replies = combined,
                            repliesExpanded = true,
                            isLoadingReplies = false,
                            repliesPage = page,
                            repliesTotalPages = resolvedTotal,
                            repliesError = null,
                            repliesExhausted = (!hasNewReplies && !hasMoreOnServer) || page >= resolvedTotal,
                        )
                    }
                }
            }.onFailure { err ->
                if (err is DantotsuApiException && err.isNotFound) {
                    updateThread(parentCommentId) { thread ->
                        thread.copy(
                            repliesExpanded = true,
                            isLoadingReplies = false,
                            repliesPage = page,
                            repliesTotalPages = page,
                            repliesError = null,
                            repliesExhausted = true,
                        )
                    }
                } else {
                    updateThread(parentCommentId) {
                        it.copy(
                            isLoadingReplies = false,
                            repliesError = err.message?.takeIf { msg -> msg.isNotBlank() }
                                ?: "Failed to load replies.",
                        )
                    }
                }
            }
        }
    }

    private fun handleApiError(err: Throwable, isInitialLoad: Boolean) {
        logcat(LogPriority.ERROR, err)
        if (err is DantotsuUnauthorizedException) {
            prefs.clearSession()
            _state.update {
                it.copy(
                    isLoadingFeed = false,
                    isLoadingMore = false,
                    authStep = CommentAuthStep.READY_TO_EXCHANGE,
                    authError = "Session expired. Reconnecting…",
                )
            }
            syncAnilistAuth()
            return
        }
        _state.update {
            if (isInitialLoad) {
                it.copy(
                    isLoadingFeed = false,
                    isLoadingMore = false,
                    feedError = err.message?.takeIf { msg -> msg.isNotBlank() } ?: "Failed to load comments.",
                )
            } else {
                it.copy(
                    isLoadingFeed = false,
                    isLoadingMore = false,
                    loadMoreError = err.message?.takeIf { msg -> msg.isNotBlank() }
                        ?: "Couldn't load more comments.",
                )
            }
        }
    }
    // ANZ <--

    private fun updateThread(parentId: Long, transform: (CommentThreadUi) -> CommentThreadUi) {
        _state.update { state ->
            state.copy(
                threads = state.threads.map { thread ->
                    if (thread.comment.commentId == parentId) transform(thread) else thread
                }.toImmutableList(),
            )
        }
    }

    companion object {
        private const val FEED_CACHE_FRESH_MS = 90_000L
        private const val FEED_CACHE_STALE_MS = 600_000L
        private const val USER_VERIFY_INTERVAL_MS = 300_000L
        private const val MAX_FEED_CACHE_ENTRIES = 24
    }
}

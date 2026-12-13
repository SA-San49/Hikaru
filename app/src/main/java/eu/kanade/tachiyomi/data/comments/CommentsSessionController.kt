package eu.kanade.tachiyomi.data.comments

import android.net.Uri
import androidx.compose.runtime.Immutable
import eu.kanade.tachiyomi.data.comments.model.CommentAttachment
import eu.kanade.tachiyomi.data.comments.model.CommentEpisodeOption
import eu.kanade.tachiyomi.data.comments.model.CommentFilterState
import eu.kanade.tachiyomi.data.comments.model.CommentItem
import eu.kanade.tachiyomi.data.comments.model.CommentReportReason
import eu.kanade.tachiyomi.data.comments.model.CommentSort
import eu.kanade.tachiyomi.data.comments.model.CommentThreadUi
import eu.kanade.tachiyomi.data.comments.model.CommentumIdentity
import eu.kanade.tachiyomi.data.comments.model.CommentumProvider
import eu.kanade.tachiyomi.data.comments.model.CommentumRole
import eu.kanade.tachiyomi.data.comments.model.CommentumRoleState
import eu.kanade.tachiyomi.data.comments.model.ResolvedCommentMedia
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
    SIGNED_OUT_BROWSING,
    NEEDS_RULES_ACCEPTANCE,
    BANNED,
    READY,
}

@Immutable
data class CommentsUiState(
    val isOpen: Boolean = false,
    val authStep: CommentAuthStep = CommentAuthStep.CHECKING,
    val authError: String? = null,
    val currentIdentity: CommentumIdentity? = null,
    val availableProviders: ImmutableList<CommentumProvider> = persistentListOf(),
    val resolvedMedia: ResolvedCommentMedia? = null,
    val isResolvingMedia: Boolean = false,
    val mediaResolveFailed: Boolean = false,
    val isLoadingFeed: Boolean = false,
    val isLoadingMore: Boolean = false,
    val feedError: String? = null,
    val threads: ImmutableList<CommentThreadUi> = persistentListOf(),
    val page: Int = 1,
    val totalPages: Int = 1,
    val hasMorePages: Boolean = false,
    val isCountExact: Boolean = false,
    val totalCommentCount: Int = 0,
    val loadMoreError: String? = null,
    val filter: CommentFilterState = CommentFilterState(),
    val episodeOptions: ImmutableList<CommentEpisodeOption> = persistentListOf(),
    val currentWatchingEpisode: Int? = null,
    val replyingTo: CommentItem? = null,
    val editingComment: CommentItem? = null,
    val attachments: ImmutableList<CommentAttachment> = persistentListOf(),
    val isSubmitting: Boolean = false,
    val pendingWarning: CommentProfanityFilter.PreSubmitWarning? = null,
    val pendingSubmitText: String? = null,
    val statusMessage: String? = null,
    val scrollToTopNonce: Int = 0,
    val composerEpisodeTag: Int? = null,
    val composerClearNonce: Int = 0,
    val composerRestoreText: String? = null,
    val composerRestoreNonce: Int = 0,
    val recentGifs: ImmutableList<KlipyGifItem> = persistentListOf(),
    val favoriteGifs: ImmutableList<KlipyGifItem> = persistentListOf(),
) {
    val currentRole: CommentumRole
        get() = currentIdentity?.role ?: CommentumRole.USER

    val isStaff: Boolean
        get() = currentRole.isStaff
}

@Suppress("TooManyFunctions")
class CommentsSessionController(
    private val scope: CoroutineScope,
    private val repository: CommentsRepository,
    private val prefs: CommentsPreferences,
    private val mediaResolver: CommentMediaResolver,
    private val imageUploader: CommentImageUploader,
    private val klipyGifClient: KlipyGifClient,
) {
    private val feedLoader = CommentFeedLoader(repository)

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
    private var loadMoreJob: Job? = null
    private var hasExplicitComposerTag: Boolean = false
    private val feedCache = ConcurrentHashMap<FeedCacheKey, FeedCacheEntry>()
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
        val switchingAnime = currentAnime?.id != anime.id
        if (switchingAnime) {
            hasExplicitComposerTag = false
        }
        currentAnime = anime
        currentTrackItems = trackItems
        _state.update {
            val base = if (switchingAnime) {
                it.copy(
                    resolvedMedia = null,
                    threads = persistentListOf(),
                    page = 1,
                    totalPages = 1,
                    hasMorePages = false,
                    isCountExact = false,
                    totalCommentCount = 0,
                    replyingTo = null,
                    editingComment = null,
                    attachments = persistentListOf(),
                    composerEpisodeTag = null,
                    filter = it.filter.copy(
                        selectedEpisodes = persistentListOf(),
                        searchQuery = "",
                    ),
                )
            } else {
                it
            }
            base.copy(
                isOpen = true,
                availableProviders = repository.availableProviders().toImmutableList(),
                episodeOptions = episodeOptions.toImmutableList(),
                currentWatchingEpisode = currentEpisode,
                feedError = null,
                loadMoreError = null,
                authError = null,
            )
        }
        evaluateSessionAndLoad()
    }

    fun close() {
        _state.update {
            it.copy(
                isOpen = false,
                replyingTo = null,
                editingComment = null,
                pendingWarning = null,
                pendingSubmitText = null,
            )
        }
    }

    fun onHostResumed() {
        if (!_state.value.isOpen) return
        _state.update {
            it.copy(availableProviders = repository.availableProviders().toImmutableList())
        }
        val activeSession = repository.activeOAuthSession()
        val currentFp = _state.value.currentIdentity?.sessionFingerprint
        val accountChanged = activeSession?.fingerprint != currentFp
        if (accountChanged) {
            feedCache.clear()
            evaluateSessionAndLoad(forceRoleRefresh = true, forceFeedRefresh = true)
        }
    }

    fun syncAuth() {
        evaluateSessionAndLoad(forceRoleRefresh = true, forceFeedRefresh = true)
    }

    fun switchProvider(provider: CommentumProvider) {
        scope.launch {
            _state.update { it.copy(authStep = CommentAuthStep.CHECKING, authError = null) }
            feedCache.clear()
            val roleState = repository.switchProvider(provider)
            applyRoleState(roleState, skipResolve = true, forceFeedRefresh = true)
        }
    }

    fun acceptRules() {
        prefs.markRulesAccepted()
        val identity = _state.value.currentIdentity
        if (identity != null && !identity.isBanned) {
            _state.update { it.copy(authStep = CommentAuthStep.READY) }
            resolveMediaAndLoadFirstPage()
        }
    }

    fun refreshFeed() {
        evaluateSessionAndLoad(
            skipResolveIfReady = true,
            forceRoleRefresh = true,
            forceFeedRefresh = true,
        )
    }

    fun applyFilter(sort: CommentSort, selectedEpisodes: List<Int>, blurProfanity: Boolean) {
        prefs.blurProfanity().set(blurProfanity)
        val normalizedEpisodes = selectedEpisodes.distinct().sorted()
        val prev = _state.value.filter
        val needsReload = prev.sort != sort || prev.selectedEpisodes != normalizedEpisodes
        _state.update {
            val nextTag = if (hasExplicitComposerTag) {
                it.composerEpisodeTag
            } else {
                normalizedEpisodes.singleOrNull()
            }
            it.copy(
                filter = it.filter.copy(
                    sort = sort,
                    selectedEpisodes = normalizedEpisodes.toImmutableList(),
                    blurProfanity = blurProfanity,
                ),
                composerEpisodeTag = nextTag,
            )
        }
        if (needsReload) {
            resolveMediaAndLoadFirstPage(skipResolve = true)
        }
    }

    fun setComposerEpisodeTag(episodeNumber: Int?) {
        hasExplicitComposerTag = true
        _state.update { it.copy(composerEpisodeTag = episodeNumber) }
    }

    fun setSearchQuery(query: String) {
        _state.update { it.copy(filter = it.filter.copy(searchQuery = query)) }
    }

    suspend fun searchMediaCandidates(query: String): List<ResolvedCommentMedia> {
        return mediaResolver.searchCandidates(query)
    }

    fun selectManualMedia(media: ResolvedCommentMedia) {
        val anime = currentAnime ?: return
        mediaResolver.saveManualOverride(anime.id, media)
        _state.update {
            it.copy(
                resolvedMedia = media.copy(isManualOverride = true),
                mediaResolveFailed = false,
                threads = persistentListOf(),
                page = 1,
                totalPages = 1,
                hasMorePages = false,
                isCountExact = false,
                loadMoreError = null,
            )
        }
        resolveMediaAndLoadFirstPage(skipResolve = true, forceRefresh = true)
    }

    fun loadMoreComments() {
        val current = _state.value
        val media = current.resolvedMedia ?: return
        if (current.isLoadingFeed || current.isLoadingMore || !current.hasMorePages) return
        if (loadMoreJob?.isActive == true) return
        val nextPage = current.page + 1
        _state.update { it.copy(isLoadingMore = true, loadMoreError = null) }
        loadMoreJob = scope.launch {
            runCatching {
                feedLoader.fetchPageWithFilter(
                    mediaId = media.mediaId,
                    page = nextPage,
                    filter = current.filter,
                )
            }.onSuccess { result ->
                _state.update { st ->
                    val existingIds = st.threads.mapTo(HashSet()) { it.comment.commentId }
                    val newThreads = result.comments
                        .filterNot { it.isDeleted || it.commentId in existingIds }
                        .map { CommentThreadMutations.toThreadUi(it) }
                    val hasMore = result.hasMore && newThreads.isNotEmpty()
                    st.copy(
                        isLoadingMore = false,
                        threads = (st.threads + newThreads).toImmutableList(),
                        page = nextPage,
                        totalPages = maxOf(st.totalPages, result.totalPages),
                        hasMorePages = hasMore,
                        isCountExact = !hasMore && st.filter.selectedEpisodes.isEmpty(),
                        totalCommentCount = maxOf(st.totalCommentCount, result.totalCount),
                        loadMoreError = null,
                    )
                }
            }.onFailure { err ->
                _state.update {
                    it.copy(
                        isLoadingMore = false,
                        loadMoreError = err.message ?: "Failed to load more comments.",
                    )
                }
            }
        }
    }

    fun retryLoadMore() {
        _state.update { it.copy(loadMoreError = null) }
        loadMoreComments()
    }

    fun toggleReplies(parentId: Long) {
        _state.update { st ->
            st.copy(
                threads = st.threads.map { thread ->
                    if (thread.comment.commentId == parentId) {
                        thread.copy(repliesExpanded = !thread.repliesExpanded, repliesError = null)
                    } else {
                        thread
                    }
                }.toImmutableList(),
            )
        }
    }

    fun loadMoreReplies(parentId: Long) {
        // Commentum v2 returns the full nested replies subtree with GET /media.
        toggleReplies(parentId)
    }

    fun retryReplies(parentId: Long) {
        refreshFeed()
    }

    fun voteComment(commentId: Long, requestedVote: Int) {
        if (!requireSignedInForInteraction("Sign in to vote on comments.")) return
        val existing = CommentThreadMutations.findComment(_state.value.threads, commentId) ?: return
        val prevVote = existing.userVoteType
        val newVote = if (prevVote == requestedVote) CommentItem.VOTE_NONE else requestedVote
        _state.update { st ->
            st.copy(threads = CommentThreadMutations.applyVote(st.threads, commentId, prevVote, newVote))
        }
        scope.launch {
            runCatching {
                repository.voteComment(commentId = commentId, voteType = newVote)
            }.onSuccess { voteResult ->
                _state.update { st ->
                    st.copy(threads = CommentThreadMutations.applyServerVote(st.threads, commentId, voteResult))
                }
                _state.value.resolvedMedia?.mediaId?.let(::invalidateFeedCache)
            }.onFailure { err ->
                _state.update { st ->
                    st.copy(
                        threads = CommentThreadMutations.applyVote(st.threads, commentId, newVote, prevVote),
                        statusMessage = err.message ?: "Failed to register vote.",
                    )
                }
                if (err is CommentumUnauthorizedException) {
                    evaluateSessionAndLoad(forceRoleRefresh = true)
                }
            }
        }
    }

    fun startReply(comment: CommentItem) {
        if (!requireSignedInForInteraction("Sign in to reply to comments.")) return
        if (comment.locked && !_state.value.isStaff) {
            _state.update { it.copy(statusMessage = "This thread is locked.") }
            return
        }
        _state.update { it.copy(replyingTo = comment, editingComment = null) }
    }

    fun startEdit(comment: CommentItem) {
        if (!requireSignedInForInteraction("Sign in to edit comments.")) return
        _state.update { it.copy(editingComment = comment, replyingTo = null) }
    }

    fun cancelReplyOrEdit() {
        _state.update { it.copy(replyingTo = null, editingComment = null) }
    }

    fun attachImageUri(uri: Uri) {
        val attachmentId = UUID.randomUUID().toString()
        val pending = CommentAttachment(
            id = attachmentId,
            fileName = "image",
            mimeType = "image/*",
            previewUri = uri,
            isUploading = true,
        )
        _state.update { it.copy(attachments = (it.attachments + pending).toImmutableList()) }
        uploadAttachment(attachmentId, uri)
    }

    fun retryAttachmentUpload(attachmentId: String) {
        val target = _state.value.attachments.firstOrNull { it.id == attachmentId } ?: return
        val uri = target.previewUri ?: return
        if (target.isUploading) return
        _state.update { st ->
            st.copy(
                attachments = st.attachments.map { att ->
                    if (att.id == attachmentId) att.copy(isUploading = true, errorMessage = null) else att
                }.toImmutableList(),
            )
        }
        uploadAttachment(attachmentId, uri)
    }

    private fun uploadAttachment(attachmentId: String, uri: Uri) {
        scope.launch {
            imageUploader.uploadImage(uri)
                .onSuccess { uploaded ->
                    _state.update { st ->
                        st.copy(
                            attachments = st.attachments.map { att ->
                                if (att.id == attachmentId) {
                                    att.copy(
                                        fileName = uploaded.fileName,
                                        mimeType = uploaded.mimeType,
                                        uploadedUrl = uploaded.url,
                                        markdownAlt = uploaded.fileName.substringBeforeLast('.').ifBlank { "image" },
                                        isUploading = false,
                                        errorMessage = null,
                                    )
                                } else {
                                    att
                                }
                            }.toImmutableList(),
                        )
                    }
                }
                .onFailure { err ->
                    _state.update { st ->
                        st.copy(
                            attachments = st.attachments.map { att ->
                                if (att.id == attachmentId) {
                                    att.copy(
                                        isUploading = false,
                                        errorMessage = err.message ?: "Image upload failed.",
                                    )
                                } else {
                                    att
                                }
                            }.toImmutableList(),
                        )
                    }
                }
        }
    }

    fun attachExternalGifUrl(url: String, alt: String = "gif") {
        val clean = url.trim()
        if (!clean.startsWith("http://") && !clean.startsWith("https://")) {
            _state.update { it.copy(statusMessage = "Please enter a valid http/https GIF URL.") }
            return
        }
        val attachment = CommentAttachment(
            id = UUID.randomUUID().toString(),
            fileName = "$alt.gif",
            mimeType = "image/gif",
            previewUri = null,
            uploadedUrl = clean,
            markdownAlt = alt,
            isUploading = false,
        )
        _state.update { it.copy(attachments = (it.attachments + attachment).toImmutableList()) }
    }

    fun selectGifItem(item: KlipyGifItem) {
        attachExternalGifUrl(
            url = item.url,
            alt = if (item.isSticker) "sticker" else "gif",
        )
        val updatedRecents = prefs.recordRecentGif(item.toSavedEntry())
        _state.update { it.copy(recentGifs = updatedRecents.map { e -> e.toGifItem() }.toImmutableList()) }
    }

    fun toggleFavoriteGif(item: KlipyGifItem) {
        val updatedFavorites = prefs.toggleFavoriteGif(item.toSavedEntry())
        _state.update { it.copy(favoriteGifs = updatedFavorites.map { e -> e.toGifItem() }.toImmutableList()) }
    }

    fun removeAttachment(attachmentId: String) {
        _state.update { st ->
            st.copy(attachments = st.attachments.filterNot { it.id == attachmentId }.toImmutableList())
        }
    }

    suspend fun searchGifsCatalog(request: GifSearchRequest): Result<GifSearchPage> {
        return klipyGifClient.searchCatalog(request)
    }

    suspend fun loadGifSuggestions(query: String): List<String> {
        return klipyGifClient.fetchSuggestions(query)
    }

    fun submitComment(rawText: String, bypassProfanityWarning: Boolean = false) {
        val st = _state.value
        if (!requireSignedInForInteraction("Sign in with AniList, MAL, or Simkl to post comments.")) return
        val identity = st.currentIdentity ?: return
        if (identity.isBanned) {
            _state.update { it.copy(authStep = CommentAuthStep.BANNED) }
            return
        }
        if (identity.isMuted) {
            _state.update { it.copy(statusMessage = "Your account is currently muted from posting.") }
            return
        }
        if (st.attachments.any { it.isUploading }) {
            _state.update { it.copy(statusMessage = "Wait for image upload to finish.") }
            return
        }
        val finalContent = CommentThreadMutations.buildFinalContent(rawText, st.attachments)
        if (finalContent.isBlank()) return
        val warning = CommentProfanityFilter.inspectDraft(finalContent)
        if (warning.hasRepoOrExtensionViolation || (!bypassProfanityWarning && warning.hasSevereProfanity)) {
            _state.update { it.copy(pendingWarning = warning, pendingSubmitText = rawText) }
            return
        }
        _state.update { it.copy(pendingWarning = null, pendingSubmitText = null, isSubmitting = true) }
        val editing = st.editingComment
        val replyingTo = st.replyingTo
        val media = st.resolvedMedia
        if (editing != null) {
            submitEdit(editing, finalContent, rawText)
        } else if (media != null) {
            submitNewComment(media, identity, replyingTo, finalContent, rawText)
        } else {
            _state.update { it.copy(isSubmitting = false) }
        }
    }

    private fun submitEdit(editing: CommentItem, finalContent: String, rawText: String) {
        val prevContent = editing.content
        _state.update { st ->
            st.copy(
                threads = CommentThreadMutations.updateContent(st.threads, editing.commentId, finalContent),
                editingComment = null,
                attachments = persistentListOf(),
                isSubmitting = false,
                composerClearNonce = st.composerClearNonce + 1,
                statusMessage = "Comment updated.",
            )
        }
        scope.launch {
            runCatching {
                repository.editComment(editing.commentId, finalContent)
            }.onSuccess { updated ->
                if (updated != null) {
                    _state.update { st ->
                        st.copy(
                            threads = CommentThreadMutations.replaceOptimisticComment(
                                st.threads,
                                editing.commentId,
                                updated,
                            ),
                        )
                    }
                }
                _state.value.resolvedMedia?.mediaId?.let(::invalidateFeedCache)
            }.onFailure { err ->
                _state.update { st ->
                    st.copy(
                        threads = CommentThreadMutations.updateContent(st.threads, editing.commentId, prevContent),
                        editingComment = editing,
                        composerRestoreText = rawText,
                        composerRestoreNonce = st.composerRestoreNonce + 1,
                        statusMessage = err.message ?: "Failed to update comment.",
                    )
                }
            }
        }
    }

    private fun submitNewComment(
        media: ResolvedCommentMedia,
        identity: CommentumIdentity,
        replyingTo: CommentItem?,
        finalContent: String,
        rawText: String,
    ) {
        val parentThreadId = replyingTo?.let { it.parentCommentId ?: it.commentId }
        val extractedTag = if (replyingTo == null) {
            CommentThreadMutations.extractEpisodeTag(finalContent)
                ?: _state.value.composerEpisodeTag
                ?: _state.value.filter.selectedEpisodes.singleOrNull()
        } else {
            null
        }
        val savedAttachments = _state.value.attachments
        val tempId = nextOptimisticId.getAndDecrement()
        val optimistic = CommentItem(
            commentId = tempId,
            clientType = identity.provider.apiValue,
            userId = identity.userId,
            mediaId = media.mediaId,
            parentCommentId = parentThreadId,
            content = finalContent,
            timestamp = Instant.now().toString(),
            tag = extractedTag,
            tags = extractedTag?.let { listOf(it.toString()) } ?: emptyList(),
            username = identity.username,
            profilePictureUrl = identity.avatarUrl,
            userRole = identity.role,
        )
        _state.update { st ->
            val updatedThreads = if (parentThreadId != null) {
                CommentThreadMutations.appendReply(st.threads, parentThreadId, optimistic)
            } else {
                (listOf(CommentThreadUi(comment = optimistic)) + st.threads).toImmutableList()
            }
            st.copy(
                threads = updatedThreads,
                replyingTo = null,
                attachments = persistentListOf(),
                isSubmitting = false,
                totalCommentCount = st.totalCommentCount + 1,
                composerClearNonce = st.composerClearNonce + 1,
                scrollToTopNonce = if (parentThreadId == null) st.scrollToTopNonce + 1 else st.scrollToTopNonce,
            )
        }
        scope.launch {
            runCatching {
                repository.createComment(
                    media = media,
                    content = finalContent,
                    parentId = parentThreadId,
                    episodeTag = extractedTag,
                )
            }.onSuccess { created ->
                invalidateFeedCache(media.mediaId)
                _state.update { st ->
                    st.copy(
                        threads = CommentThreadMutations.replaceOptimisticComment(
                            st.threads,
                            tempId,
                            created,
                        ),
                    )
                }
            }.onFailure { err ->
                _state.update { st ->
                    st.copy(
                        threads = CommentThreadMutations.removeOptimisticComment(st.threads, tempId),
                        totalCommentCount = (st.totalCommentCount - 1).coerceAtLeast(0),
                        replyingTo = replyingTo,
                        attachments = savedAttachments,
                        composerRestoreText = rawText,
                        composerRestoreNonce = st.composerRestoreNonce + 1,
                        statusMessage = err.message ?: "Failed to post comment.",
                    )
                }
                if (err is CommentumUnauthorizedException) {
                    evaluateSessionAndLoad(forceRoleRefresh = true)
                }
            }
        }
    }

    fun dismissPreSubmitWarning() {
        _state.update { it.copy(pendingWarning = null, pendingSubmitText = null) }
    }

    fun deleteComment(commentId: Long) {
        if (!requireSignedInForInteraction("Sign in to delete comments.")) return
        val identity = _state.value.currentIdentity ?: return
        val target = CommentThreadMutations.findComment(_state.value.threads, commentId) ?: return
        val isOwn = target.isAuthoredBy(identity)
        if (!isOwn && !identity.role.canModerate(target.userRole)) {
            _state.update { it.copy(statusMessage = "You do not have permission to delete this comment.") }
            return
        }
        scope.launch {
            runCatching {
                repository.deleteComment(commentId = commentId, asModerator = !isOwn)
            }.onSuccess {
                _state.value.resolvedMedia?.mediaId?.let(::invalidateFeedCache)
                _state.update { st ->
                    st.copy(
                        threads = CommentThreadMutations.removeComment(st.threads, commentId),
                        totalCommentCount = (st.totalCommentCount - 1).coerceAtLeast(0),
                        statusMessage = if (isOwn) "Comment deleted." else "Comment removed by moderator.",
                    )
                }
            }.onFailure { err ->
                _state.update { it.copy(statusMessage = err.message ?: "Failed to delete comment.") }
            }
        }
    }

    fun togglePinComment(comment: CommentItem) {
        if (!_state.value.isStaff) return
        val nextPinned = !comment.pinned
        scope.launch {
            runCatching {
                repository.setCommentPinned(comment.commentId, nextPinned)
            }.onSuccess {
                _state.value.resolvedMedia?.mediaId?.let(::invalidateFeedCache)
                _state.update { st ->
                    st.copy(
                        threads = CommentThreadMutations.updatePinned(st.threads, comment.commentId, nextPinned),
                        statusMessage = if (nextPinned) "Comment pinned." else "Comment unpinned.",
                    )
                }
            }.onFailure { err ->
                _state.update { it.copy(statusMessage = err.message ?: "Failed to update pin status.") }
            }
        }
    }

    fun toggleLockThread(comment: CommentItem) {
        if (!_state.value.isStaff) return
        val nextLocked = !comment.locked
        scope.launch {
            runCatching {
                repository.setThreadLocked(comment.commentId, nextLocked)
            }.onSuccess {
                _state.value.resolvedMedia?.mediaId?.let(::invalidateFeedCache)
                _state.update { st ->
                    st.copy(
                        threads = CommentThreadMutations.updateLocked(st.threads, comment.commentId, nextLocked),
                        statusMessage = if (nextLocked) "Thread locked." else "Thread unlocked.",
                    )
                }
            }.onFailure { err ->
                _state.update { it.copy(statusMessage = err.message ?: "Failed to update lock status.") }
            }
        }
    }

    fun warnUserFromComment(comment: CommentItem, reason: String, deleteComment: Boolean) {
        val identity = _state.value.currentIdentity ?: return
        if (!identity.role.canModerate(comment.userRole)) {
            _state.update { it.copy(statusMessage = "Cannot moderate a user with equal or higher role.") }
            return
        }
        scope.launch {
            runCatching {
                repository.warnUser(
                    targetUserId = comment.userId,
                    targetClientType = comment.clientType,
                    reason = reason.ifBlank { "Community guideline violation" },
                    deleteCommentId = if (deleteComment) comment.commentId else null,
                )
            }.onSuccess {
                _state.update { st ->
                    st.copy(
                        threads = if (deleteComment) {
                            CommentThreadMutations.removeComment(st.threads, comment.commentId)
                        } else {
                            st.threads
                        },
                        statusMessage = "Warned @${comment.resolvedUsername}.",
                    )
                }
            }.onFailure { err ->
                _state.update { it.copy(statusMessage = err.message ?: "Failed to warn user.") }
            }
        }
    }

    fun muteUserFromComment(
        comment: CommentItem,
        reason: String,
        durationHours: Int?,
        deleteComment: Boolean,
    ) {
        val identity = _state.value.currentIdentity ?: return
        if (!identity.role.canModerate(comment.userRole)) {
            _state.update { it.copy(statusMessage = "Cannot moderate a user with equal or higher role.") }
            return
        }
        scope.launch {
            runCatching {
                repository.muteUser(
                    targetUserId = comment.userId,
                    targetClientType = comment.clientType,
                    reason = reason.ifBlank { "Community guideline violation" },
                    durationHours = durationHours,
                    deleteCommentId = if (deleteComment) comment.commentId else null,
                )
            }.onSuccess {
                _state.update { st ->
                    st.copy(
                        threads = if (deleteComment) {
                            CommentThreadMutations.removeComment(st.threads, comment.commentId)
                        } else {
                            st.threads
                        },
                        statusMessage = "Muted @${comment.resolvedUsername}.",
                    )
                }
            }.onFailure { err ->
                _state.update { it.copy(statusMessage = err.message ?: "Failed to mute user.") }
            }
        }
    }

    fun banUserFromComment(
        comment: CommentItem,
        reason: String,
        durationHours: Int?,
        shadowBan: Boolean,
        deleteAllComments: Boolean,
    ) {
        val identity = _state.value.currentIdentity ?: return
        if (!identity.role.canBanUsers || !identity.role.canModerate(comment.userRole)) {
            _state.update { it.copy(statusMessage = "Admin permissions required to ban this user.") }
            return
        }
        scope.launch {
            runCatching {
                repository.banUser(
                    targetUserId = comment.userId,
                    targetClientType = comment.clientType,
                    reason = reason.ifBlank { "Severe guideline violation" },
                    durationHours = durationHours,
                    shadowBan = shadowBan,
                    deleteAllComments = deleteAllComments,
                    deleteCommentId = comment.commentId,
                )
            }.onSuccess {
                _state.value.resolvedMedia?.mediaId?.let(::invalidateFeedCache)
                _state.update { st ->
                    val nextThreads = if (deleteAllComments) {
                        st.threads.filterNot {
                            it.comment.qualifiedAuthorId == comment.qualifiedAuthorId
                        }.toImmutableList()
                    } else {
                        CommentThreadMutations.removeComment(st.threads, comment.commentId)
                    }
                    st.copy(
                        threads = nextThreads,
                        statusMessage = if (shadowBan) {
                            "Shadow-banned @${comment.resolvedUsername}."
                        } else {
                            "Banned @${comment.resolvedUsername}."
                        },
                    )
                }
            }.onFailure { err ->
                _state.update { it.copy(statusMessage = err.message ?: "Failed to ban user.") }
            }
        }
    }

    fun reportComment(comment: CommentItem, reason: CommentReportReason, notes: String?) {
        if (!requireSignedInForInteraction("Sign in to report comments.")) return
        scope.launch {
            runCatching {
                repository.createReport(
                    commentId = comment.commentId,
                    reason = reason,
                    notes = notes,
                )
            }.onSuccess {
                _state.update { it.copy(statusMessage = "Report submitted for moderator review.") }
            }.onFailure { err ->
                _state.update { it.copy(statusMessage = err.message ?: "Failed to submit report.") }
            }
        }
    }

    fun clearStatusMessage() {
        _state.update { it.copy(statusMessage = null) }
    }

    private fun requireSignedInForInteraction(message: String): Boolean {
        if (_state.value.currentIdentity == null) {
            _state.update { it.copy(statusMessage = message) }
            return false
        }
        if (_state.value.authStep == CommentAuthStep.NEEDS_RULES_ACCEPTANCE) {
            _state.update { it.copy(statusMessage = "Please accept the community rules first.") }
            return false
        }
        return true
    }

    private fun evaluateSessionAndLoad(
        skipResolveIfReady: Boolean = false,
        forceRoleRefresh: Boolean = false,
        forceFeedRefresh: Boolean = false,
    ) {
        scope.launch {
            val hasSession = repository.hasAnyLoggedInProvider()
            if (!hasSession) {
                repository.clearSessionState()
                _state.update {
                    it.copy(
                        currentIdentity = null,
                        availableProviders = persistentListOf(),
                        authStep = CommentAuthStep.SIGNED_OUT_BROWSING,
                        authError = null,
                    )
                }
                resolveMediaAndLoadFirstPage(
                    skipResolve = skipResolveIfReady,
                    forceRefresh = forceFeedRefresh,
                )
                return@launch
            }
            val roleState = repository.refreshRole(force = forceRoleRefresh)
            applyRoleState(roleState, skipResolve = skipResolveIfReady, forceFeedRefresh = forceFeedRefresh)
        }
    }

    private fun applyRoleState(
        roleState: CommentumRoleState,
        skipResolve: Boolean,
        forceFeedRefresh: Boolean,
    ) {
        when (roleState) {
            is CommentumRoleState.Verified -> {
                val identity = roleState.identity
                val step = when {
                    identity.isBanned -> CommentAuthStep.BANNED
                    !prefs.hasAcceptedCurrentRules() -> CommentAuthStep.NEEDS_RULES_ACCEPTANCE
                    else -> CommentAuthStep.READY
                }
                _state.update {
                    it.copy(
                        currentIdentity = identity,
                        availableProviders = repository.availableProviders().toImmutableList(),
                        authStep = step,
                        authError = null,
                    )
                }
                if (step == CommentAuthStep.READY) {
                    resolveMediaAndLoadFirstPage(skipResolve = skipResolve, forceRefresh = forceFeedRefresh)
                }
            }
            is CommentumRoleState.Error -> {
                // Still allow public reading even if OAuth token expired, surfacing a clear auth banner.
                _state.update {
                    it.copy(
                        currentIdentity = null,
                        authStep = CommentAuthStep.SIGNED_OUT_BROWSING,
                        authError = roleState.message,
                    )
                }
                resolveMediaAndLoadFirstPage(skipResolve = skipResolve, forceRefresh = forceFeedRefresh)
            }
            CommentumRoleState.SignedOut,
            CommentumRoleState.Idle,
            CommentumRoleState.Loading,
            -> {
                _state.update {
                    it.copy(
                        currentIdentity = null,
                        authStep = CommentAuthStep.SIGNED_OUT_BROWSING,
                        authError = null,
                    )
                }
                resolveMediaAndLoadFirstPage(skipResolve = skipResolve, forceRefresh = forceFeedRefresh)
            }
        }
    }

    private fun resolveMediaAndLoadFirstPage(
        skipResolve: Boolean = false,
        forceRefresh: Boolean = false,
    ) {
        val anime = currentAnime ?: return
        loadJob?.cancel()
        loadMoreJob?.cancel()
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
            val activeFilter = _state.value.filter
            val cacheKey = FeedCacheKey(resolved.mediaId, activeFilter.sort, activeFilter.selectedEpisodes)
            val cached = if (forceRefresh) null else feedCache[cacheKey]
            val now = System.currentTimeMillis()
            if (cached != null && now - cached.cachedAtMs < FEED_CACHE_STALE_MS) {
                val isFresh = now - cached.cachedAtMs < FEED_CACHE_FRESH_MS
                _state.update {
                    it.copy(
                        isLoadingFeed = !isFresh,
                        threads = cached.result.comments
                            .filterNot { c -> c.isDeleted }
                            .map { c -> CommentThreadMutations.toThreadUi(c) }
                            .toImmutableList(),
                        page = 1,
                        totalPages = cached.result.totalPages.coerceAtLeast(1),
                        hasMorePages = cached.result.hasMore,
                        isCountExact = !cached.result.hasMore && activeFilter.selectedEpisodes.isEmpty(),
                        totalCommentCount = cached.result.totalCount,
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
                feedLoader.fetchPageWithFilter(
                    mediaId = resolved.mediaId,
                    page = 1,
                    filter = activeFilter,
                )
            }.onSuccess { result ->
                if (feedCache.size >= MAX_FEED_CACHE_ENTRIES) {
                    feedCache.clear()
                }
                feedCache[cacheKey] = FeedCacheEntry(result = result, cachedAtMs = System.currentTimeMillis())
                _state.update {
                    it.copy(
                        isLoadingFeed = false,
                        threads = result.comments
                            .filterNot { c -> c.isDeleted }
                            .map { c -> CommentThreadMutations.toThreadUi(c) }
                            .toImmutableList(),
                        page = 1,
                        totalPages = result.totalPages.coerceAtLeast(1),
                        hasMorePages = result.hasMore,
                        isCountExact = !result.hasMore && activeFilter.selectedEpisodes.isEmpty(),
                        totalCommentCount = result.totalCount,
                        loadMoreError = null,
                        scrollToTopNonce = it.scrollToTopNonce + 1,
                    )
                }
            }.onFailure { err ->
                if (cached != null) {
                    _state.update { it.copy(isLoadingFeed = false) }
                } else {
                    handleApiError(err)
                }
            }
        }
    }

    private fun invalidateFeedCache(mediaId: Long) {
        feedCache.keys.removeAll { it.mediaId == mediaId }
    }

    private fun handleApiError(err: Throwable) {
        logcat(LogPriority.WARN, err) { "Commentum v2 comments API error" }
        when (err) {
            is CommentumUnauthorizedException -> {
                repository.clearSessionState()
                _state.update {
                    it.copy(
                        isLoadingFeed = false,
                        isLoadingMore = false,
                        currentIdentity = null,
                        authStep = CommentAuthStep.SIGNED_OUT_BROWSING,
                        authError = err.message,
                    )
                }
            }
            is CommentumRateLimitException -> {
                _state.update {
                    it.copy(
                        isLoadingFeed = false,
                        isLoadingMore = false,
                        feedError = err.message,
                    )
                }
            }
            else -> {
                _state.update {
                    it.copy(
                        isLoadingFeed = false,
                        isLoadingMore = false,
                        feedError = err.message ?: "Unable to load comments right now.",
                    )
                }
            }
        }
    }

    private fun SavedGifEntry.toGifItem(): KlipyGifItem = KlipyGifItem(
        id = id,
        url = url,
        previewUrl = previewUrl,
        width = width,
        height = height,
        title = title,
        source = source,
        isSticker = isSticker,
    )

    private fun KlipyGifItem.toSavedEntry(): SavedGifEntry = SavedGifEntry(
        id = id,
        url = url,
        previewUrl = previewUrl,
        width = width,
        height = height,
        title = title,
        source = source,
        isSticker = isSticker,
    )

    companion object {
        private const val FEED_CACHE_FRESH_MS = 30_000L
        private const val FEED_CACHE_STALE_MS = 180_000L
        private const val MAX_FEED_CACHE_ENTRIES = 24
    }
}

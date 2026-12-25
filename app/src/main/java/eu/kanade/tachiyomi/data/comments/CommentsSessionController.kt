package eu.kanade.tachiyomi.data.comments

import android.net.Uri
import androidx.compose.runtime.Immutable
import eu.kanade.tachiyomi.data.comments.model.CommentAnnouncement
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
import java.util.concurrent.atomic.AtomicLong

enum class CommentAuthStep {
    CHECKING,
    NEEDS_ANILIST_LOGIN,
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
    val announcements: ImmutableList<CommentAnnouncement> = persistentListOf(),
    val isLoadingAnnouncements: Boolean = false,
    val expandedAnnouncementId: Long? = null,
    val loadingAnnouncementDetailId: Long? = null,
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
    private var roleJob: Job? = null
    private var announcementsJob: Job? = null
    private var loadJob: Job? = null
    private var loadMoreJob: Job? = null
    private var hasExplicitComposerTag: Boolean = false
    private val nextOptimisticId = AtomicLong(-1L)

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
        val deletedAnnouncementIds = repository.currentDeletedAnnouncementIds()
        _state.update {
            val base = if (switchingAnime) {
                it.copy(
                    resolvedMedia = null,
                    threads = persistentListOf(),
                    announcements = persistentListOf(),
                    page = 1,
                    totalPages = 1,
                    hasMorePages = false,
                    isCountExact = false,
                    totalCommentCount = 0,
                    replyingTo = null,
                    editingComment = null,
                    attachments = persistentListOf(),
                    composerEpisodeTag = null,
                    expandedAnnouncementId = null,
                    filter = it.filter.copy(
                        selectedEpisodes = persistentListOf(),
                        searchQuery = "",
                    ),
                )
            } else {
                val pruned = it.announcements.filterNot { ann -> ann.id in deletedAnnouncementIds }.toImmutableList()
                it.copy(
                    announcements = pruned,
                    expandedAnnouncementId = it.expandedAnnouncementId?.takeUnless { id -> id in deletedAnnouncementIds },
                )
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
        val deletedIds = repository.currentDeletedAnnouncementIds()
        if (deletedIds.isNotEmpty()) {
            _state.update { st ->
                st.copy(
                    announcements = st.announcements.filterNot { it.id in deletedIds }.toImmutableList(),
                    expandedAnnouncementId = st.expandedAnnouncementId?.takeUnless { it in deletedIds },
                )
            }
        }
        if (!_state.value.isOpen) return
        _state.update {
            it.copy(availableProviders = repository.availableProviders().toImmutableList())
        }
        val activeSession = repository.activeOAuthSession()
        val currentFp = _state.value.currentIdentity?.sessionFingerprint
        val accountChanged = activeSession?.fingerprint != currentFp ||
            (activeSession != null && _state.value.authStep == CommentAuthStep.NEEDS_ANILIST_LOGIN)
        if (accountChanged) {
            evaluateSessionAndLoad(forceRoleRefresh = true)
        } else if (_state.value.authStep == CommentAuthStep.READY) {
            loadAnnouncements(silent = true, includeAuth = false)
        }
    }

    fun syncAnnouncementsSilent() {
        if (!_state.value.isOpen || _state.value.authStep != CommentAuthStep.READY) return
        loadAnnouncements(silent = true, includeAuth = false)
    }

    fun syncAuth() {
        evaluateSessionAndLoad(forceRoleRefresh = true)
    }

    fun switchProvider(provider: CommentumProvider) {
        if (provider != CommentumProvider.ANILIST) return
        evaluateSessionAndLoad(skipResolveIfReady = true, forceRoleRefresh = true)
    }

    fun acceptRules() {
        prefs.markRulesAccepted()
        if (!repository.hasAnyLoggedInProvider()) {
            evaluateSessionAndLoad(forceRoleRefresh = true)
            return
        }
        val identity = _state.value.currentIdentity
        if (identity?.isBanned == true) {
            _state.update { it.copy(authStep = CommentAuthStep.BANNED) }
            return
        }
        _state.update { it.copy(authStep = CommentAuthStep.READY) }
        if (identity == null && roleJob?.isActive != true) {
            launchRoleVerification(forceRoleRefresh = true)
        }
        loadAnnouncements()
        resolveMediaAndLoadFirstPage()
    }

    fun refreshFeed() {
        val needsRoleCheck = _state.value.currentIdentity == null || _state.value.authStep != CommentAuthStep.READY
        evaluateSessionAndLoad(
            skipResolveIfReady = true,
            forceRoleRefresh = needsRoleCheck,
        )
    }

    fun toggleAnnouncementExpanded(announcement: CommentAnnouncement) {
        val currentlyExpanded = _state.value.expandedAnnouncementId == announcement.id
        if (currentlyExpanded) {
            _state.update { it.copy(expandedAnnouncementId = null) }
            return
        }
        _state.update { it.copy(expandedAnnouncementId = announcement.id) }
        scope.launch {
            runCatching { repository.markAnnouncementViewed(announcement.id) }
                .onFailure { err ->
                    if (err is CommentumApiException && err.isNotFound) {
                        removeDeletedAnnouncementLocally(announcement.id)
                    }
                }
        }
        if (announcement.fullContent.isBlank()) {
            _state.update { it.copy(loadingAnnouncementDetailId = announcement.id) }
            scope.launch {
                runCatching { repository.getPublicAnnouncementDetail(announcement.id) }
                    .onSuccess { detail ->
                        _state.update { st ->
                            val nextList = if (detail != null) {
                                st.announcements.map { item ->
                                    if (item.id == announcement.id) {
                                        detail.copy(isRead = item.isRead || detail.isRead)
                                    } else {
                                        item
                                    }
                                }.toImmutableList()
                            } else {
                                st.announcements
                            }
                            st.copy(
                                announcements = nextList,
                                loadingAnnouncementDetailId = if (st.loadingAnnouncementDetailId == announcement.id) {
                                    null
                                } else {
                                    st.loadingAnnouncementDetailId
                                },
                            )
                        }
                    }
                    .onFailure { err ->
                        if (err is CommentumApiException && err.isNotFound) {
                            removeDeletedAnnouncementLocally(announcement.id)
                        } else {
                            _state.update { st ->
                                st.copy(
                                    loadingAnnouncementDetailId = if (st.loadingAnnouncementDetailId == announcement.id) {
                                        null
                                    } else {
                                        st.loadingAnnouncementDetailId
                                    },
                                )
                            }
                        }
                    }
            }
        }
    }

    fun markAnnouncementRead(announcementId: Long) {
        _state.update { st ->
            st.copy(
                announcements = st.announcements.map { item ->
                    if (item.id == announcementId) item.copy(isRead = true) else item
                }.toImmutableList(),
                expandedAnnouncementId = if (st.expandedAnnouncementId == announcementId) null else st.expandedAnnouncementId,
            )
        }
        scope.launch {
            runCatching { repository.markAnnouncementRead(announcementId) }
                .onFailure { err ->
                    if (err is CommentumApiException && err.isNotFound) {
                        removeDeletedAnnouncementLocally(announcementId)
                    }
                }
        }
    }

    private fun removeDeletedAnnouncementLocally(announcementId: Long) {
        repository.notifyAnnouncementDeleted(announcementId)
        _state.update { st ->
            st.copy(
                announcements = st.announcements.filterNot { it.id == announcementId }.toImmutableList(),
                expandedAnnouncementId = st.expandedAnnouncementId?.takeUnless { it == announcementId },
                loadingAnnouncementDetailId = st.loadingAnnouncementDetailId?.takeUnless { it == announcementId },
            )
        }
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
        if (needsReload && _state.value.authStep == CommentAuthStep.READY) {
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
        resolveMediaAndLoadFirstPage(skipResolve = true)
    }

    fun loadMoreComments() {
        val current = _state.value
        val media = current.resolvedMedia ?: return
        if (current.authStep != CommentAuthStep.READY) return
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
                    val reconciled = CommentThreadMutations.reconcileIdentityVotes(
                        newThreads.toImmutableList(),
                        st.currentIdentity,
                    )
                    val resolvedPage = maxOf(nextPage, result.lastFetchedPage)
                    val hasMore = result.hasMore && resolvedPage < result.totalPages
                    st.copy(
                        isLoadingMore = false,
                        threads = (st.threads + reconciled).toImmutableList(),
                        page = resolvedPage,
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
        toggleReplies(parentId)
    }

    fun retryReplies(parentId: Long) {
        refreshFeed()
    }

    fun voteComment(commentId: Long, requestedVote: Int) {
        if (!requireSignedInForInteraction("Sign in with AniList to vote on comments.")) return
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
        if (!requireSignedInForInteraction("Sign in with AniList to reply to comments.")) return
        if (comment.locked && !_state.value.isStaff) {
            _state.update { it.copy(statusMessage = "This thread is locked.") }
            return
        }
        _state.update { it.copy(replyingTo = comment, editingComment = null) }
    }

    fun startEdit(comment: CommentItem) {
        if (!requireSignedInForInteraction("Sign in with AniList to edit comments.")) return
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
            imageUploader.uploadFromUri(uri)
                .onSuccess { uploadedUrl ->
                    _state.update { st ->
                        st.copy(
                            attachments = st.attachments.map { att ->
                                if (att.id == attachmentId) {
                                    att.copy(
                                        uploadedUrl = uploadedUrl,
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
        return klipyGifClient.loadSuggestions(query)
    }

    fun submitComment(rawText: String, bypassProfanityWarning: Boolean = false) {
        val st = _state.value
        if (!requireSignedInForInteraction("Sign in with AniList to post comments.")) return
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
        val warning = CommentProfanityFilter.inspectBeforeSubmit(finalContent)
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
        val optimisticUtcTimestamp = Instant.now().toString()
        val optimistic = CommentItem(
            commentId = tempId,
            clientType = identity.provider.apiValue,
            userId = identity.userId,
            mediaId = media.mediaId,
            parentCommentId = parentThreadId,
            content = finalContent,
            timestamp = optimisticUtcTimestamp,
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
                val confirmed = if (created.timestamp.isBlank()) {
                    created.copy(timestamp = optimisticUtcTimestamp)
                } else {
                    created
                }
                _state.update { st ->
                    st.copy(
                        threads = CommentThreadMutations.replaceOptimisticComment(
                            st.threads,
                            tempId,
                            confirmed,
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
        if (!requireSignedInForInteraction("Sign in with AniList to delete comments.")) return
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
        if (!requireSignedInForInteraction("Sign in with AniList to report comments.")) return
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
    ) {
        val hasAnilistSession = repository.hasAnyLoggedInProvider()
        if (!hasAnilistSession) {
            roleJob?.cancel()
            announcementsJob?.cancel()
            loadJob?.cancel()
            loadMoreJob?.cancel()
            repository.clearSessionState()
            _state.update {
                it.copy(
                    currentIdentity = null,
                    availableProviders = persistentListOf(),
                    authStep = CommentAuthStep.NEEDS_ANILIST_LOGIN,
                    authError = null,
                    threads = persistentListOf(),
                    announcements = persistentListOf(),
                    isResolvingMedia = false,
                    isLoadingFeed = false,
                    isLoadingMore = false,
                    isLoadingAnnouncements = false,
                )
            }
            return
        }

        if (!prefs.hasAcceptedCurrentRules()) {
            loadJob?.cancel()
            loadMoreJob?.cancel()
            _state.update {
                it.copy(
                    authStep = CommentAuthStep.NEEDS_RULES_ACCEPTANCE,
                    availableProviders = repository.availableProviders().toImmutableList(),
                    authError = null,
                    threads = persistentListOf(),
                    isResolvingMedia = false,
                    isLoadingFeed = false,
                    isLoadingMore = false,
                )
            }
            launchRoleVerification(forceRoleRefresh = forceRoleRefresh, loadAfterIfReady = false)
            return
        }

        // Launch role verification, published announcements, and comment feed IN PARALLEL for fastest startup.
        _state.update {
            it.copy(
                authStep = CommentAuthStep.READY,
                availableProviders = repository.availableProviders().toImmutableList(),
                authError = null,
            )
        }
        launchRoleVerification(forceRoleRefresh = forceRoleRefresh, loadAfterIfReady = false)
        loadAnnouncements()
        resolveMediaAndLoadFirstPage(skipResolve = skipResolveIfReady)
    }

    private fun launchRoleVerification(
        forceRoleRefresh: Boolean,
        loadAfterIfReady: Boolean = true,
    ) {
        roleJob?.cancel()
        roleJob = scope.launch {
            when (val roleState = repository.refreshRole(force = forceRoleRefresh)) {
                is CommentumRoleState.Verified -> {
                    val identity = roleState.identity
                    val step = when {
                        identity.isBanned -> CommentAuthStep.BANNED
                        !prefs.hasAcceptedCurrentRules() -> CommentAuthStep.NEEDS_RULES_ACCEPTANCE
                        else -> CommentAuthStep.READY
                    }
                    _state.update { st ->
                        st.copy(
                            currentIdentity = identity,
                            availableProviders = repository.availableProviders().toImmutableList(),
                            authStep = step,
                            authError = null,
                            threads = if (step == CommentAuthStep.BANNED) {
                                persistentListOf()
                            } else {
                                AniListProfileCache.applyToThreads(
                                    CommentThreadMutations.reconcileIdentityVotes(st.threads, identity),
                                    identity,
                                )
                            },
                        )
                    }
                    if (step == CommentAuthStep.READY && loadAfterIfReady) {
                        loadAnnouncements()
                        resolveMediaAndLoadFirstPage()
                    }
                }
                is CommentumRoleState.Error -> {
                    if (roleState.isUnauthorized) {
                        loadJob?.cancel()
                        loadMoreJob?.cancel()
                        _state.update {
                            it.copy(
                                currentIdentity = null,
                                authStep = CommentAuthStep.NEEDS_ANILIST_LOGIN,
                                authError = roleState.message,
                                threads = persistentListOf(),
                                isLoadingFeed = false,
                                isResolvingMedia = false,
                            )
                        }
                    } else if (_state.value.currentIdentity == null) {
                        _state.update { it.copy(authError = roleState.message) }
                    }
                }
                CommentumRoleState.SignedOut,
                CommentumRoleState.Idle,
                CommentumRoleState.Loading,
                -> {
                    loadJob?.cancel()
                    loadMoreJob?.cancel()
                    _state.update {
                        it.copy(
                            currentIdentity = null,
                            authStep = CommentAuthStep.NEEDS_ANILIST_LOGIN,
                            authError = null,
                            threads = persistentListOf(),
                            isLoadingFeed = false,
                            isResolvingMedia = false,
                        )
                    }
                }
            }
        }
    }

    private fun loadAnnouncements(
        silent: Boolean = false,
        includeAuth: Boolean = true,
    ) {
        announcementsJob?.cancel()
        if (!silent) {
            _state.update { it.copy(isLoadingAnnouncements = true) }
        }
        announcementsJob = scope.launch {
            runCatching { repository.getPublishedAnnouncements(includeAuth = includeAuth) }
                .onSuccess { list ->
                    val deletedIds = repository.currentDeletedAnnouncementIds()
                    _state.update { st ->
                        val previousById = st.announcements.associateBy { it.id }
                        val sorted = list
                            .filter {
                                it.status.equals("published", ignoreCase = true) &&
                                    !it.appOnly &&
                                    it.id !in deletedIds
                            }
                            .map { fresh ->
                                val prev = previousById[fresh.id]
                                if (prev != null) {
                                    fresh.copy(
                                        isRead = fresh.isRead || prev.isRead,
                                        fullContent = fresh.fullContent.ifBlank { prev.fullContent },
                                    )
                                } else {
                                    fresh
                                }
                            }
                            .sortedWith(
                                compareByDescending<CommentAnnouncement> { it.pinned }
                                    .thenByDescending { it.featured }
                                    .thenByDescending { it.priority }
                                    .thenByDescending { it.publishedAt.orEmpty() },
                            )
                            .toImmutableList()
                        val remainingIds = sorted.mapTo(HashSet()) { it.id }
                        st.copy(
                            announcements = sorted,
                            expandedAnnouncementId = st.expandedAnnouncementId?.takeIf { it in remainingIds },
                            isLoadingAnnouncements = false,
                        )
                    }
                }
                .onFailure {
                    _state.update { it.copy(isLoadingAnnouncements = false) }
                }
        }
    }

    private fun resolveMediaAndLoadFirstPage(
        skipResolve: Boolean = false,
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
            _state.update {
                it.copy(
                    isResolvingMedia = false,
                    resolvedMedia = resolved,
                    isLoadingFeed = true,
                    isLoadingMore = false,
                    feedError = null,
                    loadMoreError = null,
                )
            }
            val activeFilter = _state.value.filter
            runCatching {
                feedLoader.fetchPageWithFilter(
                    mediaId = resolved.mediaId,
                    page = 1,
                    filter = activeFilter,
                )
            }.onSuccess { result ->
                _state.update { st ->
                    val initialThreads = result.comments
                        .filterNot { c -> c.isDeleted }
                        .map { c -> CommentThreadMutations.toThreadUi(c) }
                        .toImmutableList()
                    val reconciled = CommentThreadMutations.reconcileIdentityVotes(
                        initialThreads,
                        st.currentIdentity,
                    )
                    val loadedPage = maxOf(1, result.lastFetchedPage)
                    st.copy(
                        isLoadingFeed = false,
                        threads = reconciled,
                        page = loadedPage,
                        totalPages = result.totalPages.coerceAtLeast(loadedPage),
                        hasMorePages = result.hasMore && loadedPage < result.totalPages,
                        isCountExact = !result.hasMore && activeFilter.selectedEpisodes.isEmpty(),
                        totalCommentCount = result.totalCount,
                        loadMoreError = null,
                        scrollToTopNonce = st.scrollToTopNonce + 1,
                    )
                }
            }.onFailure { err ->
                handleApiError(err)
            }
        }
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
                        authStep = CommentAuthStep.NEEDS_ANILIST_LOGIN,
                        authError = err.message,
                        threads = persistentListOf(),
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
}

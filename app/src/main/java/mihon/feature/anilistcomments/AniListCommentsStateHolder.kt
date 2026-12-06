package mihon.feature.anilistcomments

import androidx.compose.runtime.Immutable
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

@Immutable
data class ThreadDiscoveryState(
    val mode: ThreadDiscoveryMode = ThreadDiscoveryMode.HIKARU,
    val matchedMedia: AniListMatchedMedia? = null,
    val activeThread: AniListForumThread? = null,
    val threads: ImmutableList<AniListForumThread> = persistentListOf(),
    val hasMoreThreads: Boolean = false,
    val globalQuery: String = "",
    val isLoadingThreads: Boolean = false,
    val showThreadPicker: Boolean = false,
)

@Immutable
data class CommentsListState(
    val rawComments: ImmutableList<AniListThreadComment> = persistentListOf(),
    val visibleComments: ImmutableList<AniListThreadComment> = persistentListOf(),
    val totalCount: Int = 0,
    val isLoading: Boolean = false,
    val isLoadingMore: Boolean = false,
    val hasMore: Boolean = false,
    val currentPage: Int = 1,
    val lastPage: Int = 1,
)

@Immutable
data class ComposerState(
    val text: String = "",
    val replyingTo: AniListThreadComment? = null,
    val editingComment: AniListThreadComment? = null,
    val selectedEpisodeTag: Int? = null,
    val isPosting: Boolean = false,
)

@Immutable
data class MediaMatchDialogState(
    val isOpen: Boolean = false,
    val query: String = "",
    val results: ImmutableList<AniListMatchedMedia> = persistentListOf(),
    val isSearching: Boolean = false,
)

@Immutable
data class GifPickerDialogState(
    val isOpen: Boolean = false,
    val selectedReaction: String = DEFAULT_GIF_REACTION,
    val items: ImmutableList<GifReactionItem> = persistentListOf(),
    val isLoading: Boolean = false,
)

@Immutable
data class AniListCommentsUiState(
    val isLoggedIn: Boolean = false,
    val viewer: AniListViewerProfile? = null,
    val discovery: ThreadDiscoveryState = ThreadDiscoveryState(),
    val comments: CommentsListState = CommentsListState(),
    val composer: ComposerState = ComposerState(),
    val filter: CommentFilterState = CommentFilterState(),
    val mediaMatch: MediaMatchDialogState = MediaMatchDialogState(),
    val gifPicker: GifPickerDialogState = GifPickerDialogState(),
    val errorMessage: String? = null,
    val statusNotice: String? = null,
)

sealed interface DiscoveryAction {
    data class SelectMode(val mode: ThreadDiscoveryMode) : DiscoveryAction
    data class UpdateGlobalQuery(val query: String) : DiscoveryAction
    data object SubmitGlobalSearch : DiscoveryAction
    data class OpenThread(val thread: AniListForumThread) : DiscoveryAction
    data class TogglePicker(val show: Boolean) : DiscoveryAction
    data object Refresh : DiscoveryAction
}

sealed interface CommentItemAction {
    data class ToggleLike(val commentId: Int) : CommentItemAction
    data class ToggleDislike(val commentId: Int) : CommentItemAction
    data class Reply(val comment: AniListThreadComment) : CommentItemAction
    data class Edit(val comment: AniListThreadComment) : CommentItemAction
    data class Delete(val commentId: Int) : CommentItemAction
    data class Hide(val commentId: Int) : CommentItemAction
}

sealed interface ComposerAction {
    data class UpdateText(val text: String) : ComposerAction
    data class AppendSnippet(val snippet: String) : ComposerAction
    data class SetEpisodeTag(val episodeNumber: Int?) : ComposerAction
    data object CancelTarget : ComposerAction
    data object Submit : ComposerAction
}

sealed interface MediaMatchAction {
    data object Open : MediaMatchAction
    data object Close : MediaMatchAction
    data class UpdateQuery(val query: String) : MediaMatchAction
    data object Search : MediaMatchAction
    data class Select(val media: AniListMatchedMedia) : MediaMatchAction
}

sealed interface GifPickerAction {
    data object Open : GifPickerAction
    data object Close : GifPickerAction
    data class SelectReaction(val reaction: String) : GifPickerAction
    data class PickUrl(val url: String) : GifPickerAction
}

private const val DEFAULT_GIF_REACTION = "laugh"
private const val INITIAL_NEWEST_PAGE_SENTINEL = 0

class AniListCommentsStateHolder(
    private val scope: CoroutineScope,
    private val animeId: Long,
    private val animeTitle: String,
    private val trackedAniListId: Int?,
    private val currentEpisodeNumber: Int?,
    private val repository: AniListCommentsRepository = AniListCommentsRepository(),
    private val preferences: AniListCommentsPreferences = Injekt.get(),
) {
    private val _state = MutableStateFlow(
        AniListCommentsUiState(
            isLoggedIn = repository.isLoggedIn,
            filter = CommentFilterState(
                sortMode = preferences.defaultSortMode().get(),
                currentEpisodeNumber = currentEpisodeNumber,
                blurProfanity = preferences.blurStrongProfanity().get(),
            ),
        ),
    )
    val state: StateFlow<AniListCommentsUiState> = _state.asStateFlow()

    private var loadJob: Job? = null
    private var gifJob: Job? = null
    private var mediaSearchJob: Job? = null

    init {
        scope.launch {
            repository.isLoggedInFlow.collectLatest { loggedIn ->
                val wasLoggedIn = _state.value.isLoggedIn
                _state.update { it.copy(isLoggedIn = loggedIn) }
                if (loggedIn && (!wasLoggedIn || _state.value.discovery.activeThread == null)) {
                    initializeSession()
                }
            }
        }
        if (repository.isLoggedIn) {
            initializeSession()
        }
    }

    fun clearStatusNotice() {
        _state.update { it.copy(statusNotice = null) }
    }

    fun onDiscoveryAction(action: DiscoveryAction) {
        if (!repository.isLoggedIn) {
            _state.update { it.copy(isLoggedIn = false) }
            return
        }
        when (action) {
            is DiscoveryAction.SelectMode -> {
                _state.update {
                    it.copy(
                        discovery = it.discovery.copy(
                            mode = action.mode,
                            showThreadPicker = action.mode != ThreadDiscoveryMode.HIKARU,
                        ),
                        errorMessage = null,
                    )
                }
                when (action.mode) {
                    ThreadDiscoveryMode.HIKARU -> resolveHikaruThreadAndLoad()
                    ThreadDiscoveryMode.FAMOUS_DISCUSSIONS -> loadFamousDiscussions()
                    ThreadDiscoveryMode.GLOBAL_SEARCH -> loadGlobalThreads(_state.value.discovery.globalQuery)
                }
            }
            is DiscoveryAction.UpdateGlobalQuery -> {
                _state.update { it.copy(discovery = it.discovery.copy(globalQuery = action.query)) }
            }
            DiscoveryAction.SubmitGlobalSearch -> loadGlobalThreads(_state.value.discovery.globalQuery)
            is DiscoveryAction.OpenThread -> {
                _state.update {
                    it.copy(
                        discovery = it.discovery.copy(activeThread = action.thread, showThreadPicker = false),
                        errorMessage = null,
                    )
                }
                loadThreadComments(action.thread)
            }
            is DiscoveryAction.TogglePicker -> {
                _state.update { it.copy(discovery = it.discovery.copy(showThreadPicker = action.show)) }
            }
            DiscoveryAction.Refresh -> {
                val activeThread = _state.value.discovery.activeThread
                if (activeThread != null && !_state.value.discovery.showThreadPicker) {
                    loadThreadComments(activeThread)
                } else {
                    initializeSession()
                }
            }
        }
    }

    fun onCommentAction(action: CommentItemAction) {
        when (action) {
            is CommentItemAction.ToggleLike -> toggleLike(action.commentId)
            is CommentItemAction.ToggleDislike -> toggleDislike(action.commentId)
            is CommentItemAction.Reply -> {
                _state.update { s ->
                    val prefix = "@${action.comment.author.name} "
                    val nextText = if (s.composer.text.isBlank()) prefix else s.composer.text
                    s.copy(
                        composer = s.composer.copy(
                            replyingTo = action.comment,
                            editingComment = null,
                            text = nextText,
                        ),
                    )
                }
            }
            is CommentItemAction.Edit -> {
                _state.update { s ->
                    s.copy(
                        composer = s.composer.copy(
                            editingComment = action.comment,
                            replyingTo = null,
                            text = action.comment.displayBody,
                            selectedEpisodeTag = action.comment.episodeTag,
                        ),
                    )
                }
            }
            is CommentItemAction.Delete -> deleteComment(action.commentId)
            is CommentItemAction.Hide -> {
                preferences.hideComment(action.commentId)
                _state.update { s ->
                    s.copy(
                        comments = s.comments.copy(
                            visibleComments = CommentContentParser.applyFilterAndSort(
                                comments = s.comments.rawComments,
                                filter = s.filter,
                                hiddenIds = preferences.readHiddenIdSet(),
                            ),
                        ),
                        statusNotice = "Comment hidden",
                    )
                }
            }
        }
    }

    fun loadMoreComments() {
        val current = _state.value
        val thread = current.discovery.activeThread ?: return
        if (current.comments.isLoading || current.comments.isLoadingMore || !current.comments.hasMore) return

        val newestFirst = current.filter.sortMode != CommentSortMode.OLDEST
        val nextPage = if (newestFirst) current.comments.currentPage - 1 else current.comments.currentPage + 1
        if (nextPage < 1) return

        _state.update { it.copy(comments = it.comments.copy(isLoadingMore = true)) }
        scope.launch {
            try {
                val pageResult = repository.fetchThreadComments(
                    threadId = thread.id,
                    page = nextPage,
                    newestFirst = newestFirst,
                    dislikedIds = preferences.readDislikedIdSet(),
                )
                _state.update { s ->
                    val existingIds = s.comments.rawComments.mapTo(HashSet()) { it.id }
                    val merged = (s.comments.rawComments + pageResult.items.filter { it.id !in existingIds })
                        .toImmutableList()
                    s.copy(
                        comments = s.comments.copy(
                            rawComments = merged,
                            visibleComments = CommentContentParser.applyFilterAndSort(
                                comments = merged,
                                filter = s.filter,
                                hiddenIds = preferences.readHiddenIdSet(),
                            ),
                            isLoadingMore = false,
                            hasMore = pageResult.hasNextPage,
                            currentPage = pageResult.currentPage,
                            lastPage = pageResult.lastPage,
                        ),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        comments = it.comments.copy(isLoadingMore = false),
                        statusNotice = e.message ?: "Failed to load more comments",
                    )
                }
            }
        }
    }

    fun applyFilter(newFilter: CommentFilterState) {
        val prevSort = _state.value.filter.sortMode
        preferences.blurStrongProfanity().set(newFilter.blurProfanity)
        preferences.defaultSortMode().set(newFilter.sortMode)

        _state.update { s ->
            s.copy(
                filter = newFilter,
                comments = s.comments.copy(
                    visibleComments = CommentContentParser.applyFilterAndSort(
                        comments = s.comments.rawComments,
                        filter = newFilter,
                        hiddenIds = preferences.readHiddenIdSet(),
                    ),
                ),
            )
        }
        val orderDirectionChanged = (prevSort == CommentSortMode.OLDEST) != (newFilter.sortMode == CommentSortMode.OLDEST)
        val activeThread = _state.value.discovery.activeThread
        if (orderDirectionChanged && activeThread != null) {
            loadThreadComments(activeThread)
        }
    }

    fun updateInlineSearch(query: String) {
        _state.update { s ->
            val updatedFilter = s.filter.copy(searchQuery = query)
            s.copy(
                filter = updatedFilter,
                comments = s.comments.copy(
                    visibleComments = CommentContentParser.applyFilterAndSort(
                        comments = s.comments.rawComments,
                        filter = updatedFilter,
                        hiddenIds = preferences.readHiddenIdSet(),
                    ),
                ),
            )
        }
    }

    fun onComposerAction(action: ComposerAction) {
        when (action) {
            is ComposerAction.UpdateText -> {
                _state.update { it.copy(composer = it.composer.copy(text = action.text)) }
            }
            is ComposerAction.AppendSnippet -> {
                _state.update { s ->
                    val currentText = s.composer.text
                    val separator = if (currentText.isEmpty() || currentText.endsWith(" ") || currentText.endsWith("\n")) {
                        ""
                    } else {
                        " "
                    }
                    s.copy(composer = s.composer.copy(text = "$currentText$separator${action.snippet}"))
                }
            }
            is ComposerAction.SetEpisodeTag -> {
                _state.update { it.copy(composer = it.composer.copy(selectedEpisodeTag = action.episodeNumber)) }
            }
            ComposerAction.CancelTarget -> {
                _state.update {
                    it.copy(composer = it.composer.copy(replyingTo = null, editingComment = null))
                }
            }
            ComposerAction.Submit -> submitComposerComment()
        }
    }

    fun onMediaMatchAction(action: MediaMatchAction) {
        when (action) {
            MediaMatchAction.Open -> {
                val initialQuery = _state.value.discovery.matchedMedia?.bestTitle ?: animeTitle
                _state.update {
                    it.copy(
                        mediaMatch = MediaMatchDialogState(
                            isOpen = true,
                            query = initialQuery,
                            isSearching = true,
                        ),
                    )
                }
                runMediaSearch(initialQuery)
            }
            MediaMatchAction.Close -> {
                _state.update { it.copy(mediaMatch = it.mediaMatch.copy(isOpen = false)) }
            }
            is MediaMatchAction.UpdateQuery -> {
                _state.update { it.copy(mediaMatch = it.mediaMatch.copy(query = action.query)) }
            }
            MediaMatchAction.Search -> runMediaSearch(_state.value.mediaMatch.query)
            is MediaMatchAction.Select -> {
                preferences.setMediaOverride(animeId, action.media)
                _state.update {
                    it.copy(
                        mediaMatch = it.mediaMatch.copy(isOpen = false),
                        discovery = it.discovery.copy(matchedMedia = action.media),
                        statusNotice = "Matched ${action.media.bestTitle}",
                    )
                }
                when (_state.value.discovery.mode) {
                    ThreadDiscoveryMode.HIKARU -> resolveHikaruThreadAndLoad()
                    ThreadDiscoveryMode.FAMOUS_DISCUSSIONS -> loadFamousDiscussions()
                    ThreadDiscoveryMode.GLOBAL_SEARCH -> Unit
                }
            }
        }
    }

    fun onGifPickerAction(action: GifPickerAction) {
        when (action) {
            GifPickerAction.Open -> {
                val reaction = _state.value.gifPicker.selectedReaction
                _state.update { it.copy(gifPicker = it.gifPicker.copy(isOpen = true)) }
                if (_state.value.gifPicker.items.isEmpty()) {
                    loadGifReaction(reaction)
                }
            }
            GifPickerAction.Close -> {
                _state.update { it.copy(gifPicker = it.gifPicker.copy(isOpen = false)) }
            }
            is GifPickerAction.SelectReaction -> loadGifReaction(action.reaction)
            is GifPickerAction.PickUrl -> {
                val snippet = CommentContentParser.formatImageMarkdown(action.url)
                _state.update { it.copy(gifPicker = it.gifPicker.copy(isOpen = false)) }
                onComposerAction(ComposerAction.AppendSnippet(snippet))
            }
        }
    }

    private fun initializeSession() {
        loadJob?.cancel()
        loadJob = scope.launch {
            _state.update {
                it.copy(
                    discovery = it.discovery.copy(isLoadingThreads = true),
                    comments = it.comments.copy(isLoading = true),
                    errorMessage = null,
                )
            }
            try {
                val viewer = repository.fetchViewer()
                val media = resolveInitialMedia()
                _state.update {
                    it.copy(viewer = viewer, discovery = it.discovery.copy(matchedMedia = media))
                }
                if (media != null) {
                    val thread = repository.findOrCreateHikaruThread(media, animeTitle)
                    _state.update {
                        it.copy(
                            discovery = it.discovery.copy(
                                mode = ThreadDiscoveryMode.HIKARU,
                                activeThread = thread,
                                isLoadingThreads = false,
                                showThreadPicker = false,
                            ),
                        )
                    }
                    loadThreadCommentsSuspended(thread)
                } else {
                    _state.update {
                        it.copy(
                            discovery = it.discovery.copy(isLoadingThreads = false),
                            comments = it.comments.copy(isLoading = false),
                            errorMessage = "Could not match this anime on AniList. Tap the entry bar above to pick it manually.",
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        discovery = it.discovery.copy(isLoadingThreads = false),
                        comments = it.comments.copy(isLoading = false),
                        errorMessage = e.message ?: "Failed to load AniList comments",
                    )
                }
            }
        }
    }

    private suspend fun resolveInitialMedia(): AniListMatchedMedia? {
        preferences.getMediaOverride(animeId)?.let { return it.toMatchedMedia() }
        if (trackedAniListId != null && trackedAniListId > 0) {
            repository.getMediaById(trackedAniListId)?.let { return it }
        }
        return repository.searchMedia(animeTitle, perPage = 1).firstOrNull()
    }

    private fun resolveHikaruThreadAndLoad() {
        loadJob?.cancel()
        loadJob = scope.launch {
            val media = _state.value.discovery.matchedMedia ?: resolveInitialMedia()
            if (media == null) {
                _state.update {
                    it.copy(
                        errorMessage = "Match an AniList entry first to open its 光 Hikaru thread.",
                        comments = it.comments.copy(isLoading = false),
                    )
                }
                return@launch
            }
            _state.update {
                it.copy(
                    discovery = it.discovery.copy(matchedMedia = media, isLoadingThreads = true),
                    comments = it.comments.copy(isLoading = true),
                    errorMessage = null,
                )
            }
            try {
                val thread = repository.findOrCreateHikaruThread(media, animeTitle)
                _state.update {
                    it.copy(
                        discovery = it.discovery.copy(
                            activeThread = thread,
                            isLoadingThreads = false,
                            showThreadPicker = false,
                        ),
                    )
                }
                loadThreadCommentsSuspended(thread)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        discovery = it.discovery.copy(isLoadingThreads = false),
                        comments = it.comments.copy(isLoading = false),
                        errorMessage = e.message ?: "Failed to load 光 Hikaru thread",
                    )
                }
            }
        }
    }

    private fun loadFamousDiscussions() {
        loadJob?.cancel()
        loadJob = scope.launch {
            val media = _state.value.discovery.matchedMedia ?: resolveInitialMedia()
            if (media == null) {
                _state.update {
                    it.copy(
                        discovery = it.discovery.copy(isLoadingThreads = false, threads = persistentListOf()),
                        errorMessage = "Match an AniList entry to browse famous discussions.",
                    )
                }
                return@launch
            }
            _state.update {
                it.copy(
                    discovery = it.discovery.copy(
                        matchedMedia = media,
                        isLoadingThreads = true,
                        showThreadPicker = true,
                    ),
                    errorMessage = null,
                )
            }
            try {
                val page = repository.fetchFamousAnimeThreads(media.mediaId)
                _state.update {
                    it.copy(
                        discovery = it.discovery.copy(
                            threads = page.items,
                            hasMoreThreads = page.hasNextPage,
                            isLoadingThreads = false,
                        ),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        discovery = it.discovery.copy(isLoadingThreads = false),
                        errorMessage = e.message ?: "Failed to load discussions",
                    )
                }
            }
        }
    }

    private fun loadGlobalThreads(query: String) {
        loadJob?.cancel()
        loadJob = scope.launch {
            _state.update {
                it.copy(
                    discovery = it.discovery.copy(isLoadingThreads = true, showThreadPicker = true),
                    errorMessage = null,
                )
            }
            try {
                val page = repository.searchGlobalThreads(query)
                _state.update {
                    it.copy(
                        discovery = it.discovery.copy(
                            threads = page.items,
                            hasMoreThreads = page.hasNextPage,
                            isLoadingThreads = false,
                        ),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        discovery = it.discovery.copy(isLoadingThreads = false),
                        errorMessage = e.message ?: "Failed to search AniList threads",
                    )
                }
            }
        }
    }

    private fun loadThreadComments(thread: AniListForumThread) {
        loadJob?.cancel()
        loadJob = scope.launch { loadThreadCommentsSuspended(thread) }
    }

    private suspend fun loadThreadCommentsSuspended(thread: AniListForumThread) {
        _state.update { it.copy(comments = it.comments.copy(isLoading = true), errorMessage = null) }
        try {
            val newestFirst = _state.value.filter.sortMode != CommentSortMode.OLDEST
            val initialPage = if (newestFirst) INITIAL_NEWEST_PAGE_SENTINEL else 1
            val pageResult = repository.fetchThreadComments(
                threadId = thread.id,
                page = initialPage,
                newestFirst = newestFirst,
                dislikedIds = preferences.readDislikedIdSet(),
            )
            _state.update { s ->
                s.copy(
                    comments = CommentsListState(
                        rawComments = pageResult.items,
                        visibleComments = CommentContentParser.applyFilterAndSort(
                            comments = pageResult.items,
                            filter = s.filter,
                            hiddenIds = preferences.readHiddenIdSet(),
                        ),
                        totalCount = pageResult.total.coerceAtLeast(pageResult.items.size),
                        isLoading = false,
                        isLoadingMore = false,
                        hasMore = pageResult.hasNextPage,
                        currentPage = pageResult.currentPage,
                        lastPage = pageResult.lastPage,
                    ),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update {
                it.copy(
                    comments = it.comments.copy(isLoading = false),
                    errorMessage = e.message ?: "Failed to load comments",
                )
            }
        }
    }

    private fun toggleLike(commentId: Int) {
        scope.launch {
            try {
                val (newLikeCount, nowLiked) = repository.toggleCommentLike(commentId)
                if (nowLiked) preferences.clearDislike(commentId)
                mutateCommentById(commentId) { target ->
                    val nowDisliked = if (nowLiked) false else target.votes.isDisliked
                    target.copy(
                        votes = target.votes.copy(
                            likeCount = newLikeCount,
                            isLiked = nowLiked,
                            isDisliked = nowDisliked,
                            dislikeCount = if (nowDisliked) 1 else 0,
                        ),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(statusNotice = e.message ?: "Failed to update like") }
            }
        }
    }

    private fun toggleDislike(commentId: Int) {
        val nowDisliked = preferences.toggleDislike(commentId)
        val wasLiked = CommentTreeOps.findById(_state.value.comments.rawComments, commentId)?.votes?.isLiked == true
        mutateCommentById(commentId) { target ->
            target.copy(
                votes = target.votes.copy(
                    isDisliked = nowDisliked,
                    dislikeCount = if (nowDisliked) 1 else 0,
                ),
            )
        }
        if (nowDisliked && wasLiked) {
            scope.launch {
                try {
                    val (newLikeCount, isLiked) = repository.toggleCommentLike(commentId)
                    mutateCommentById(commentId) { target ->
                        target.copy(votes = target.votes.copy(likeCount = newLikeCount, isLiked = isLiked))
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Local dislike state remains intact if AniList unlike fails.
                }
            }
        }
    }

    private fun deleteComment(commentId: Int) {
        scope.launch {
            try {
                if (repository.deleteComment(commentId)) {
                    _state.update { s ->
                        val updatedRaw = CommentTreeOps.removeById(s.comments.rawComments, commentId)
                        s.copy(
                            comments = s.comments.copy(
                                rawComments = updatedRaw,
                                visibleComments = CommentContentParser.applyFilterAndSort(
                                    comments = updatedRaw,
                                    filter = s.filter,
                                    hiddenIds = preferences.readHiddenIdSet(),
                                ),
                                totalCount = (s.comments.totalCount - 1).coerceAtLeast(0),
                            ),
                            statusNotice = "Comment deleted",
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(statusNotice = e.message ?: "Failed to delete comment") }
            }
        }
    }

    private fun submitComposerComment() {
        val current = _state.value
        val thread = current.discovery.activeThread ?: return
        val body = current.composer.text.trim()
        if (body.isEmpty() || current.composer.isPosting) return

        _state.update { it.copy(composer = it.composer.copy(isPosting = true)) }
        scope.launch {
            try {
                val editing = current.composer.editingComment
                val replyingTo = current.composer.replyingTo
                if (editing != null) {
                    val updated = repository.editComment(
                        commentId = editing.id,
                        threadId = thread.id,
                        body = body,
                        episodeTag = current.composer.selectedEpisodeTag,
                        dislikedIds = preferences.readDislikedIdSet(),
                    )
                    mutateCommentById(editing.id) { updated.copy(childComments = it.childComments) }
                    _state.update {
                        it.copy(
                            composer = ComposerState(selectedEpisodeTag = it.composer.selectedEpisodeTag),
                            statusNotice = "Comment updated",
                        )
                    }
                } else {
                    val posted = repository.postComment(
                        threadId = thread.id,
                        body = body,
                        episodeTag = current.composer.selectedEpisodeTag,
                        parentCommentId = replyingTo?.id,
                        dislikedIds = preferences.readDislikedIdSet(),
                    )
                    _state.update { s ->
                        val updatedRaw = if (replyingTo != null) {
                            CommentTreeOps.appendReply(s.comments.rawComments, replyingTo.id, posted)
                        } else {
                            (listOf(posted) + s.comments.rawComments).toImmutableList()
                        }
                        s.copy(
                            comments = s.comments.copy(
                                rawComments = updatedRaw,
                                visibleComments = CommentContentParser.applyFilterAndSort(
                                    comments = updatedRaw,
                                    filter = s.filter,
                                    hiddenIds = preferences.readHiddenIdSet(),
                                ),
                                totalCount = s.comments.totalCount + 1,
                            ),
                            composer = ComposerState(selectedEpisodeTag = s.composer.selectedEpisodeTag),
                            statusNotice = if (replyingTo != null) "Reply posted" else "Comment posted",
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        composer = it.composer.copy(isPosting = false),
                        statusNotice = e.message ?: "Failed to post comment",
                    )
                }
            }
        }
    }

    private fun runMediaSearch(query: String) {
        mediaSearchJob?.cancel()
        mediaSearchJob = scope.launch {
            _state.update { it.copy(mediaMatch = it.mediaMatch.copy(isSearching = true)) }
            try {
                val results = repository.searchMedia(query)
                _state.update {
                    it.copy(mediaMatch = it.mediaMatch.copy(results = results, isSearching = false))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        mediaMatch = it.mediaMatch.copy(isSearching = false),
                        statusNotice = e.message ?: "AniList search failed",
                    )
                }
            }
        }
    }

    private fun loadGifReaction(reaction: String) {
        gifJob?.cancel()
        gifJob = scope.launch {
            _state.update {
                it.copy(gifPicker = it.gifPicker.copy(selectedReaction = reaction, isLoading = true))
            }
            try {
                val items = repository.fetchGifReactions(reaction)
                _state.update {
                    it.copy(gifPicker = it.gifPicker.copy(items = items, isLoading = false))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.update { it.copy(gifPicker = it.gifPicker.copy(isLoading = false)) }
            }
        }
    }

    private fun mutateCommentById(
        commentId: Int,
        transform: (AniListThreadComment) -> AniListThreadComment,
    ) {
        _state.update { s ->
            val updatedRaw = CommentTreeOps.updateById(s.comments.rawComments, commentId, transform)
            s.copy(
                comments = s.comments.copy(
                    rawComments = updatedRaw,
                    visibleComments = CommentContentParser.applyFilterAndSort(
                        comments = updatedRaw,
                        filter = s.filter,
                        hiddenIds = preferences.readHiddenIdSet(),
                    ),
                ),
            )
        }
    }

}

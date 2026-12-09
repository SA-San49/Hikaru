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
    initialTrackedAniListId: Int?,
    initialEpisodeNumber: Int?,
    private val repository: AniListCommentsRepository = AniListCommentsRepository(),
    private val preferences: AniListCommentsPreferences = Injekt.get(),
) {
    private var trackedAniListId: Int? = initialTrackedAniListId

    private val _state = MutableStateFlow(
        AniListCommentsUiState(
            isLoggedIn = repository.isLoggedIn,
            composer = ComposerState(text = preferences.getComposerDraft(animeId)),
            filter = CommentFilterState(
                sortMode = preferences.defaultSortMode().get(),
                currentEpisodeNumber = initialEpisodeNumber,
                blurProfanity = preferences.blurStrongProfanity().get(),
            ),
        ),
    )
    val state: StateFlow<AniListCommentsUiState> = _state.asStateFlow()

    private var loadJob: Job? = null
    private var gifJob: Job? = null
    private val pendingLikeIds = HashSet<Int>()

    init {
        hydrateFromLocalCache()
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

    fun updateScreenContext(
        newTrackedAniListId: Int?,
        newEpisodeNumber: Int?,
    ) {
        val prevEp = _state.value.filter.currentEpisodeNumber
        if (prevEp != newEpisodeNumber) {
            _state.update { s ->
                val updatedFilter = s.filter.copy(currentEpisodeNumber = newEpisodeNumber)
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
        val prevTracked = trackedAniListId
        trackedAniListId = newTrackedAniListId
        val activeMediaId = _state.value.discovery.matchedMedia?.mediaId
        val trackedChanged = newTrackedAniListId != null &&
            newTrackedAniListId > 0 &&
            newTrackedAniListId != prevTracked
        if (trackedChanged && newTrackedAniListId != activeMediaId && repository.isLoggedIn) {
            initializeSession()
        }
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
                    preferences.setComposerDraft(animeId, nextText)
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
                _state.update { s ->
                    if (s.composer.editingComment == null) {
                        preferences.setComposerDraft(animeId, action.text)
                    }
                    s.copy(composer = s.composer.copy(text = action.text))
                }
            }
            is ComposerAction.AppendSnippet -> {
                _state.update { s ->
                    val currentText = s.composer.text
                    val separator = if (currentText.isEmpty() || currentText.endsWith(" ") || currentText.endsWith("\n")) {
                        ""
                    } else {
                        " "
                    }
                    val updatedText = "$currentText$separator${action.snippet}"
                    if (s.composer.editingComment == null) {
                        preferences.setComposerDraft(animeId, updatedText)
                    }
                    s.copy(composer = s.composer.copy(text = updatedText))
                }
            }
            is ComposerAction.SetEpisodeTag -> {
                _state.update { it.copy(composer = it.composer.copy(selectedEpisodeTag = action.episodeNumber)) }
            }
            ComposerAction.CancelTarget -> {
                _state.update { s ->
                    val restoredText = if (s.composer.editingComment != null) {
                        preferences.getComposerDraft(animeId)
                    } else {
                        s.composer.text
                    }
                    s.copy(
                        composer = s.composer.copy(
                            replyingTo = null,
                            editingComment = null,
                            text = restoredText,
                        ),
                    )
                }
            }
            ComposerAction.Submit -> submitComposerComment()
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

    private fun hydrateFromLocalCache() {
        val pinnedMedia = preferences.getPinnedMedia(animeId) ?: return
        val effectiveMediaId = trackedAniListId?.takeIf { it > 0 } ?: pinnedMedia.mediaId
        val threadId = preferences.getCanonicalThreadId(effectiveMediaId)
        val snapshot = threadId?.let { preferences.getThreadSnapshot(it) }
        if (snapshot != null) {
            val cachedThread = snapshot.toThread()
            val cachedComments = snapshot.toComments(preferences.readDislikedIdSet())
            _state.update { s ->
                s.copy(
                    discovery = s.discovery.copy(
                        matchedMedia = pinnedMedia,
                        activeThread = cachedThread,
                    ),
                    comments = CommentsListState(
                        rawComments = cachedComments,
                        visibleComments = CommentContentParser.applyFilterAndSort(
                            comments = cachedComments,
                            filter = s.filter,
                            hiddenIds = preferences.readHiddenIdSet(),
                        ),
                        totalCount = snapshot.totalCount.coerceAtLeast(cachedComments.size),
                    ),
                )
            }
        } else {
            _state.update { s ->
                s.copy(discovery = s.discovery.copy(matchedMedia = pinnedMedia))
            }
        }
    }

    private fun initializeSession() {
        loadJob?.cancel()
        loadJob = scope.launch {
            val hasCachedComments = _state.value.comments.rawComments.isNotEmpty()
            _state.update {
                it.copy(
                    discovery = it.discovery.copy(isLoadingThreads = !hasCachedComments),
                    comments = it.comments.copy(isLoading = !hasCachedComments),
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
                    val cachedThreadId = preferences.getCanonicalThreadId(media.mediaId)
                    val lookup = repository.findHikaruThread(media = media, cachedThreadId = cachedThreadId)
                    if (lookup.cachedIdWasStale) {
                        preferences.clearCanonicalThreadId(media.mediaId)
                    }
                    val resolvedThread = lookup.thread
                    if (resolvedThread != null) {
                        preferences.saveCanonicalThreadId(media.mediaId, resolvedThread.id)
                        _state.update {
                            it.copy(
                                discovery = it.discovery.copy(
                                    mode = ThreadDiscoveryMode.HIKARU,
                                    activeThread = resolvedThread,
                                    isLoadingThreads = false,
                                    showThreadPicker = false,
                                ),
                            )
                        }
                        loadThreadCommentsSuspended(resolvedThread, showLoading = !hasCachedComments)
                    } else {
                        _state.update {
                            it.copy(
                                discovery = it.discovery.copy(
                                    mode = ThreadDiscoveryMode.HIKARU,
                                    activeThread = null,
                                    isLoadingThreads = false,
                                    showThreadPicker = false,
                                ),
                                comments = CommentsListState(),
                            )
                        }
                    }
                } else {
                    _state.update {
                        it.copy(
                            discovery = it.discovery.copy(isLoadingThreads = false),
                            comments = it.comments.copy(isLoading = false),
                            errorMessage = "Could not match \"$animeTitle\" to an AniList anime entry.",
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val stillHasCached = _state.value.comments.rawComments.isNotEmpty()
                _state.update {
                    it.copy(
                        discovery = it.discovery.copy(isLoadingThreads = false),
                        comments = it.comments.copy(isLoading = false),
                        errorMessage = if (stillHasCached) null else e.message ?: "Failed to load AniList comments",
                        statusNotice = if (stillHasCached) e.message ?: "Offline · showing saved comments" else null,
                    )
                }
            }
        }
    }

    private suspend fun resolveInitialMedia(): AniListMatchedMedia? {
        val tracked = trackedAniListId?.takeIf { it > 0 }
        val pinned = preferences.getPinnedMedia(animeId)
        if (tracked != null) {
            if (pinned != null && pinned.mediaId == tracked) {
                return pinned
            }
            val fetched = repository.getMediaById(tracked)
            if (fetched != null) {
                preferences.savePinnedMedia(animeId, fetched)
                return fetched
            }
        }
        if (pinned != null) {
            return pinned
        }
        val matched = repository.findBestMediaMatch(animeTitle)
        if (matched != null) {
            preferences.savePinnedMedia(animeId, matched)
        }
        return matched
    }

    private fun resolveHikaruThreadAndLoad() {
        loadJob?.cancel()
        loadJob = scope.launch {
            val media = _state.value.discovery.matchedMedia ?: resolveInitialMedia()
            if (media == null) {
                _state.update {
                    it.copy(
                        errorMessage = "Could not match \"$animeTitle\" to an AniList anime entry.",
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
                val cachedThreadId = preferences.getCanonicalThreadId(media.mediaId)
                val lookup = repository.findHikaruThread(media = media, cachedThreadId = cachedThreadId)
                if (lookup.cachedIdWasStale) {
                    preferences.clearCanonicalThreadId(media.mediaId)
                }
                val thread = lookup.thread
                if (thread != null) {
                    preferences.saveCanonicalThreadId(media.mediaId, thread.id)
                    _state.update {
                        it.copy(
                            discovery = it.discovery.copy(
                                activeThread = thread,
                                isLoadingThreads = false,
                                showThreadPicker = false,
                            ),
                        )
                    }
                    loadThreadCommentsSuspended(thread, showLoading = true)
                } else {
                    _state.update {
                        it.copy(
                            discovery = it.discovery.copy(
                                activeThread = null,
                                isLoadingThreads = false,
                                showThreadPicker = false,
                            ),
                            comments = CommentsListState(),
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
                        errorMessage = "Could not match \"$animeTitle\" to an AniList anime entry.",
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
        loadJob = scope.launch { loadThreadCommentsSuspended(thread, showLoading = true) }
    }

    private suspend fun loadThreadCommentsSuspended(
        thread: AniListForumThread,
        showLoading: Boolean,
    ) {
        if (showLoading) {
            _state.update { it.copy(comments = it.comments.copy(isLoading = true), errorMessage = null) }
        } else {
            _state.update { it.copy(errorMessage = null) }
        }
        try {
            val newestFirst = _state.value.filter.sortMode != CommentSortMode.OLDEST
            val initialPage = if (newestFirst) INITIAL_NEWEST_PAGE_SENTINEL else 1
            val pageResult = repository.fetchThreadComments(
                threadId = thread.id,
                page = initialPage,
                newestFirst = newestFirst,
                dislikedIds = preferences.readDislikedIdSet(),
            )
            val resolvedTotal = pageResult.total.coerceAtLeast(pageResult.items.size)
            preferences.saveThreadSnapshot(thread, pageResult.items, resolvedTotal)
            _state.update { s ->
                s.copy(
                    comments = CommentsListState(
                        rawComments = pageResult.items,
                        visibleComments = CommentContentParser.applyFilterAndSort(
                            comments = pageResult.items,
                            filter = s.filter,
                            hiddenIds = preferences.readHiddenIdSet(),
                        ),
                        totalCount = resolvedTotal,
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
            val hasSaved = _state.value.comments.rawComments.isNotEmpty()
            _state.update {
                it.copy(
                    comments = it.comments.copy(isLoading = false),
                    errorMessage = if (hasSaved) null else e.message ?: "Failed to load comments",
                    statusNotice = if (hasSaved) e.message ?: "Refresh failed · showing cached comments" else null,
                )
            }
        }
    }

    private fun toggleLike(commentId: Int) {
        if (!pendingLikeIds.add(commentId)) return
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
            } finally {
                pendingLikeIds.remove(commentId)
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
                        val newTotal = (s.comments.totalCount - 1).coerceAtLeast(0)
                        s.discovery.activeThread?.let { activeThread ->
                            preferences.saveThreadSnapshot(activeThread, updatedRaw, newTotal)
                        }
                        s.copy(
                            comments = s.comments.copy(
                                rawComments = updatedRaw,
                                visibleComments = CommentContentParser.applyFilterAndSort(
                                    comments = updatedRaw,
                                    filter = s.filter,
                                    hiddenIds = preferences.readHiddenIdSet(),
                                ),
                                totalCount = newTotal,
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
        val body = current.composer.text.trim()
        if (body.isEmpty() || current.composer.isPosting) return
        if (!CommentContentParser.isValidCommentSubmission(body)) {
            _state.update { it.copy(statusNotice = "Please enter a longer comment before posting.") }
            return
        }

        val existingThread = current.discovery.activeThread
        val matchedMedia = current.discovery.matchedMedia
        val canLazyCreate = existingThread == null &&
            current.discovery.mode == ThreadDiscoveryMode.HIKARU &&
            matchedMedia != null
        if (existingThread == null && !canLazyCreate) return

        if (existingThread == null && canLazyCreate) {
            val viewerId = current.viewer?.id ?: 0
            val nowMs = System.currentTimeMillis()
            val gate = ThreadCreationRateLimiter.evaluate(
                recentTimestampsMs = preferences.getThreadCreationTimestamps(viewerId),
                nowMs = nowMs,
            )
            if (gate is ThreadCreationGateResult.RateLimited) {
                _state.update { it.copy(statusNotice = gate.message) }
                return
            }
        }
        _state.update { it.copy(composer = it.composer.copy(isPosting = true)) }
        scope.launch {
            try {
                val targetThread = if (existingThread != null) {
                    existingThread
                } else {
                    val ensured = repository.ensureHikaruThreadForPost(
                        media = matchedMedia!!,
                        fallbackAnimeTitle = animeTitle,
                        cachedThreadId = preferences.getCanonicalThreadId(matchedMedia.mediaId),
                    )
                    if (ensured.createdNew) {
                        val viewerId = _state.value.viewer?.id ?: 0
                        preferences.recordThreadCreation(viewerId, System.currentTimeMillis())
                    }
                    ensured.thread
                }
                if (current.discovery.mode == ThreadDiscoveryMode.HIKARU && matchedMedia != null) {
                    preferences.saveCanonicalThreadId(matchedMedia.mediaId, targetThread.id)
                }

                val editing = current.composer.editingComment
                val replyingTo = current.composer.replyingTo
                if (editing != null) {
                    val updated = repository.editComment(
                        commentId = editing.id,
                        threadId = targetThread.id,
                        body = body,
                        episodeTag = current.composer.selectedEpisodeTag,
                        dislikedIds = preferences.readDislikedIdSet(),
                    )
                    mutateCommentById(editing.id) { updated.copy(childComments = it.childComments) }
                    _state.update {
                        it.copy(
                            composer = ComposerState(
                                text = preferences.getComposerDraft(animeId),
                                selectedEpisodeTag = it.composer.selectedEpisodeTag,
                            ),
                            statusNotice = "Comment updated",
                        )
                    }
                } else {
                    val posted = repository.postComment(
                        threadId = targetThread.id,
                        body = body,
                        episodeTag = current.composer.selectedEpisodeTag,
                        parentCommentId = replyingTo?.id,
                        dislikedIds = preferences.readDislikedIdSet(),
                    )
                    preferences.setComposerDraft(animeId, "")
                    _state.update { s ->
                        val updatedRaw = if (replyingTo != null) {
                            CommentTreeOps.appendReply(s.comments.rawComments, replyingTo.id, posted)
                        } else {
                            (listOf(posted) + s.comments.rawComments).toImmutableList()
                        }
                        val newTotal = s.comments.totalCount + 1
                        preferences.saveThreadSnapshot(targetThread, updatedRaw, newTotal)
                        s.copy(
                            discovery = s.discovery.copy(activeThread = targetThread),
                            comments = s.comments.copy(
                                rawComments = updatedRaw,
                                visibleComments = CommentContentParser.applyFilterAndSort(
                                    comments = updatedRaw,
                                    filter = s.filter,
                                    hiddenIds = preferences.readHiddenIdSet(),
                                ),
                                totalCount = newTotal,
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
            s.discovery.activeThread?.let { activeThread ->
                preferences.saveThreadSnapshot(activeThread, updatedRaw, s.comments.totalCount)
            }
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

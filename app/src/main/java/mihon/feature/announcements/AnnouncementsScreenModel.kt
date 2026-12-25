package mihon.feature.announcements

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.tachiyomi.data.comments.CommentsRepository
import eu.kanade.tachiyomi.data.comments.model.CommentAnnouncement
import eu.kanade.tachiyomi.data.comments.model.CommentItem
import eu.kanade.tachiyomi.data.comments.model.CommentSort
import eu.kanade.tachiyomi.data.comments.model.CommentumIdentity
import eu.kanade.tachiyomi.data.comments.model.ResolvedCommentMedia
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableMap
import android.content.Context
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

@Suppress("TooManyFunctions")
class AnnouncementsScreenModel(
    private val context: Context = Injekt.get(),
    private val repository: AnnouncementsRepository = AnnouncementsRepository(),
    private val preferences: AnnouncementsPreferences = Injekt.get(),
    private val commentsRepository: CommentsRepository = Injekt.get(),
) : StateScreenModel<AnnouncementsScreenModel.State>(
    repository.getCached()?.let { cached ->
        State.Success(
            allEntries = cached.toImmutableList(),
            selectedCategory = parseSavedCategory(preferences.categoryFilter().get()),
            fetchScope = preferences.fetchScope().get(),
            libraryRadarOnly = preferences.libraryRadarOnly().get(),
            libraryMatches = persistentMapOf(),
            sort = preferences.sort().get(),
            sequelOnly = preferences.sequelOnly().get(),
            includeAdult = preferences.includeAdult().get(),
            lockBanner = preferences.lockBanner().get(),
            showCatalog = preferences.showCatalog().get(),
            autoRefresh = preferences.autoRefresh().get(),
            notifyReleaseDates = preferences.notifyReleaseDates().get(),
            lastAutoRefreshAt = preferences.lastAutoRefreshAt().get(),
            lastAutoRefreshNewCount = preferences.lastAutoRefreshNewCount().get(),
            lastAutoRefreshSucceeded = preferences.lastAutoRefreshSucceeded().get(),
            fullCacheLoadedTitles = preferences.fullCacheLoadedTitles().get(),
            cachedSavedCount = repository.cacheStats().savedCount,
            cachedTempCount = repository.cacheStats().tempCount,
            fromCache = true,
        )
    } ?: State.Loading,
) {

    var showFiltersDialog by mutableStateOf(false)
        private set

    var isRefreshing by mutableStateOf(false)
        private set

    var selectedSectionIndex by mutableIntStateOf(SECTION_ANIME)
        private set

    private val _appState = MutableStateFlow(AppAnnouncementsState())
    val appState: StateFlow<AppAnnouncementsState> = _appState.asStateFlow()

    private val _snackbarMessages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val snackbarMessages: SharedFlow<String> = _snackbarMessages.asSharedFlow()

    init {
        screenModelScope.launch {
            commentsRepository.announcementSyncVersion
                .drop(1)
                .collectLatest {
                    loadAppAnnouncements(forceRefresh = true)
                }
        }
        (mutableState.value as? State.Success)?.let { cachedSuccess ->
            refreshLibraryMatches(cachedSuccess.allEntries, forceRefresh = false)
        }
    }

    fun selectSection(index: Int) {
        selectedSectionIndex = index.coerceIn(SECTION_ANIME, SECTION_APP)
        if (selectedSectionIndex == SECTION_APP) {
            ensureAppAnnouncementsLoaded()
        }
    }

    fun openFilters() {
        refreshAutoRefreshStatus()
        showFiltersDialog = true
    }

    fun refreshAutoRefreshStatus() {
        val current = mutableState.value as? State.Success ?: return
        val stats = repository.cacheStats()
        val reconciledEntries = if (!current.fullCacheLoadedTitles && stats.tempCount == 0 &&
            current.allEntries.size > stats.savedCount
        ) {
            repository.getCached()?.toImmutableList() ?: current.allEntries
        } else {
            current.allEntries
        }
        val resetPagination = reconciledEntries.size < current.allEntries.size
        if (resetPagination) {
            nextExtraPage = repository.getNextUnloadedPage(7)
        }
        mutableState.value = current.copy(
            allEntries = reconciledEntries,
            lastAutoRefreshAt = preferences.lastAutoRefreshAt().get(),
            lastAutoRefreshNewCount = preferences.lastAutoRefreshNewCount().get(),
            lastAutoRefreshSucceeded = preferences.lastAutoRefreshSucceeded().get(),
            fullCacheLoadedTitles = preferences.fullCacheLoadedTitles().get(),
            cachedSavedCount = stats.savedCount,
            cachedTempCount = stats.tempCount,
            hasMorePages = if (resetPagination) true else current.hasMorePages,
            loadMoreStatus = if (resetPagination) LoadMoreStatus.IDLE else current.loadMoreStatus,
            loadMoreMessage = if (resetPagination) null else current.loadMoreMessage,
        )
    }

    fun closeFilters() {
        showFiltersDialog = false
    }

    data class AppAnnouncementsState(
        val items: ImmutableList<CommentAnnouncement> = persistentListOf(),
        val isLoading: Boolean = false,
        val isRefreshing: Boolean = false,
        val error: String? = null,
        val expandedId: Long? = null,
        val loadingDetailId: Long? = null,
        val repliesExpandedId: Long? = null,
        val engagementById: ImmutableMap<Long, AnnouncementEngagementState> = persistentMapOf(),
        val currentIdentity: CommentumIdentity? = null,
        val isSignedInForComments: Boolean = false,
        val seenIds: Set<String> = emptySet(),
        val readIds: Set<String> = emptySet(),
    ) {
        val hasUnreadBadge: Boolean
            get() = items.any { !it.isRead && it.id.toString() !in seenIds && it.id.toString() !in readIds }

        val unreadCount: Int
            get() = items.count { !it.isRead && it.id.toString() !in readIds }
    }

    enum class LoadMoreStatus {
        IDLE,
        LOADING,
        ERROR,
        RATE_LIMITED,
        END_REACHED,
    }

    sealed interface State {
        data object Loading : State

        data class Success(
            val allEntries: ImmutableList<AnnouncementEntry>,
            val selectedCategory: AnnouncementCategory?,
            val fetchScope: AnnouncementFetchScope,
            val libraryRadarOnly: Boolean,
            val libraryMatches: ImmutableMap<Int, LibraryRelationMatch>,
            val isScanningLibrary: Boolean = false,
            val libraryScanStatus: String? = null,
            val sequelOnly: Boolean = false,
            val sort: AnnouncementSort,
            val includeAdult: Boolean,
            val lockBanner: Boolean,
            val showCatalog: Boolean,
            val autoRefresh: AnnouncementAutoRefresh,
            val notifyReleaseDates: Boolean = true,
            val lastAutoRefreshAt: Long = 0L,
            val lastAutoRefreshNewCount: Int = 0,
            val lastAutoRefreshSucceeded: Boolean = true,
            val fullCacheLoadedTitles: Boolean = false,
            val cachedSavedCount: Int = 0,
            val cachedTempCount: Int = 0,
            val isLoadingMore: Boolean = false,
            val hasMorePages: Boolean = true,
            val loadMoreStatus: LoadMoreStatus = LoadMoreStatus.IDLE,
            val loadMoreMessage: String? = null,
            val lastLoadedBatchCount: Int = 0,
            val fromCache: Boolean,
        ) : State {

            val filteredEntries: ImmutableList<AnnouncementEntry> by lazy {
                allEntries
                    .asSequence()
                    .filter { selectedCategory == null || it.category == selectedCategory }
                    .filter { !sequelOnly || it.isSequelEntry() }
                    .filter { !libraryRadarOnly || libraryMatches.containsKey(it.mediaId) }
                    .filter { includeAdult || !it.isEffectiveAdult() }
                    .let { entries ->
                        when (sort) {
                            AnnouncementSort.AIRING_SOON -> entries.sortedWith(
                                compareBy<AnnouncementEntry> { it.exactReleaseDate ?: Long.MAX_VALUE }
                                    .thenBy { it.title.lowercase() },
                            )
                            AnnouncementSort.LATEST_ADDED -> entries.sortedWith(
                                compareByDescending<AnnouncementEntry> { it.mediaId }
                                    .thenBy { it.title.lowercase() },
                            )
                            AnnouncementSort.POPULARITY -> entries.sortedWith(
                                compareByDescending<AnnouncementEntry> { it.popularity ?: -1 }
                                    .thenBy { it.title.lowercase() },
                            )
                            AnnouncementSort.SCORE -> entries.sortedWith(
                                compareByDescending<AnnouncementEntry> { it.score ?: -1 }
                                    .thenBy { it.title.lowercase() },
                            )
                            AnnouncementSort.TITLE -> entries.sortedBy { it.title.lowercase() }
                        }
                    }
                    .toList()
                    .toImmutableList()
            }

            val libraryMatchCount: Int by lazy {
                allEntries.count { entry ->
                    (includeAdult || !entry.isEffectiveAdult()) && libraryMatches.containsKey(entry.mediaId)
                }
            }

            val sequelCount: Int by lazy {
                allEntries.count { entry ->
                    (includeAdult || !entry.isEffectiveAdult()) &&
                        (!libraryRadarOnly || libraryMatches.containsKey(entry.mediaId)) &&
                        entry.isSequelEntry()
                }
            }

            val categoryCounts: Map<AnnouncementCategory, Int> by lazy {
                allEntries
                    .asSequence()
                    .filter { !sequelOnly || it.isSequelEntry() }
                    .filter { !libraryRadarOnly || libraryMatches.containsKey(it.mediaId) }
                    .filter { includeAdult || !it.isEffectiveAdult() }
                    .groupingBy { it.category }
                    .eachCount()
            }

            val hasContentFilters: Boolean
                get() = selectedCategory != null || libraryRadarOnly || sequelOnly
        }

        data class Error(val cachedEntries: ImmutableList<AnnouncementEntry>) : State
    }

    private var hasTriggeredInitialLoad = false
    private var hasTriggeredAppLoad = false

    fun ensureLoaded() {
        if (!hasTriggeredInitialLoad) {
            hasTriggeredInitialLoad = true
            (mutableState.value as? State.Success)?.let { cached ->
                refreshLibraryMatches(cached.allEntries, forceRefresh = false)
            }
            load()
        }
        ensureAppAnnouncementsLoaded()
    }

    fun refreshIfAutoDue() {
        if (!hasTriggeredInitialLoad) return
        if (!isRefreshing && repository.isAutoRefreshDue()) {
            load(forceRefresh = false)
        }
    }

    fun ensureAppAnnouncementsLoaded() {
        if (!hasTriggeredAppLoad) {
            hasTriggeredAppLoad = true
            loadAppAnnouncements(forceRefresh = false)
        }
    }


    private var nextExtraPage = repository.getNextUnloadedPage(7)
    private var loadMoreInFlight = false
    private var hasMoreSfw = true
    private var hasMoreAdult = true
    private var rateLimitRetryAtMs = 0L

    fun loadMoreAnnouncements(forceRecheck: Boolean = false) {
        val current = mutableState.value as? State.Success ?: return
        if (loadMoreInFlight || isRefreshing) return
        if (!forceRecheck && (!current.hasMorePages || current.loadMoreStatus != LoadMoreStatus.IDLE)) return
        val now = System.currentTimeMillis()
        if (now < rateLimitRetryAtMs) {
            val waitSec = ((rateLimitRetryAtMs - now + 999L) / 1000L).coerceAtLeast(1L)
            mutableState.value = current.copy(
                loadMoreStatus = LoadMoreStatus.RATE_LIMITED,
                loadMoreMessage = "AniList rate limit protection — try again in ${waitSec}s",
            )
            return
        }
        val targetPage = if (forceRecheck && !current.hasMorePages) {
            (nextExtraPage - 1).coerceAtLeast(7)
        } else {
            nextExtraPage
        }
        loadMoreInFlight = true
        mutableState.value = current.copy(
            isLoadingMore = true,
            loadMoreStatus = LoadMoreStatus.LOADING,
            loadMoreMessage = null,
        )
        screenModelScope.launch {
            try {
                val result = runCatching {
                    repository.loadMorePage(
                        page = targetPage,
                        includeAdult = current.includeAdult,
                    )
                }
                val latest = mutableState.value as? State.Success ?: return@launch
                val outcome = result.getOrElse { err ->
                    val isRateLimited = err is RateLimitedException ||
                        err.message?.contains("429") == true
                    if (isRateLimited) {
                        val waitMs = (err as? RateLimitedException)?.retryAfterMs ?: 10_000L
                        rateLimitRetryAtMs = System.currentTimeMillis() + waitMs
                        val waitSec = ((waitMs + 999L) / 1000L).coerceAtLeast(1L)
                        mutableState.value = latest.copy(
                            isLoadingMore = false,
                            loadMoreStatus = LoadMoreStatus.RATE_LIMITED,
                            loadMoreMessage = "AniList rate limit hit — retry in ${waitSec}s",
                        )
                    } else {
                        rateLimitRetryAtMs = System.currentTimeMillis() + 3_000L
                        mutableState.value = latest.copy(
                            isLoadingMore = false,
                            loadMoreStatus = LoadMoreStatus.ERROR,
                            loadMoreMessage = "Couldn't load more titles from AniList. Tap to retry.",
                        )
                    }
                    return@launch
                }
                hasMoreSfw = outcome.hasNextPageMain
                if (current.includeAdult) {
                    hasMoreAdult = outcome.hasNextPageAdult
                }
                val stillHasMore = hasMoreSfw || (latest.includeAdult && hasMoreAdult)
                nextExtraPage = if (stillHasMore) outcome.page + 1 else outcome.page
                val existingIds = latest.allEntries.asSequence().map { it.mediaId }.toHashSet()
                val appended = outcome.newEntries.filter { it.mediaId !in existingIds }
                val merged = (latest.allEntries + appended).toImmutableList()
                val stats = repository.cacheStats()
                val status = if (stillHasMore) LoadMoreStatus.IDLE else LoadMoreStatus.END_REACHED
                val message = when {
                    !stillHasMore && appended.isNotEmpty() ->
                        "Loaded +${appended.size} more titles. No more left from AniList."
                    !stillHasMore ->
                        "All ${merged.size} loaded titles reached — no more titles left from AniList."
                    appended.isNotEmpty() ->
                        "Loaded +${appended.size} more titles (${merged.size} loaded)"
                    else -> null
                }
                mutableState.value = latest.copy(
                    allEntries = merged,
                    isLoadingMore = false,
                    hasMorePages = stillHasMore,
                    loadMoreStatus = status,
                    loadMoreMessage = message,
                    lastLoadedBatchCount = appended.size,
                    cachedSavedCount = stats.savedCount,
                    cachedTempCount = stats.tempCount,
                )
                if (forceRecheck && !stillHasMore && appended.isEmpty()) {
                    _snackbarMessages.tryEmit("No more new titles left from AniList (${merged.size} loaded)")
                } else if (forceRecheck && appended.isNotEmpty()) {
                    _snackbarMessages.tryEmit("Loaded ${appended.size} new title(s) from AniList")
                }
                if (appended.isNotEmpty()) {
                    refreshLibraryMatches(merged, forceRefresh = false)
                }
            } finally {
                loadMoreInFlight = false
            }
        }
    }

    fun refreshActiveSection() {
        if (selectedSectionIndex == SECTION_APP) {
            loadAppAnnouncements(forceRefresh = true, notifyUser = true)
        } else {
            load(forceRefresh = true, notifyUser = true)
        }
    }

    fun load(forceRefresh: Boolean = false, notifyUser: Boolean = false) {
        if (forceRefresh && isRefreshing) return
        screenModelScope.launch {
            val previous = mutableState.value as? State.Success
            if (previous == null) {
                mutableState.value = State.Loading
            } else if (forceRefresh) {
                isRefreshing = true
            }
            try {
                val result = repository.getAnnouncements(forceRefresh)
                applyResult(previous, result)
                (mutableState.value as? State.Success)?.let { latest ->
                    refreshLibraryMatches(latest.allEntries, forceRefresh = forceRefresh)
                }
                if (notifyUser) {
                    when (result) {
                        is AnnouncementsRepository.Result.Success ->
                            _snackbarMessages.tryEmit("Announcements refreshed (${result.entries.size} titles)")
                        is AnnouncementsRepository.Result.Failure -> {
                            val detail = result.error.message?.take(140)?.takeIf { it.isNotBlank() }
                            val msg = if (detail != null) {
                                "Refresh failed ($detail) — showing saved data"
                            } else {
                                "Couldn't refresh announcements — showing saved data"
                            }
                            _snackbarMessages.tryEmit(msg)
                        }
                    }
                }
            } finally {
                isRefreshing = false
            }
        }
    }

    private var libraryScanInFlight = false

    private fun refreshLibraryMatches(entries: List<AnnouncementEntry>, forceRefresh: Boolean) {
        if (entries.isEmpty() || (libraryScanInFlight && !forceRefresh)) return
        libraryScanInFlight = true
        (mutableState.value as? State.Success)?.let { current ->
            mutableState.value = current.copy(
                isScanningLibrary = true,
                libraryScanStatus = "Checking cached library matches…",
            )
        }
        screenModelScope.launch {
            try {
                val matches = runCatching {
                    repository.getLibraryMatches(
                        entries = entries,
                        forceRefresh = forceRefresh,
                        onProgress = { progress, partialMatches ->
                            val latest = mutableState.value as? State.Success ?: return@getLibraryMatches
                            val statusText = if (progress.isComplete) {
                                if (progress.totalCount == 0) {
                                    "Your library is empty"
                                } else {
                                    "Ready · ${progress.totalCount} titles checked · ${progress.matchesFound} matched"
                                }
                            } else {
                                "Scanning library (${progress.checkedCount}/${progress.totalCount}) · ${progress.matchesFound} found"
                            }
                            mutableState.value = latest.copy(
                                libraryMatches = partialMatches.toImmutableMap(),
                                isScanningLibrary = !progress.isComplete,
                                libraryScanStatus = statusText,
                            )
                        },
                    )
                }.getOrDefault(emptyMap())
                val current = mutableState.value as? State.Success ?: return@launch
                mutableState.value = current.copy(
                    libraryMatches = matches.toImmutableMap(),
                    isScanningLibrary = false,
                    libraryScanStatus = current.libraryScanStatus ?: "${matches.size} related titles found",
                )
            } finally {
                libraryScanInFlight = false
            }
        }
    }

    fun loadAppAnnouncements(forceRefresh: Boolean = false, notifyUser: Boolean = false) {
        val current = _appState.value
        if (current.isLoading || (forceRefresh && current.isRefreshing)) return
        screenModelScope.launch {
            _appState.update { state ->
                state.copy(
                    isLoading = state.items.isEmpty(),
                    isRefreshing = state.items.isNotEmpty() && forceRefresh,
                    error = null,
                    seenIds = preferences.seenAppAnnouncementIds().get(),
                    readIds = preferences.readAppAnnouncementIds().get(),
                )
            }
            val signedInNow = commentsRepository.hasAnyLoggedInProvider()
            // Show cached verified identity immediately while refreshing in parallel.
            if (signedInNow) {
                commentsRepository.currentIdentity?.let { cachedId ->
                    _appState.update { it.copy(currentIdentity = cachedId, isSignedInForComments = true) }
                }
            } else {
                _appState.update { it.copy(currentIdentity = null, isSignedInForComments = false) }
            }
            val (result, identity) = coroutineScope {
                val feedDeferred = async {
                    runCatching { commentsRepository.getPublishedAnnouncements(includeAuth = false) }
                }
                val roleDeferred = async {
                    if (signedInNow) {
                        runCatching { commentsRepository.refreshRole(force = false) }
                        commentsRepository.currentIdentity
                    } else {
                        null
                    }
                }
                feedDeferred.await() to roleDeferred.await()
            }
            result.onSuccess { fetched ->
                val sorted = sortAppAnnouncements(fetched)
                val seen = preferences.seenAppAnnouncementIds().get()
                val read = preferences.readAppAnnouncementIds().get()
                val signedIn = commentsRepository.hasAnyLoggedInProvider()
                _appState.update { state ->
                    state.copy(
                        items = sorted.toImmutableList(),
                        isLoading = false,
                        isRefreshing = false,
                        error = null,
                        currentIdentity = identity,
                        isSignedInForComments = signedIn,
                        seenIds = seen,
                        readIds = read,
                    )
                }
                sorted.take(MAX_PRELOAD_ENGAGEMENT_POSTS).forEach { post ->
                    loadEngagement(post)
                }
                if (notifyUser) {
                    _snackbarMessages.tryEmit("App announcements refreshed (${sorted.size})")
                }
            }.onFailure { err ->
                _appState.update { state ->
                    state.copy(
                        isLoading = false,
                        isRefreshing = false,
                        error = err.message ?: "Failed to load app announcements",
                    )
                }
                if (notifyUser) {
                    _snackbarMessages.tryEmit("Couldn't refresh app announcements")
                }
            }
        }
    }

    fun toggleAppReplies(announcement: CommentAnnouncement) {
        val expanding = _appState.value.repliesExpandedId != announcement.id
        _appState.update { state ->
            state.copy(repliesExpandedId = if (expanding) announcement.id else null)
        }
        if (expanding) {
            loadEngagement(announcement)
        }
    }

    fun requestCommentLoginNotice() {
        _snackbarMessages.tryEmit("Log in with AniList in Settings → Tracking to react or reply")
    }

    fun loadEngagement(announcement: CommentAnnouncement) {
        screenModelScope.launch {
            updateEngagement(announcement.id) { it.copy(isLoading = true) }
            val threadId = AppAnnouncementEngagement.threadMediaId(announcement.id)
            val page = runCatching {
                commentsRepository.getMediaComments(
                    mediaId = threadId,
                    page = 1,
                    limit = 50,
                    sort = CommentSort.OLDEST,
                )
            }.getOrNull()
            val identity = commentsRepository.currentIdentity
            val snapshot = page?.let {
                AppAnnouncementEngagement.aggregateThread(it.comments, identity)
            } ?: _appState.value.engagementById[announcement.id]?.snapshot ?: AnnouncementThreadSnapshot()
            _appState.update { state ->
                val map = state.engagementById.toMutableMap()
                map[announcement.id] = AnnouncementEngagementState(
                    isLoading = false,
                    isSubmitting = false,
                    snapshot = snapshot,
                )
                state.copy(
                    engagementById = map.toImmutableMap(),
                    currentIdentity = identity,
                    isSignedInForComments = commentsRepository.hasAnyLoggedInProvider(),
                )
            }
        }
    }

    fun toggleAppReaction(announcement: CommentAnnouncement, emoji: String) {
        if (!commentsRepository.hasAnyLoggedInProvider()) {
            requestCommentLoginNotice()
            return
        }
        if (!AppAnnouncementEngagement.isValidEmojiInput(emoji)) {
            _snackbarMessages.tryEmit("Please choose a valid emoji")
            return
        }
        screenModelScope.launch {
            val existing = _appState.value.engagementById[announcement.id]
                ?.snapshot?.reactions
                ?.firstOrNull { it.emoji == emoji }
            val result = runCatching {
                if (existing?.reactedByMe == true && existing.myCommentId != null) {
                    commentsRepository.deleteComment(existing.myCommentId, asModerator = false)
                } else {
                    commentsRepository.createComment(
                        media = ResolvedCommentMedia(
                            mediaId = AppAnnouncementEngagement.threadMediaId(announcement.id),
                            title = "[App] ${announcement.title}",
                        ),
                        content = AppAnnouncementEngagement.encodeReaction(emoji),
                    )
                }
            }
            if (result.isFailure) {
                _snackbarMessages.tryEmit("Couldn't update reaction — check your AniList login")
            }
            loadEngagement(announcement)
        }
    }

    fun submitAppReply(announcement: CommentAnnouncement, content: String, parentId: Long?) {
        if (!commentsRepository.hasAnyLoggedInProvider()) {
            requestCommentLoginNotice()
            return
        }
        val trimmed = content.trim()
        if (trimmed.isEmpty()) return
        screenModelScope.launch {
            updateEngagement(announcement.id) { it.copy(isSubmitting = true) }
            val result = runCatching {
                commentsRepository.createComment(
                    media = ResolvedCommentMedia(
                        mediaId = AppAnnouncementEngagement.threadMediaId(announcement.id),
                        title = "[App] ${announcement.title}",
                    ),
                    content = trimmed,
                    parentId = parentId,
                )
            }
            if (result.isSuccess) {
                _snackbarMessages.tryEmit("Reply posted")
            } else {
                _snackbarMessages.tryEmit("Couldn't post reply: ${result.exceptionOrNull()?.message ?: "Error"}")
            }
            loadEngagement(announcement)
        }
    }

    fun deleteAppReply(announcement: CommentAnnouncement, comment: CommentItem, asModerator: Boolean) {
        screenModelScope.launch {
            if (!commentsRepository.hasAnyLoggedInProvider()) {
                requestCommentLoginNotice()
                return@launch
            }
            if (asModerator) {
                runCatching { commentsRepository.refreshRole(force = false) }
                val actor = commentsRepository.currentIdentity
                if (actor == null || !actor.isStaff || !actor.role.canModerate(comment.userRole)) {
                    _appState.update { it.copy(currentIdentity = actor) }
                    _snackbarMessages.tryEmit("Staff permission required for moderation")
                    return@launch
                }
            }
            val result = runCatching {
                commentsRepository.deleteComment(comment.commentId, asModerator = asModerator)
            }
            if (result.isSuccess) {
                _snackbarMessages.tryEmit("Reply deleted")
            } else {
                _snackbarMessages.tryEmit("Couldn't delete reply")
            }
            loadEngagement(announcement)
        }
    }

    fun moderateAppReplyUser(
        announcement: CommentAnnouncement,
        comment: CommentItem,
        action: StaffModAction,
        reason: String,
        durationHours: Int?,
    ) {
        screenModelScope.launch {
            if (!commentsRepository.hasAnyLoggedInProvider()) {
                requestCommentLoginNotice()
                return@launch
            }
            runCatching { commentsRepository.refreshRole(force = false) }
            val actor = commentsRepository.currentIdentity
            val allowed = actor != null &&
                actor.isStaff &&
                actor.role.canModerate(comment.userRole) &&
                (action != StaffModAction.BAN || actor.role.canBanUsers)
            if (!allowed) {
                _appState.update { it.copy(currentIdentity = actor) }
                _snackbarMessages.tryEmit("Staff permission required for moderation")
                return@launch
            }
            val result = runCatching {
                when (action) {
                    StaffModAction.WARN -> commentsRepository.warnUser(
                        targetUserId = comment.userId,
                        targetClientType = comment.clientType,
                        reason = reason,
                        deleteCommentId = comment.commentId,
                    )
                    StaffModAction.MUTE -> commentsRepository.muteUser(
                        targetUserId = comment.userId,
                        targetClientType = comment.clientType,
                        reason = reason,
                        durationHours = durationHours,
                        deleteCommentId = comment.commentId,
                    )
                    StaffModAction.BAN -> commentsRepository.banUser(
                        targetUserId = comment.userId,
                        targetClientType = comment.clientType,
                        reason = reason,
                        durationHours = durationHours,
                        deleteCommentId = comment.commentId,
                    )
                }
            }
            if (result.isSuccess) {
                _snackbarMessages.tryEmit("${action.label} applied to ${comment.resolvedUsername}")
            } else {
                _snackbarMessages.tryEmit("Moderation failed: ${result.exceptionOrNull()?.message ?: "Error"}")
            }
            loadEngagement(announcement)
        }
    }

    private fun updateEngagement(
        announcementId: Long,
        transform: (AnnouncementEngagementState) -> AnnouncementEngagementState,
    ) {
        _appState.update { state ->
            val current = state.engagementById[announcementId] ?: AnnouncementEngagementState()
            val updated = state.engagementById.toMutableMap()
            updated[announcementId] = transform(current)
            state.copy(engagementById = updated.toImmutableMap())
        }
    }

    fun markAppSectionViewed() {
        val items = _appState.value.items
        if (items.isEmpty()) return
        val newSeen = preferences.seenAppAnnouncementIds().get() + items.map { it.id.toString() }
        preferences.seenAppAnnouncementIds().set(newSeen)
        _appState.update { it.copy(seenIds = newSeen) }
    }

    fun toggleAppAnnouncement(announcement: CommentAnnouncement) {
        val currentlyExpanded = _appState.value.expandedId == announcement.id
        if (currentlyExpanded) {
            _appState.update { it.copy(expandedId = null) }
            return
        }
        _appState.update { state ->
            state.copy(
                expandedId = announcement.id,
                loadingDetailId = if (announcement.fullContent.isNullOrBlank()) announcement.id else null,
            )
        }
        markAppAnnouncementReadLocal(announcement.id)
        screenModelScope.launch {
            runCatching { commentsRepository.markAnnouncementRead(announcement.id) }
            if (announcement.fullContent.isNullOrBlank()) {
                val detail = runCatching {
                    commentsRepository.getPublicAnnouncementDetail(announcement.id)
                }.getOrNull()
                _appState.update { state ->
                    val updated = if (detail != null) {
                        state.items.map { item -> if (item.id == detail.id) detail.copy(isRead = true) else item }
                    } else {
                        state.items
                    }
                    state.copy(
                        items = updated.toImmutableList(),
                        loadingDetailId = if (state.loadingDetailId == announcement.id) null else state.loadingDetailId,
                    )
                }
            } else {
                _appState.update { state ->
                    state.copy(
                        loadingDetailId = if (state.loadingDetailId == announcement.id) null else state.loadingDetailId,
                    )
                }
            }
        }
    }

    fun markAllAppAnnouncementsRead() {
        val items = _appState.value.items
        if (items.isEmpty()) return
        val allIds = items.map { it.id.toString() }.toSet()
        val updatedSeen = preferences.seenAppAnnouncementIds().get() + allIds
        val updatedRead = preferences.readAppAnnouncementIds().get() + allIds
        preferences.seenAppAnnouncementIds().set(updatedSeen)
        preferences.readAppAnnouncementIds().set(updatedRead)
        _appState.update { state ->
            state.copy(
                items = state.items.map { it.copy(isRead = true) }.toImmutableList(),
                seenIds = updatedSeen,
                readIds = updatedRead,
            )
        }
        screenModelScope.launch {
            items.forEach { item ->
                runCatching { commentsRepository.markAnnouncementRead(item.id) }
            }
        }
    }

    private fun markAppAnnouncementReadLocal(announcementId: Long) {
        val key = announcementId.toString()
        val updatedSeen = preferences.seenAppAnnouncementIds().get() + key
        val updatedRead = preferences.readAppAnnouncementIds().get() + key
        preferences.seenAppAnnouncementIds().set(updatedSeen)
        preferences.readAppAnnouncementIds().set(updatedRead)
        _appState.update { state ->
            state.copy(
                items = state.items.map { item ->
                    if (item.id == announcementId) item.copy(isRead = true) else item
                }.toImmutableList(),
                seenIds = updatedSeen,
                readIds = updatedRead,
            )
        }
    }

    private fun sortAppAnnouncements(list: List<CommentAnnouncement>): List<CommentAnnouncement> {
        return list.sortedWith(
            compareByDescending<CommentAnnouncement> { it.pinned }
                .thenByDescending { it.featured }
                .thenByDescending { it.priority }
                .thenByDescending { it.publishedAt.orEmpty() }
                .thenByDescending { it.id },
        )
    }

    private fun applyResult(previous: State.Success?, result: AnnouncementsRepository.Result) {
        val latest = mutableState.value as? State.Success ?: previous
        when (result) {
            is AnnouncementsRepository.Result.Success -> {
                hasMoreSfw = true
                hasMoreAdult = true
                nextExtraPage = repository.getNextUnloadedPage(7)
                mutableState.value = State.Success(
                    allEntries = result.entries.toImmutableList(),
                    selectedCategory = latest?.selectedCategory
                        ?: parseSavedCategory(preferences.categoryFilter().get()),
                    fetchScope = preferences.fetchScope().get(),
                    libraryRadarOnly = latest?.libraryRadarOnly ?: preferences.libraryRadarOnly().get(),
                    libraryMatches = latest?.libraryMatches ?: persistentMapOf(),
                    sort = latest?.sort ?: preferences.sort().get(),
                    isScanningLibrary = latest?.isScanningLibrary ?: false,
                    libraryScanStatus = latest?.libraryScanStatus,
                    sequelOnly = latest?.sequelOnly ?: preferences.sequelOnly().get(),
                    includeAdult = latest?.includeAdult ?: preferences.includeAdult().get(),
                    lockBanner = latest?.lockBanner ?: preferences.lockBanner().get(),
                    showCatalog = latest?.showCatalog ?: preferences.showCatalog().get(),
                    autoRefresh = latest?.autoRefresh ?: preferences.autoRefresh().get(),
                    notifyReleaseDates = latest?.notifyReleaseDates ?: preferences.notifyReleaseDates().get(),
                    fullCacheLoadedTitles = preferences.fullCacheLoadedTitles().get(),
                    cachedSavedCount = repository.cacheStats().savedCount,
                    cachedTempCount = repository.cacheStats().tempCount,
                    lastAutoRefreshAt = preferences.lastAutoRefreshAt().get(),
                    lastAutoRefreshNewCount = preferences.lastAutoRefreshNewCount().get(),
                    lastAutoRefreshSucceeded = preferences.lastAutoRefreshSucceeded().get(),
                    fromCache = result.fromCache,
                )
            }
            is AnnouncementsRepository.Result.Failure -> {
                mutableState.value = latest ?: State.Error(result.cachedEntries.toImmutableList())
            }
        }
    }

    fun showCachedData() {
        val cached = (mutableState.value as? State.Error)?.cachedEntries ?: return
        mutableState.value = State.Success(
            allEntries = cached,
            selectedCategory = parseSavedCategory(preferences.categoryFilter().get()),
            fetchScope = preferences.fetchScope().get(),
            libraryRadarOnly = preferences.libraryRadarOnly().get(),
            libraryMatches = persistentMapOf(),
            sort = preferences.sort().get(),
            includeAdult = preferences.includeAdult().get(),
            lockBanner = preferences.lockBanner().get(),
            showCatalog = preferences.showCatalog().get(),
            autoRefresh = preferences.autoRefresh().get(),
            notifyReleaseDates = preferences.notifyReleaseDates().get(),
            lastAutoRefreshAt = preferences.lastAutoRefreshAt().get(),
            lastAutoRefreshNewCount = preferences.lastAutoRefreshNewCount().get(),
            lastAutoRefreshSucceeded = preferences.lastAutoRefreshSucceeded().get(),
            fromCache = true,
        )
        refreshLibraryMatches(cached, forceRefresh = false)
    }

    fun selectCategory(category: AnnouncementCategory?) {
        val current = mutableState.value as? State.Success ?: return
        preferences.categoryFilter().set(category?.name.orEmpty())
        mutableState.value = current.copy(selectedCategory = category)
    }

    fun setFetchScope(scope: AnnouncementFetchScope) {
        val current = mutableState.value as? State.Success ?: return
        if (current.fetchScope == scope) return
        preferences.fetchScope().set(scope)
        mutableState.value = current.copy(fetchScope = scope)
        load(forceRefresh = true)
    }

    fun setLibraryRadarOnly(enabled: Boolean) {
        val current = mutableState.value as? State.Success ?: return
        preferences.libraryRadarOnly().set(enabled)
        mutableState.value = current.copy(libraryRadarOnly = enabled)
        if (enabled && current.libraryMatches.isEmpty()) {
            refreshLibraryMatches(current.allEntries, forceRefresh = false)
        }
    }

    fun setSort(sort: AnnouncementSort) {
        val current = mutableState.value as? State.Success ?: return
        preferences.sort().set(sort)
        mutableState.value = current.copy(sort = sort)
    }

    fun setSequelOnly(enabled: Boolean) {
        val current = mutableState.value as? State.Success ?: return
        preferences.sequelOnly().set(enabled)
        mutableState.value = current.copy(sequelOnly = enabled)
    }

    fun setIncludeAdult(include: Boolean) {
        val current = mutableState.value as? State.Success ?: return
        preferences.includeAdult().set(include)
        val moreForMode = hasMoreSfw || (include && hasMoreAdult)
        mutableState.value = current.copy(
            includeAdult = include,
            hasMorePages = moreForMode,
            loadMoreStatus = if (moreForMode) LoadMoreStatus.IDLE else LoadMoreStatus.END_REACHED,
            loadMoreMessage = if (moreForMode) null else "No more titles left from AniList.",
        )
    }

    fun setLockBanner(locked: Boolean) {
        val current = mutableState.value as? State.Success ?: return
        preferences.lockBanner().set(locked)
        mutableState.value = current.copy(lockBanner = locked)
    }

    fun setShowCatalog(show: Boolean) {
        val current = mutableState.value as? State.Success ?: return
        preferences.showCatalog().set(show)
        mutableState.value = current.copy(showCatalog = show)
    }

    fun setAutoRefresh(autoRefresh: AnnouncementAutoRefresh) {
        val current = mutableState.value as? State.Success ?: return
        preferences.autoRefresh().set(autoRefresh)
        mutableState.value = current.copy(autoRefresh = autoRefresh)
        runCatching {
            AnnouncementsAutoRefreshWorker.schedule(
                context = context,
                frequency = autoRefresh,
                replaceExisting = true,
            )
        }
    }

    fun setNotifyReleaseDates(enabled: Boolean) {
        val current = mutableState.value as? State.Success ?: return
        preferences.notifyReleaseDates().set(enabled)
        mutableState.value = current.copy(notifyReleaseDates = enabled)
    }

    fun setFullCacheLoadedTitles(enabled: Boolean) {
        val current = mutableState.value as? State.Success ?: return
        preferences.fullCacheLoadedTitles().set(enabled)
        screenModelScope.launch {
            val updatedEntries = repository.setFullCacheLoadedTitles(enabled)
            val stats = repository.cacheStats()
            nextExtraPage = repository.getNextUnloadedPage(7)
            val latest = mutableState.value as? State.Success ?: return@launch
            mutableState.value = latest.copy(
                allEntries = updatedEntries.toImmutableList(),
                fullCacheLoadedTitles = enabled,
                cachedSavedCount = stats.savedCount,
                cachedTempCount = stats.tempCount,
            )
            _snackbarMessages.tryEmit(
                if (enabled) {
                    "Full cache enabled (${stats.savedCount} titles saved)"
                } else {
                    "Full cache disabled (keeping top 300 / 50 + pinned)"
                },
            )
        }
    }

    fun clearFilters() {
        val current = mutableState.value as? State.Success ?: return
        preferences.categoryFilter().set("")
        preferences.sequelOnly().set(false)
        preferences.libraryRadarOnly().set(false)
        mutableState.value = current.copy(selectedCategory = null, sequelOnly = false, libraryRadarOnly = false)
    }

    fun resetFilters() {
        val current = mutableState.value as? State.Success ?: return
        val scopeChanged = current.fetchScope != AnnouncementFetchScope.AUTO
        preferences.categoryFilter().set("")
        preferences.sequelOnly().set(false)
        preferences.libraryRadarOnly().set(false)
        preferences.fetchScope().set(AnnouncementFetchScope.AUTO)
        preferences.sort().set(AnnouncementSort.AIRING_SOON)
        preferences.includeAdult().set(false)
        preferences.lockBanner().set(false)
        preferences.showCatalog().set(true)
        preferences.autoRefresh().set(AnnouncementAutoRefresh.ONE_DAY)
        preferences.notifyReleaseDates().set(true)
        runCatching {
            AnnouncementsAutoRefreshWorker.schedule(
                context = context,
                frequency = AnnouncementAutoRefresh.ONE_DAY,
                replaceExisting = true,
            )
        }
        mutableState.value = current.copy(
            selectedCategory = null,
            sequelOnly = false,
            libraryRadarOnly = false,
            fetchScope = AnnouncementFetchScope.AUTO,
            sort = AnnouncementSort.AIRING_SOON,
            includeAdult = false,
            lockBanner = false,
            showCatalog = true,
            autoRefresh = AnnouncementAutoRefresh.ONE_DAY,
            notifyReleaseDates = true,
        )
        if (scopeChanged) {
            load(forceRefresh = true)
        }
    }

    companion object {
        const val SECTION_ANIME = 0
        const val SECTION_APP = 1
        private const val MAX_PRELOAD_ENGAGEMENT_POSTS = 10

        private fun parseSavedCategory(raw: String): AnnouncementCategory? {
            if (raw.isEmpty()) return null
            return runCatching { AnnouncementCategory.valueOf(raw) }.getOrNull()
        }
    }
}

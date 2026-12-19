package mihon.feature.announcements

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import cafe.adriel.voyager.core.model.StateScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.tachiyomi.data.comments.CommentsRepository
import eu.kanade.tachiyomi.data.comments.model.CommentAnnouncement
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
        mutableState.value = current.copy(
            lastAutoRefreshAt = preferences.lastAutoRefreshAt().get(),
            lastAutoRefreshNewCount = preferences.lastAutoRefreshNewCount().get(),
            lastAutoRefreshSucceeded = preferences.lastAutoRefreshSucceeded().get(),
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
        val seenIds: Set<String> = emptySet(),
        val readIds: Set<String> = emptySet(),
    ) {
        val hasUnreadBadge: Boolean
            get() = items.any { !it.isRead && it.id.toString() !in seenIds && it.id.toString() !in readIds }

        val unreadCount: Int
            get() = items.count { !it.isRead && it.id.toString() !in readIds }
    }

    sealed interface State {
        data object Loading : State

        data class Success(
            val allEntries: ImmutableList<AnnouncementEntry>,
            val selectedCategory: AnnouncementCategory?,
            val fetchScope: AnnouncementFetchScope,
            val libraryRadarOnly: Boolean,
            val libraryMatches: ImmutableMap<Int, LibraryRelationMatch>,
            val sort: AnnouncementSort,
            val includeAdult: Boolean,
            val lockBanner: Boolean,
            val showCatalog: Boolean,
            val autoRefresh: AnnouncementAutoRefresh,
            val notifyReleaseDates: Boolean = true,
            val lastAutoRefreshAt: Long = 0L,
            val lastAutoRefreshNewCount: Int = 0,
            val lastAutoRefreshSucceeded: Boolean = true,
            val fromCache: Boolean,
        ) : State {

            val filteredEntries: ImmutableList<AnnouncementEntry> by lazy {
                allEntries
                    .asSequence()
                    .filter { selectedCategory == null || it.category == selectedCategory }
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

            val categoryCounts: Map<AnnouncementCategory, Int> by lazy {
                allEntries
                    .asSequence()
                    .filter { !libraryRadarOnly || libraryMatches.containsKey(it.mediaId) }
                    .filter { includeAdult || !it.isEffectiveAdult() }
                    .groupingBy { it.category }
                    .eachCount()
            }

            val hasContentFilters: Boolean
                get() = selectedCategory != null || libraryRadarOnly
        }

        data class Error(val cachedEntries: ImmutableList<AnnouncementEntry>) : State
    }

    private var hasTriggeredInitialLoad = false
    private var hasTriggeredAppLoad = false

    fun ensureLoaded() {
        if (!hasTriggeredInitialLoad) {
            hasTriggeredInitialLoad = true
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
                        is AnnouncementsRepository.Result.Failure ->
                            _snackbarMessages.tryEmit("Couldn't refresh announcements — showing saved data")
                    }
                }
            } finally {
                isRefreshing = false
            }
        }
    }

    private fun refreshLibraryMatches(entries: List<AnnouncementEntry>, forceRefresh: Boolean) {
        if (entries.isEmpty()) return
        screenModelScope.launch {
            val matches = runCatching {
                repository.getLibraryMatches(entries, forceRefresh = forceRefresh)
            }.getOrDefault(emptyMap())
            val current = mutableState.value as? State.Success ?: return@launch
            mutableState.value = current.copy(libraryMatches = matches.toImmutableMap())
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
            val result = runCatching { commentsRepository.getPublishedAnnouncements(includeAuth = true) }
            result.onSuccess { fetched ->
                val sorted = sortAppAnnouncements(fetched)
                val seen = preferences.seenAppAnnouncementIds().get()
                val read = preferences.readAppAnnouncementIds().get()
                _appState.update { state ->
                    state.copy(
                        items = sorted.toImmutableList(),
                        isLoading = false,
                        isRefreshing = false,
                        error = null,
                        seenIds = seen,
                        readIds = read,
                    )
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
                mutableState.value = State.Success(
                    allEntries = result.entries.toImmutableList(),
                    selectedCategory = latest?.selectedCategory
                        ?: parseSavedCategory(preferences.categoryFilter().get()),
                    fetchScope = preferences.fetchScope().get(),
                    libraryRadarOnly = latest?.libraryRadarOnly ?: preferences.libraryRadarOnly().get(),
                    libraryMatches = latest?.libraryMatches ?: persistentMapOf(),
                    sort = latest?.sort ?: preferences.sort().get(),
                    includeAdult = latest?.includeAdult ?: preferences.includeAdult().get(),
                    lockBanner = latest?.lockBanner ?: preferences.lockBanner().get(),
                    showCatalog = latest?.showCatalog ?: preferences.showCatalog().get(),
                    autoRefresh = latest?.autoRefresh ?: preferences.autoRefresh().get(),
                    notifyReleaseDates = latest?.notifyReleaseDates ?: preferences.notifyReleaseDates().get(),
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

    fun setIncludeAdult(include: Boolean) {
        val current = mutableState.value as? State.Success ?: return
        preferences.includeAdult().set(include)
        mutableState.value = current.copy(includeAdult = include)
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

    fun clearFilters() {
        val current = mutableState.value as? State.Success ?: return
        preferences.categoryFilter().set("")
        preferences.libraryRadarOnly().set(false)
        mutableState.value = current.copy(selectedCategory = null, libraryRadarOnly = false)
    }

    fun resetFilters() {
        val current = mutableState.value as? State.Success ?: return
        val scopeChanged = current.fetchScope != AnnouncementFetchScope.AUTO
        preferences.categoryFilter().set("")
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

        private fun parseSavedCategory(raw: String): AnnouncementCategory? {
            if (raw.isEmpty()) return null
            return runCatching { AnnouncementCategory.valueOf(raw) }.getOrNull()
        }
    }
}

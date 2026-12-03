package eu.kanade.tachiyomi.ui.download

import android.view.MenuItem
import cafe.adriel.voyager.core.model.ScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.databinding.DownloadListBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import tachiyomi.domain.download.service.DownloadPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

class DownloadQueueScreenModel(
    private val downloadManager: DownloadManager = Injekt.get(),
    private val downloadPreferences: DownloadPreferences = Injekt.get(),
) : ScreenModel {

    private val _state = MutableStateFlow(emptyList<DownloadHeaderItem>())
    val state = _state.asStateFlow()

    private val activeTicker = downloadManager.queueState
        .map { downloads ->
            downloads.any {
                it.status == Download.State.DOWNLOADING ||
                    it.status == Download.State.MERGING ||
                    it.status == Download.State.DECRYPTING ||
                    it.status == Download.State.FINALIZING
            }
        }
        .distinctUntilChanged()
        .flatMapLatest { hasActive ->
            if (hasActive) {
                flow {
                    while (true) {
                        emit(Unit)
                        delay(SUMMARY_REFRESH_MS)
                    }
                }
            } else {
                emptyFlow()
            }
        }
        .onStart { emit(Unit) }

    internal val queueSummary = combine(
        downloadManager.queueState,
        activeTicker,
    ) { downloads, _ -> createQueueSummary(downloads) }
        .stateIn(
            screenModelScope,
            SharingStarted.Eagerly,
            createQueueSummary(downloadManager.queueState.value),
        )

    val alwaysUseInternalDownloader = downloadPreferences.alwaysUseInternalDownloader().stateIn(screenModelScope)

    fun toggleAlwaysUseInternalDownloader() {
        downloadPreferences.alwaysUseInternalDownloader().set(!alwaysUseInternalDownloader.value)
    }

    lateinit var controllerBinding: DownloadListBinding

    /**
     * Adapter containing the active downloads.
     */
    var adapter: DownloadAdapter? = null

    /**
     * Map of jobs for active downloads.
     */
    private val progressJobs = mutableMapOf<Download, Job>()

    val listener = object : DownloadAdapter.DownloadItemListener {
        override fun onItemReleased(position: Int) {
            val adapter = adapter ?: return
            val downloads = adapter.headerItems.flatMap { header ->
                adapter.getSectionItems(header).map { item ->
                    (item as DownloadItem).download
                }
            }
            reorder(downloads)
        }

        override fun onMenuItemClick(position: Int, menuItem: MenuItem) {
            val item = adapter?.getItem(position) ?: return
            if (item is DownloadItem) {
                when (menuItem.itemId) {
                    R.id.move_to_top, R.id.move_to_bottom -> {
                        val headerItems = adapter?.headerItems ?: return
                        val newDownloads = mutableListOf<Download>()
                        headerItems.forEach { headerItem ->
                            headerItem as DownloadHeaderItem
                            if (headerItem == item.header) {
                                headerItem.removeSubItem(item)
                                if (menuItem.itemId == R.id.move_to_top) {
                                    headerItem.addSubItem(0, item)
                                } else {
                                    headerItem.addSubItem(item)
                                }
                            }
                            newDownloads.addAll(headerItem.subItems.map { it.download })
                        }
                        reorder(newDownloads)
                    }
                    R.id.cancel_download -> cancel(listOf(item.download))
                }
            }
        }
    }

    init {
        screenModelScope.launch {
            downloadManager.queueState
                .map { downloads ->
                    downloads
                        .groupBy { it.source }
                        .map { entry ->
                            DownloadHeaderItem(entry.key.id, entry.key.name, entry.value.size).apply {
                                addSubItems(0, entry.value.map { DownloadItem(it, this) })
                            }
                        }
                }
                .collectLatest { newList -> _state.update { newList } }
        }

        screenModelScope.launch {
            activeTicker.collect {
                downloadManager.queueState.value.forEach { dl ->
                    if (
                        dl.status == Download.State.DOWNLOADING ||
                        dl.status == Download.State.MERGING ||
                        dl.status == Download.State.DECRYPTING ||
                        dl.status == Download.State.FINALIZING
                    ) {
                        dl.refreshMetricsIfActive(force = true)
                        onUpdateProgress(dl)
                    }
                }
            }
        }
    }

    private fun createQueueSummary(downloads: List<Download>): DownloadQueueSummary {
        val active = downloads.filter {
            it.status == Download.State.DOWNLOADING ||
                it.status == Download.State.MERGING ||
                it.status == Download.State.DECRYPTING ||
                it.status == Download.State.FINALIZING
        }
        val waitingCount = downloads.count {
            it.status == Download.State.QUEUE || it.status == Download.State.PAUSED
        }
        val failedCount = downloads.count { it.status == Download.State.ERROR }
        val remainingCount = active.size + waitingCount + failedCount
        val maxConcurrentDownloads = downloadManager.maxConcurrentDownloads
        val queuedItems = downloads.filter {
            it.status == Download.State.QUEUE || it.status == Download.State.PAUSED
        }
        val trackedItems = active + queuedItems
        val allKnownSizes = trackedItems.isNotEmpty() && trackedItems.all { it.totalSize > 0L }
        val progressFraction = when {
            remainingCount == 0 -> 0f
            allKnownSizes -> {
                val totalBytes = trackedItems.sumOf { it.totalSize }.coerceAtLeast(1L)
                val doneBytes = trackedItems.sumOf { it.downloadedBytesCount.coerceIn(0L, it.totalSize) }
                (doneBytes.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
            }
            else -> (active.sumOf { it.exactProgressFraction.toDouble() } / remainingCount)
                .toFloat()
                .coerceIn(0f, 1f)
        }
        val progress = (progressFraction * PERCENT_MAX_INT).toInt().coerceIn(0, PERCENT_MAX_INT)

        return DownloadQueueSummary(
            remainingCount = remainingCount,
            activeCount = active.size,
            waitingCount = waitingCount,
            failedCount = failedCount,
            progressPercent = progress,
            progressFraction = progressFraction,
            speedBytesPerSecond = active.sumOf { it.speedBytesPerSecond.toLong().coerceAtLeast(0L) },
            etaSeconds = DownloadQueueEtaEstimator.estimateFromDownloads(
                downloads = downloads,
                maxConcurrentDownloads = maxConcurrentDownloads,
            ),
        )
    }

    override fun onDispose() {
        progressJobs.values.forEach { it.cancel() }
        progressJobs.clear()
        adapter = null
    }

    val isDownloaderRunning = downloadManager.isDownloaderRunning
        .stateIn(screenModelScope, SharingStarted.Eagerly, false)

    fun getDownloadStatusFlow() = downloadManager.statusFlow()
        .sample(SUMMARY_REFRESH_MS)
    fun getDownloadProgressFlow() = downloadManager.progressFlow()
        .sample(SUMMARY_REFRESH_MS)

    fun startDownloads() = downloadManager.startDownloads()
    fun pauseDownloads() = downloadManager.pauseDownloads()
    fun clearQueue() = downloadManager.clearQueue()
    fun reorder(downloads: List<Download>) = downloadManager.reorderQueue(downloads)
    fun cancel(downloads: List<Download>) = downloadManager.cancelQueuedDownloads(downloads)

    fun <R : Comparable<R>> reorderQueue(selector: (DownloadItem) -> R, reverse: Boolean = false) {
        val adapter = adapter ?: return
        val newDownloads = mutableListOf<Download>()
        adapter.headerItems.forEach { headerItem ->
            headerItem as DownloadHeaderItem
            headerItem.subItems = headerItem.subItems.sortedBy(selector).toMutableList().apply {
                if (reverse) reverse()
            }
            newDownloads.addAll(headerItem.subItems.map { it.download })
        }
        reorder(newDownloads)
    }

    fun onStatusChange(download: Download) {
        onUpdateProgress(download)
    }

    private fun onUpdateProgress(download: Download) {
        getHolder(download)?.notifyProgress()
        getHolder(download)?.notifyDownloadedPages()
    }

    fun onUpdateDownloadedPages(download: Download) {
        getHolder(download)?.notifyDownloadedPages()
        getHolder(download)?.notifyProgress()
    }

    private fun getHolder(download: Download): DownloadHolder? {
        if (!::controllerBinding.isInitialized) return null
        val recycler = controllerBinding.root
        val targetId = download.episode.id
        for (i in 0 until recycler.childCount) {
            val child = recycler.getChildAt(i) ?: continue
            val holder = recycler.getChildViewHolder(child) as? DownloadHolder ?: continue
            if (holder.boundEpisodeId == targetId) return holder
        }
        return recycler.findViewHolderForItemId(targetId) as? DownloadHolder
    }

    private companion object {
        const val SUMMARY_REFRESH_MS = 1_250L
        const val PERCENT_MAX_INT = 100
    }
}

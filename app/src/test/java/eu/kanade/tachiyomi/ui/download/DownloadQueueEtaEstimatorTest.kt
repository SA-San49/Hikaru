package eu.kanade.tachiyomi.ui.download

import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.source.online.HttpSource
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import tachiyomi.domain.anime.model.Anime
import tachiyomi.domain.episode.model.Episode

class DownloadQueueEtaEstimatorTest {

    @Test
    fun `returns no estimate before a download has a measured ETA`() {
        assertNull(
            DownloadQueueEtaEstimator.estimate(
                activeEtasSeconds = emptyList(),
                waitingCount = 5,
                maxConcurrentDownloads = 4,
            ),
        )
    }

    @Test
    fun `does not add a new wave when queued work fits current capacity`() {
        assertEquals(
            120L,
            DownloadQueueEtaEstimator.estimate(
                activeEtasSeconds = listOf(120L),
                waitingCount = 3,
                maxConcurrentDownloads = 4,
            ),
        )
    }

    @Test
    fun `estimates additional waves using active download service time`() {
        assertEquals(
            20L,
            DownloadQueueEtaEstimator.estimate(
                activeEtasSeconds = listOf(10L, 10L),
                waitingCount = 2,
                maxConcurrentDownloads = 2,
            ),
        )
    }

    @Test
    fun `includes local active stages and safely clamps concurrency`() {
        assertEquals(
            40L,
            DownloadQueueEtaEstimator.estimate(
                activeEtasSeconds = listOf(10L),
                waitingCount = 1,
                maxConcurrentDownloads = 0,
                activeCount = 3,
            ),
        )
    }

    @Test
    fun `estimateFromDownloads returns exact seconds when single download has under one minute left`() {
        val dl = makeDownload(
            status = Download.State.DOWNLOADING,
            totalSize = 100_000_000L,
            bytesRead = 60_000_000L,
            speedBps = 1_000_000.0,
            etaSeconds = 40L,
        )
        assertEquals(
            40L,
            DownloadQueueEtaEstimator.estimateFromDownloads(
                downloads = listOf(dl),
                maxConcurrentDownloads = 2,
            ),
        )
    }

    @Test
    fun `estimateFromDownloads accounts for queued full size behind nearly complete active download`() {
        val active = makeDownload(
            status = Download.State.DOWNLOADING,
            totalSize = 100_000_000L,
            bytesRead = 95_000_000L,
            speedBps = 1_000_000.0,
            etaSeconds = 5L,
        )
        val queued = makeDownload(
            status = Download.State.QUEUE,
            totalSize = 200_000_000L,
            bytesRead = 0L,
            speedBps = 0.0,
            etaSeconds = null,
        )
        assertEquals(
            205L,
            DownloadQueueEtaEstimator.estimateFromDownloads(
                downloads = listOf(active, queued),
                maxConcurrentDownloads = 1,
            ),
        )
    }

    private fun makeDownload(
        status: Download.State,
        totalSize: Long,
        bytesRead: Long,
        speedBps: Double,
        etaSeconds: Long?,
    ): Download {
        val source = mockk<HttpSource>(relaxed = true)
        val anime = Anime.create().copy(id = 1L, ogTitle = "Test")
        val episode = Episode.create().copy(id = 1L, animeId = 1L, name = "Ep 1")
        return Download(source, anime, episode).apply {
            this.status = status
            this.totalSize = totalSize
            this.speedBytesPerSecond = speedBps
            this.etaSecondsRemaining = etaSeconds
            if (bytesRead > 0L) {
                updateSpeed(bytesRead)
            }
        }
    }
}

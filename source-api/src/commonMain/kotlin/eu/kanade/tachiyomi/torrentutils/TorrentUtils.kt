package eu.kanade.tachiyomi.torrentutils

import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.get
import eu.kanade.tachiyomi.torrentServer.DisabledTorrServerException
import eu.kanade.tachiyomi.torrentServer.TorrentHelpers
import eu.kanade.tachiyomi.torrentServer.TorrentServerApi
import eu.kanade.tachiyomi.torrentServer.model.Torrent
import eu.kanade.tachiyomi.torrentutils.model.DeadTorrentException
import eu.kanade.tachiyomi.torrentutils.model.TorrentFile
import eu.kanade.tachiyomi.torrentutils.model.TorrentInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import uy.kohesive.injekt.injectLazy
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

object TorrentUtils {
    private val network: NetworkHelper by injectLazy()

    suspend fun getTorrentInfo(
        url: String,
        title: String,
    ): TorrentInfo {
        val isMagnet = url.startsWith("magnet:", ignoreCase = true)
        val torrent: Torrent = if (isMagnet) {
            // Magnet links require TorrServer to resolve file metadata.
            try {
                TorrentServerApi.addTorrent(url, title, "", "", false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                when {
                    e.hasCauseOfType<SocketTimeoutException>() -> throw DeadTorrentException()
                    e.hasCauseOfType<ConnectException>() || e.hasCauseOfType<UnknownHostException>() -> {
                        throw DisabledTorrServerException()
                    }
                    else -> throw e
                }
            }
        } else {
            // Parse .torrent files directly without starting TorrServer.
            try {
                network.client.get(url).use { response ->
                    TorrentHelpers.parseTorrentDetailsFromTorrentFileContent(response.body.byteStream())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e.hasCauseOfType<SocketTimeoutException>()) {
                    throw DeadTorrentException()
                }
                throw e
            }
        }
        val overrideTitle = if (isMagnet || torrent.title.isBlank()) title else null
        return torrentToTorrentInfo(torrent, overrideTitle)
    }

    // Binary-compatibility overload for extensions compiled against forks where getTorrentInfo
    // was non-suspending.
    @Deprecated(
        message = "Exists only for binary compatibility with extensions expecting a blocking getTorrentInfo",
        level = DeprecationLevel.HIDDEN,
    )
    @JvmName("getTorrentInfo")
    fun blockingShimForGetTorrentInfo(
        url: String,
        title: String,
    ): TorrentInfo {
        return runBlocking {
            getTorrentInfo(url, title)
        }
    }

    private inline fun <reified T : Throwable> Throwable.hasCauseOfType(): Boolean {
        var current: Throwable? = this
        var steps = 0
        while (current != null && steps < 16) {
            if (current is T) return true
            current = current.cause
            steps++
        }
        return false
    }

    private fun torrentToTorrentInfo(torrent: Torrent, overrideTitle: String?): TorrentInfo {
        val hash = torrent.hash.orEmpty()
        val trackers = torrent.trackers ?: emptyList()
        return TorrentInfo(
            overrideTitle ?: torrent.title,
            torrent.file_stats?.map { file ->
                TorrentFile(file.path, file.id ?: 0, file.length, hash, trackers)
            } ?: emptyList(),
            hash,
            torrent.torrent_size ?: -1L,
            trackers,
        )
    }
}

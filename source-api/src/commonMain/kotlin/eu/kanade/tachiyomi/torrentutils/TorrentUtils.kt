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
import kotlinx.coroutines.runBlocking
import uy.kohesive.injekt.injectLazy
import java.net.SocketTimeoutException

object TorrentUtils {
    private val network: NetworkHelper by injectLazy()

    suspend fun getTorrentInfo(
        url: String,
        title: String,
    ): TorrentInfo {
        val torrent: Torrent = if (url.startsWith("magnet")) {
            // Magnet links require TorrServer to resolve file metadata.
            try {
                TorrentServerApi.addTorrent(url, title, "", "", false)
            } catch (_: SocketTimeoutException) {
                throw DeadTorrentException()
            } catch (_: Exception) {
                throw DisabledTorrServerException()
            }
        } else {
            // Parse .torrent files directly without starting TorrServer.
            try {
                network.client.get(url).use { response ->
                    TorrentHelpers.parseTorrentDetailsFromTorrentFileContent(response.body.byteStream())
                }
            } catch (_: SocketTimeoutException) {
                throw DeadTorrentException()
            }
        }
        return torrentToTorrentInfo(torrent, title)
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

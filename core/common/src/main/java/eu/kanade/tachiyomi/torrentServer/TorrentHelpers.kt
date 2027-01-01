package eu.kanade.tachiyomi.torrentServer

import eu.kanade.tachiyomi.torrentServer.bencode.BencodeParser
import eu.kanade.tachiyomi.torrentServer.bencode.BencodeValue
import eu.kanade.tachiyomi.torrentServer.bencode.BencodeWriter
import eu.kanade.tachiyomi.torrentServer.model.FileStat
import eu.kanade.tachiyomi.torrentServer.model.Torrent
import java.io.InputStream
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.Locale

object TorrentHelpers {
    fun parseTorrentDetailsFromTorrentFileContent(torrentFileContent: InputStream): Torrent {
        try {
            val parsed = BencodeParser.parse(torrentFileContent) as BencodeValue.Dictionary
            val infoDictionary = parsed.getByString("info") as BencodeValue.Dictionary
            val title = (infoDictionary.getByString("name") as BencodeValue.ByteString).toUTF8String()
            val hash = calculateInfoHash(infoDictionary)

            val trackers = ArrayList<String>()
            parsed.getByString("announce")?.let {
                trackers.add((it as BencodeValue.ByteString).toUTF8String())
            }
            parsed.getByString("announce-list")?.let {
                for (trackerList in (it as BencodeValue.List).value) {
                    for (tracker in (trackerList as BencodeValue.List).value) {
                        trackers.add((tracker as BencodeValue.ByteString).toUTF8String())
                    }
                }
            }

            val lengthEntry = infoDictionary.getByString("length") as BencodeValue.Integer?
            val filesEntry = infoDictionary.getByString("files") as BencodeValue.List?

            val (torrentSize: Long, fileStats: List<FileStat>) = when {
                lengthEntry !== null && filesEntry === null -> {
                    require(lengthEntry.value >= 0L) { "Negative torrent file length" }
                    lengthEntry.value to listOf(FileStat(null, title, lengthEntry.value))
                }
                filesEntry !== null && lengthEntry === null -> {
                    var totalSizeAcc: Long = 0
                    val parsedFiles = filesEntry.value.mapIndexed { i, file ->
                        val fileAsDict = file as BencodeValue.Dictionary
                        val fileSize = (fileAsDict.getByString("length") as BencodeValue.Integer).value
                        require(fileSize >= 0L) { "Negative torrent file length" }
                        val filePath = (fileAsDict.getByString("path") as BencodeValue.List).value.joinToString("/") {
                            (it as BencodeValue.ByteString).toUTF8String()
                        }
                        totalSizeAcc = try {
                            Math.addExact(totalSizeAcc, fileSize)
                        } catch (e: ArithmeticException) {
                            throw IllegalArgumentException("Torrent total size overflow", e)
                        }
                        FileStat(
                            id = i + 1,
                            path = filePath,
                            length = fileSize,
                        )
                    }
                    totalSizeAcc to parsedFiles
                }
                else -> throw IllegalArgumentException("Invalid torrent file")
            }

            return Torrent(
                title = title,
                hash = hash,
                torrent_size = torrentSize,
                file_stats = fileStats,
                trackers = trackers,
            )
        } catch (e: ClassCastException) {
            throw IllegalArgumentException("Invalid torrent file", e)
        }
    }

    private fun calculateInfoHash(infoDictionary: BencodeValue): String {
        class NullOutputStream : OutputStream() {
            override fun write(b: Int) {
                // discard bytes
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                // discard bytes
            }
        }

        val md = MessageDigest.getInstance("SHA-1")
        BencodeWriter.write(infoDictionary, DigestOutputStream(NullOutputStream(), md))
        val digestBytes = md.digest()

        val sb = StringBuilder(digestBytes.size * 2)
        for (b in digestBytes) {
            sb.append(String.format(Locale.ROOT, "%02x", b))
        }
        return sb.toString()
    }
}

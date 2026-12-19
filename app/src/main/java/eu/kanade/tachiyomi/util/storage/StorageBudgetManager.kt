package eu.kanade.tachiyomi.util.storage

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.data.DatabaseHandler
import tachiyomi.domain.anime.interactor.GetFavorites
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.util.Date

/**
 * Keeps Hikaru's long-term User Data and App Cache footprint bounded without deleting
 * library metadata, watch history, backups, or active favorite covers.
 */
object StorageBudgetManager {

    private const val BYTES_PER_MIB = 1024L * 1024L
    private const val MAX_TOTAL_CACHE_BYTES = 18L * BYTES_PER_MIB
    private const val TARGET_CACHE_BYTES = 14L * BYTES_PER_MIB
    private const val MAX_LOG_DIR_BYTES = 2L * BYTES_PER_MIB
    private const val LOG_RETENTION_MS = 3L * 24L * 60L * 60L * 1000L
    private const val TEMP_RETENTION_MS = 24L * 60L * 60L * 1000L
    private const val ORPHAN_COVER_RETENTION_MS = 7L * 24L * 60L * 60L * 1000L
    private const val ACTIVITY_LOG_RETENTION_MS = 14L * 24L * 60L * 60L * 1000L
    private const val LEGACY_SCHEDULE_POSTER_DIR = "schedule_poster_cache"
    private const val COVERS_DIR = "covers"
    private const val CUSTOM_COVERS_DIR = "covers/custom"

    private val protectedCacheSubdirs = setOf(
        "image_cache",
        "network_cache",
        "local_video_thumbnails",
        "schedule_poster_cache",
    )

    suspend fun enforce(context: Context) = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        runSafely("legacy schedule posters") { removeLegacySchedulePosterDir(context) }
        runSafely("logs") { pruneLogs(context, now) }
        runSafely("temp cache") { pruneStaleTempFiles(context.cacheDir, now) }
        runSafely("cache cap") { enforceCacheCap(context) }
        runSafely("orphan covers") { pruneOrphanCovers(context, now) }
        runSafely("database") { pruneDatabase(now) }
    }

    private fun removeLegacySchedulePosterDir(context: Context) {
        val legacyDir = File(context.filesDir, LEGACY_SCHEDULE_POSTER_DIR)
        if (legacyDir.exists()) {
            legacyDir.deleteRecursively()
        }
    }

    private fun pruneLogs(context: Context, now: Long) {
        val logDirs = listOfNotNull(
            File(context.filesDir, "logs"),
            context.getExternalFilesDir("logs"),
            File(context.cacheDir, "logs"),
        ).filter { it.isDirectory }
        val cutoff = now - LOG_RETENTION_MS
        for (dir in logDirs) {
            val files = dir.listFiles()?.filter { it.isFile }.orEmpty()
            files.filter { it.lastModified() < cutoff }.forEach { it.delete() }
            var remaining = dir.listFiles()?.filter { it.isFile }.orEmpty().sortedBy { it.lastModified() }
            var totalBytes = remaining.sumOf { it.length() }
            while (totalBytes > MAX_LOG_DIR_BYTES && remaining.isNotEmpty()) {
                val oldest = remaining.first()
                remaining = remaining.drop(1)
                val size = oldest.length()
                if (oldest.delete()) {
                    totalBytes -= size
                }
            }
        }
    }

    private fun pruneStaleTempFiles(cacheDir: File, now: Long) {
        if (!cacheDir.isDirectory) return
        val cutoff = now - TEMP_RETENTION_MS
        cacheDir.listFiles().orEmpty().forEach { child ->
            if (child.name in protectedCacheSubdirs) return@forEach
            val isTemp = child.name.endsWith(".tmp") ||
                child.name.endsWith(".part") ||
                child.name.startsWith("tmp") ||
                child.name.startsWith("crash")
            if (isTemp && child.lastModified() < cutoff) {
                child.deleteRecursively()
            }
        }
    }

    private fun enforceCacheCap(context: Context) {
        val roots = listOfNotNull(context.cacheDir, context.codeCacheDir).distinct()
        val files = roots.flatMap { collectFiles(it) }
        var totalBytes = files.sumOf { it.length() }
        if (totalBytes <= MAX_TOTAL_CACHE_BYTES) return
        val sorted = files.sortedBy { it.lastModified() }
        for (file in sorted) {
            if (totalBytes <= TARGET_CACHE_BYTES) break
            val size = file.length()
            if (file.delete()) {
                totalBytes -= size
            }
        }
    }

    private suspend fun pruneOrphanCovers(context: Context, now: Long) {
        val favorites = runCatching { Injekt.get<GetFavorites>().await() }.getOrNull() ?: return
        val activeKeys = HashSet<String>(favorites.size * 2)
        val activeCustomKeys = HashSet<String>(favorites.size)
        for (anime in favorites) {
            anime.thumbnailUrl?.takeIf { it.isNotBlank() }?.let { url ->
                activeKeys += DiskUtil.hashKeyForDisk(url)
            }
            activeCustomKeys += DiskUtil.hashKeyForDisk(anime.id.toString())
        }
        val cutoff = now - ORPHAN_COVER_RETENTION_MS
        val coversDir = context.getExternalFilesDir(COVERS_DIR) ?: File(context.filesDir, COVERS_DIR)
        coversDir.listFiles()?.filter { it.isFile }.orEmpty().forEach { file ->
            if (file.name !in activeKeys && file.lastModified() < cutoff) {
                file.delete()
            }
        }
        val customDir = context.getExternalFilesDir(CUSTOM_COVERS_DIR) ?: File(context.filesDir, CUSTOM_COVERS_DIR)
        customDir.listFiles()?.filter { it.isFile }.orEmpty().forEach { file ->
            if (file.name !in activeCustomKeys && file.lastModified() < cutoff) {
                file.delete()
            }
        }
    }

    private suspend fun pruneDatabase(now: Long) {
        val handler = runCatching { Injekt.get<DatabaseHandler>() }.getOrNull() ?: return
        val cutoffDate = Date(now - ACTIVITY_LOG_RETENTION_MS)
        runCatching {
            handler.await(inTransaction = true) {
                activity_logQueries.removeOldActivity(cutoffDate)
            }
        }
        handler.checkpointWal()
    }

    private fun collectFiles(root: File): List<File> {
        if (!root.exists()) return emptyList()
        val result = ArrayList<File>()
        root.walkTopDown().forEach { file ->
            if (file.isFile) result += file
        }
        return result
    }

    private suspend fun runSafely(label: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "StorageBudgetManager step failed: $label" }
        }
    }
}

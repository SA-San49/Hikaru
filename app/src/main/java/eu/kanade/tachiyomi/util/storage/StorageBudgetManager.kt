package eu.kanade.tachiyomi.util.storage

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import tachiyomi.data.DatabaseHandler
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File

/**
 * Lossless storage & cache optimizer.
 *
 * Instead of imposing arbitrary size caps or deleting cached images/history/user data, this:
 * 1. Migrates away any legacy duplicate schedule poster folder in filesDir.
 * 2. Losslessly compresses cold text/log files with GZIP BEST_COMPRESSION.
 * 3. Losslessly re-encodes cold PNG covers & schedule posters into WEBP_LOSSLESS (API 30+)
 *    only when strictly smaller, preserving bit-for-bit identical pixels.
 * 4. Removes only dead `.tmp`/`.part` leftovers older than 24 hours.
 * 5. Compacts empty dead SQLite pages via WAL checkpoint and conditional VACUUM with zero data loss.
 */
object StorageBudgetManager {
    private const val ONE_HOUR_MS = 60L * 60L * 1000L
    private const val LOG_COMPRESS_AGE_MS = 24L * ONE_HOUR_MS
    private const val TEMP_RETENTION_MS = 24L * ONE_HOUR_MS
    private const val IMAGE_OPTIMIZE_AGE_MS = 10L * 60L * 1000L
    private const val MAX_IMAGES_PER_PASS = 40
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
        runSafely("legacy announcement details") { removeLegacyAnnouncementDetailsFile(context) }
        runSafely("compress cold logs") { compressColdLogs(context, now) }
        runSafely("temp leftovers") { pruneStaleTempFiles(context.cacheDir, now) }
        runSafely("lossless cover optimize") { optimizeColdImages(context, now) }
        runSafely("database compact") { compactDatabase() }
    }

    private fun removeLegacySchedulePosterDir(context: Context) {
        val legacyDir = File(context.filesDir, LEGACY_SCHEDULE_POSTER_DIR)
        if (legacyDir.exists()) {
            legacyDir.deleteRecursively()
        }
    }

    private fun removeLegacyAnnouncementDetailsFile(context: Context) {
        val legacyDetails = File(File(context.filesDir, "announcements_cache_v5"), "details.json.gz")
        if (legacyDetails.exists()) {
            legacyDetails.delete()
        }
    }

    private fun compressColdLogs(context: Context, now: Long) {
        val logDirs = listOfNotNull(
            File(context.filesDir, "logs"),
            context.getExternalFilesDir("logs"),
            File(context.cacheDir, "logs"),
        ).filter { it.isDirectory }
        val cutoff = now - LOG_COMPRESS_AGE_MS
        for (dir in logDirs) {
            dir.listFiles()?.forEach { file ->
                if (!file.isFile || file.name.endsWith(".gz")) return@forEach
                val isTextLog = file.name.endsWith(".log") || file.name.endsWith(".txt")
                if (isTextLog && file.lastModified() < cutoff) {
                    LosslessCacheOptimizer.compressTextFileToGzip(file)
                }
            }
        }
    }

    private fun pruneStaleTempFiles(cacheDir: File, now: Long) {
        if (!cacheDir.isDirectory) return
        val cutoff = now - TEMP_RETENTION_MS
        cacheDir.listFiles().orEmpty().forEach { child ->
            if (child.name in protectedCacheSubdirs) return@forEach
            val isDeadTemp = child.name.endsWith(".tmp") || child.name.endsWith(".part")
            if (isDeadTemp && child.lastModified() < cutoff) {
                child.deleteRecursively()
            }
        }
    }

    private fun optimizeColdImages(context: Context, now: Long) {
        val cutoff = now - IMAGE_OPTIMIZE_AGE_MS
        val dirs = listOfNotNull(
            File(context.cacheDir, LEGACY_SCHEDULE_POSTER_DIR),
            context.getExternalFilesDir(COVERS_DIR) ?: File(context.filesDir, COVERS_DIR),
            context.getExternalFilesDir(CUSTOM_COVERS_DIR) ?: File(context.filesDir, CUSTOM_COVERS_DIR),
        ).filter { it.isDirectory }
        var processed = 0
        for (dir in dirs) {
            if (processed >= MAX_IMAGES_PER_PASS) break
            dir.walkTopDown()
                .filter { it.isFile && it.lastModified() < cutoff }
                .forEach { file ->
                    if (processed >= MAX_IMAGES_PER_PASS) return@forEach
                    val saved = LosslessCacheOptimizer.optimizeImageFileLosslessly(file)
                    if (saved > 0L) processed++
                }
        }
    }

    private suspend fun compactDatabase() {
        val handler = runCatching { Injekt.get<DatabaseHandler>() }.getOrNull() ?: return
        handler.checkpointWal()
        handler.vacuumIfFragmented()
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

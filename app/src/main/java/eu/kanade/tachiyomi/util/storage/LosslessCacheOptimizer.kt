package eu.kanade.tachiyomi.util.storage

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.Deflater
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.Inflater

/**
 * Zero-dependency lossless compression utilities built on Android's native zlib (DEFLATE/GZIP)
 * and WebP Lossless encoder. Never deletes user data and never replaces a file unless the
 * compressed output is strictly smaller than the original.
 */
object LosslessCacheOptimizer {
    private val BLOB_MAGIC = byteArrayOf('H'.code.toByte(), 'K'.code.toByte(), 'L'.code.toByte(), 'Z'.code.toByte())
    private val PNG_MAGIC = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    private const val STREAM_BUFFER_BYTES = 16 * 1024
    private const val MIN_COMPRESS_BYTES = 256
    private const val SAVINGS_NUMERATOR = 97
    private const val SAVINGS_DENOMINATOR = 100
    private const val LOSSLESS_QUALITY = 100

    /**
     * Compresses arbitrary bytes with [Deflater.BEST_COMPRESSION] and prefixes a tiny `HKLZ` header.
     * Returns [raw] untouched when already entropy-coded (e.g. JPEG/WebP) or when compression would
     * not save at least ~3%.
     */
    fun compressBytesIfSmaller(raw: ByteArray): ByteArray {
        if (raw.size < MIN_COMPRESS_BYTES || isCompressedBlob(raw)) return raw
        val deflater = Deflater(Deflater.BEST_COMPRESSION)
        val out = ByteArrayOutputStream(raw.size)
        return try {
            out.write(BLOB_MAGIC)
            deflater.setInput(raw)
            deflater.finish()
            val buf = ByteArray(STREAM_BUFFER_BYTES)
            while (!deflater.finished()) {
                val count = deflater.deflate(buf)
                if (count <= 0) break
                out.write(buf, 0, count)
            }
            val candidate = out.toByteArray()
            if (candidate.size < (raw.size * SAVINGS_NUMERATOR) / SAVINGS_DENOMINATOR) candidate else raw
        } finally {
            deflater.end()
        }
    }

    /** Restores bytes written by [compressBytesIfSmaller]; returns non-compressed input verbatim. */
    fun decompressBytesIfNeeded(data: ByteArray): ByteArray {
        if (!isCompressedBlob(data)) return data
        val inflater = Inflater()
        val out = ByteArrayOutputStream(data.size * 2)
        return try {
            inflater.setInput(data, BLOB_MAGIC.size, data.size - BLOB_MAGIC.size)
            val buf = ByteArray(STREAM_BUFFER_BYTES)
            while (!inflater.finished()) {
                val count = inflater.inflate(buf)
                if (count <= 0) break
                out.write(buf, 0, count)
            }
            out.toByteArray()
        } catch (_: Exception) {
            data
        } finally {
            inflater.end()
        }
    }

    fun isCompressedBlob(data: ByteArray): Boolean {
        if (data.size <= BLOB_MAGIC.size) return false
        for (i in BLOB_MAGIC.indices) {
            if (data[i] != BLOB_MAGIC[i]) return false
        }
        return true
    }

    /**
     * Losslessly re-encodes PNG image files as WEBP_LOSSLESS (API 30+) only when the output is
     * strictly smaller. Preserves the exact original file name so existing cache references stay valid.
     * Already-optimal JPEG/WebP/GIF/AVIF files are left untouched.
     */
    fun optimizeImageFileLosslessly(file: File): Long {
        if (!file.isFile || file.length() < MIN_COMPRESS_BYTES) return 0L
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return 0L
        val originalSize = file.length()
        if (!hasPngHeader(file)) return 0L
        val decoded = runCatching {
            BitmapFactory.decodeFile(
                file.absolutePath,
                BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 },
            )
        }.getOrNull() ?: return 0L
        return try {
            val baos = ByteArrayOutputStream(originalSize.toInt().coerceAtLeast(MIN_COMPRESS_BYTES))
            val encoded = decoded.compress(Bitmap.CompressFormat.WEBP_LOSSLESS, LOSSLESS_QUALITY, baos)
            if (!encoded) return 0L
            val webpBytes = baos.toByteArray()
            if (webpBytes.isEmpty() || webpBytes.size >= (originalSize * SAVINGS_NUMERATOR) / SAVINGS_DENOMINATOR) {
                return 0L
            }
            if (writeAtomically(file, webpBytes)) {
                originalSize - webpBytes.size
            } else {
                0L
            }
        } catch (_: Exception) {
            0L
        } finally {
            decoded.recycle()
        }
    }

    /**
     * Losslessly compresses a cold text/log file to `<name>.gz` using [Deflater.BEST_COMPRESSION]
     * without losing a single byte, deleting the raw original only after fsync succeeds.
     */
    fun compressTextFileToGzip(file: File): Long {
        if (!file.isFile || file.length() < MIN_COMPRESS_BYTES || file.name.endsWith(".gz")) return 0L
        val originalSize = file.length()
        val target = File(file.parentFile, "${file.name}.gz")
        val tmp = File(file.parentFile, "${file.name}.gz.${System.nanoTime()}.tmp")
        return try {
            FileInputStream(file).use { input ->
                FileOutputStream(tmp).use { fos ->
                    object : GZIPOutputStream(fos, STREAM_BUFFER_BYTES) {
                        init {
                            def.setLevel(Deflater.BEST_COMPRESSION)
                        }
                    }.use { gzip ->
                        input.copyTo(gzip, STREAM_BUFFER_BYTES)
                    }
                    fos.fd.sync()
                }
            }
            if (tmp.length() <= 0L || tmp.length() >= (originalSize * SAVINGS_NUMERATOR) / SAVINGS_DENOMINATOR) {
                tmp.delete()
                return 0L
            }
            if (target.exists()) target.delete()
            if (tmp.renameTo(target)) {
                val saved = originalSize - target.length()
                file.delete()
                saved.coerceAtLeast(0L)
            } else {
                tmp.delete()
                0L
            }
        } catch (_: Exception) {
            tmp.delete()
            0L
        }
    }

    fun readGzipBytes(data: ByteArray): ByteArray {
        if (data.size < 2 || data[0] != 0x1F.toByte() || data[1] != 0x8B.toByte()) return data
        return GZIPInputStream(ByteArrayInputStream(data), STREAM_BUFFER_BYTES).use { it.readBytes() }
    }

    private fun hasPngHeader(file: File): Boolean {
        return runCatching {
            val header = ByteArray(PNG_MAGIC.size)
            val read = FileInputStream(file).use { it.read(header) }
            read == PNG_MAGIC.size && header.contentEquals(PNG_MAGIC)
        }.getOrDefault(false)
    }

    private fun writeAtomically(target: File, bytes: ByteArray): Boolean {
        val parent = target.parentFile ?: return false
        val tmp = File(parent, "${target.name}.${System.nanoTime()}.tmp")
        return try {
            FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.fd.sync()
            }
            if (target.exists()) target.delete()
            if (tmp.renameTo(target)) {
                true
            } else {
                target.writeBytes(bytes)
                tmp.delete()
                true
            }
        } catch (_: Exception) {
            tmp.delete()
            false
        }
    }
}

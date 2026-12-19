package eu.kanade.tachiyomi.util.system

import android.app.Application
import android.graphics.Bitmap
import android.os.Build
import androidx.core.graphics.drawable.toBitmap
import androidx.palette.graphics.Palette
import coil3.BitmapImage
import coil3.asDrawable
import coil3.compose.AsyncImagePainter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import tachiyomi.domain.anime.model.AnimeCover
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

object CoverColorExtractor {

    private const val SAMPLE_MAX_DIMENSION_PX = 64f
    private val extractionSemaphore = Semaphore(1)

    suspend fun extract(
        cover: AnimeCover,
        state: AsyncImagePainter.State.Success,
        extractColor: Boolean = true,
        updateRatio: Boolean = true,
    ) {
        if (!extractColor && !updateRatio) return
        val image = state.result.image
        if (updateRatio && image.height > 0) {
            val ratio = image.width.toFloat() / image.height.toFloat()
            cover.ratio = ratio
            CoverColorObserver.updateRatio(cover.animeId, ratio)
        }
        if (!extractColor || cover.vibrantCoverColor != null || CoverColorObserver.get(cover.animeId) != null) {
            return
        }
        extractionSemaphore.withPermit {
            if (cover.vibrantCoverColor != null || CoverColorObserver.get(cover.animeId) != null) {
                return@withPermit
            }
            withContext(Dispatchers.Default) {
                val context = Injekt.get<Application>()
                val originalBitmap = when (image) {
                    is BitmapImage -> image.bitmap
                    else -> image.asDrawable(context.resources).toBitmap()
                }
                val copiedSoftware = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                    originalBitmap.config == Bitmap.Config.HARDWARE
                val softwareBitmap = if (copiedSoftware) {
                    originalBitmap.copy(Bitmap.Config.ARGB_8888, false)
                } else {
                    originalBitmap
                }
                val maxDim = maxOf(softwareBitmap.width, softwareBitmap.height).coerceAtLeast(1)
                val scale = SAMPLE_MAX_DIMENSION_PX / maxDim
                val scaledBitmap = if (scale < 1f) {
                    Bitmap.createScaledBitmap(
                        softwareBitmap,
                        (softwareBitmap.width * scale).toInt().coerceAtLeast(1),
                        (softwareBitmap.height * scale).toInt().coerceAtLeast(1),
                        true,
                    )
                } else {
                    softwareBitmap
                }
                try {
                    val palette = Palette.from(scaledBitmap).generate()
                    val color = palette.getVibrantColor(palette.getMutedColor(0))
                    if (color != 0) {
                        cover.vibrantCoverColor = color
                        CoverColorObserver.update(cover.animeId, color)
                    }
                } finally {
                    if (scaledBitmap !== softwareBitmap) {
                        scaledBitmap.recycle()
                    }
                    if (copiedSoftware && softwareBitmap !== originalBitmap) {
                        softwareBitmap.recycle()
                    }
                }
            }
        }
    }
}

package eu.kanade.tachiyomi.data.notification

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.view.View
import android.widget.RemoteViews
import androidx.annotation.ColorInt
import androidx.core.app.NotificationCompat
import androidx.core.graphics.ColorUtils
import androidx.palette.graphics.Palette
import coil3.asDrawable
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.size.Scale
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.util.system.getBitmapOrNull
import java.io.File

/**
 * Shared notification styling helper that extracts an adaptive palette from anime posters and
 * renders rounded, non-duplicated collapsed and expanded RemoteViews templates.
 */
object HikaruNotificationStyler {

    private const val POSTER_TARGET_WIDTH_PX = 280
    private const val POSTER_TARGET_HEIGHT_PX = 400
    private const val POSTER_CORNER_RADIUS_PX = 32f
    private const val COLLAPSED_POSTER_WIDTH_PX = 140
    private const val COLLAPSED_POSTER_HEIGHT_PX = 196
    private const val COLLAPSED_POSTER_CORNER_RADIUS_PX = 20f
    private const val COLLAPSED_BACKDROP_WIDTH_PX = 720
    private const val COLLAPSED_BACKDROP_HEIGHT_PX = 136
    private const val COLLAPSED_BACKDROP_CORNER_RADIUS_PX = 38f
    private const val EXPANDED_BACKDROP_WIDTH_PX = 720
    private const val EXPANDED_BACKDROP_HEIGHT_PX = 320
    private const val EXPANDED_BACKDROP_CORNER_RADIUS_PX = 48f
    private const val STROKE_WIDTH_PX = 3f
    private const val BORDER_INSET_PX = 1.5f
    private const val BORDER_ALPHA = 110
    private const val SUBTITLE_ALPHA = 215
    private const val DETAIL_ALPHA = 185
    private const val LUMINANCE_THRESHOLD = 0.45
    private const val BACKDROP_DARKEN_FACTOR = 0.72f
    private const val BACKDROP_SECONDARY_BLEND = 0.80f
    private const val ACCENT_BRIGHTEN_BLEND = 0.16f
    private const val BADGE_LIGHT_BLEND = 0.35f
    private const val CENTER_HALF = 2f
    private const val DEFAULT_ACCENT_COLOR = 0xFF4C8DF6.toInt()
    private const val DEFAULT_BASE_DARK = 0xFF10131C.toInt()
    private const val DEFAULT_DEEP_TINT = 0xFF182235.toInt()
    private const val LIGHT_TEXT_PRIMARY = 0xFFF7F8FC.toInt()
    private const val DARK_TEXT_PRIMARY = 0xFF11131A.toInt()

    data class PosterPalette(
        @ColorInt val baseColor: Int,
        @ColorInt val accentColor: Int,
    )

    suspend fun loadHighResPoster(
        context: Context,
        data: Any?,
        cachedFile: File? = null,
    ): Bitmap? {
        if (cachedFile != null && cachedFile.exists() && cachedFile.length() > 0L) {
            decodeCachedFile(cachedFile)?.let { return toCrispRoundedPoster(it) }
        }
        if (data == null) return null
        val bitmap = runCatching {
            val request = ImageRequest.Builder(context)
                .data(data)
                .size(POSTER_TARGET_WIDTH_PX, POSTER_TARGET_HEIGHT_PX)
                .scale(Scale.FILL)
                .allowHardware(false)
                .build()
            context.imageLoader.execute(request).image
                ?.asDrawable(context.resources)
                ?.getBitmapOrNull()
        }.getOrNull() ?: return null
        return toCrispRoundedPoster(bitmap)
    }

    private fun decodeCachedFile(file: File): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        var sampleSize = 1
        while (
            bounds.outWidth > POSTER_TARGET_WIDTH_PX * 2 &&
            bounds.outHeight > POSTER_TARGET_HEIGHT_PX * 2
        ) {
            sampleSize *= 2
            bounds.outWidth /= 2
            bounds.outHeight /= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        BitmapFactory.decodeFile(file.absolutePath, opts)
    }.getOrNull()

    fun toSoftwareBitmap(source: Bitmap): Bitmap {
        val isHardware = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            source.config == Bitmap.Config.HARDWARE
        return if (isHardware) {
            source.copy(Bitmap.Config.ARGB_8888, false)
        } else {
            source
        }
    }

    fun toCrispRoundedPoster(
        source: Bitmap,
        targetWidth: Int = POSTER_TARGET_WIDTH_PX,
        targetHeight: Int = POSTER_TARGET_HEIGHT_PX,
        cornerRadiusPx: Float = POSTER_CORNER_RADIUS_PX,
    ): Bitmap {
        val sw = toSoftwareBitmap(source)
        val out = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val shader = BitmapShader(sw, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        val scale = maxOf(
            targetWidth.toFloat() / sw.width.coerceAtLeast(1),
            targetHeight.toFloat() / sw.height.coerceAtLeast(1),
        )
        val dx = (targetWidth - sw.width * scale) / CENTER_HALF
        val dy = (targetHeight - sw.height * scale) / CENTER_HALF
        val matrix = Matrix().apply {
            setScale(scale, scale)
            postTranslate(dx, dy)
        }
        shader.setLocalMatrix(matrix)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            this.shader = shader
        }
        val rect = RectF(0f, 0f, targetWidth.toFloat(), targetHeight.toFloat())
        canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, paint)
        return out
    }

    fun extractPalette(
        posterBitmap: Bitmap?,
        @ColorInt fallbackAccent: Int = DEFAULT_ACCENT_COLOR,
    ): PosterPalette {
        if (posterBitmap == null) {
            return PosterPalette(
                baseColor = DEFAULT_BASE_DARK,
                accentColor = fallbackAccent,
            )
        }
        val sw = toSoftwareBitmap(posterBitmap)
        val palette = runCatching { Palette.from(sw).generate() }.getOrNull()
            ?: return PosterPalette(DEFAULT_BASE_DARK, fallbackAccent)

        val vibrant = palette.getVibrantColor(
            palette.getLightVibrantColor(fallbackAccent),
        )
        val darkTone = palette.getDarkVibrantColor(
            palette.getDarkMutedColor(
                palette.getDominantColor(DEFAULT_DEEP_TINT),
            ),
        )
        val richBase = ColorUtils.blendARGB(darkTone, DEFAULT_BASE_DARK, BACKDROP_DARKEN_FACTOR)
        val boostedAccent = ColorUtils.blendARGB(vibrant, Color.WHITE, ACCENT_BRIGHTEN_BLEND)
        return PosterPalette(
            baseColor = richBase,
            accentColor = boostedAccent,
        )
    }

    fun applyRichPosterNotification(
        builder: NotificationCompat.Builder,
        context: Context,
        title: String,
        subtitle: String,
        detailText: String? = null,
        badgeText: String? = null,
        posterBitmap: Bitmap? = null,
        @ColorInt fallbackAccent: Int = context.getColor(R.color.accent_blue),
        subText: String? = null,
    ): NotificationCompat.Builder {
        val palette = extractPalette(posterBitmap, fallbackAccent)
        val isDark = ColorUtils.calculateLuminance(palette.baseColor) < LUMINANCE_THRESHOLD
        val primaryTextColor = if (isDark) LIGHT_TEXT_PRIMARY else DARK_TEXT_PRIMARY
        val secondaryTextColor = ColorUtils.setAlphaComponent(primaryTextColor, SUBTITLE_ALPHA)
        val detailTextColor = ColorUtils.setAlphaComponent(primaryTextColor, DETAIL_ALPHA)
        val badgeTextColor = ColorUtils.blendARGB(
            palette.accentColor,
            Color.WHITE,
            BADGE_LIGHT_BLEND,
        )
        val collapsedBackdrop = createGradientBackdrop(
            baseColor = palette.baseColor,
            accentColor = palette.accentColor,
            widthPx = COLLAPSED_BACKDROP_WIDTH_PX,
            heightPx = COLLAPSED_BACKDROP_HEIGHT_PX,
            cornerRadiusPx = COLLAPSED_BACKDROP_CORNER_RADIUS_PX,
        )
        val expandedBackdrop = createGradientBackdrop(
            baseColor = palette.baseColor,
            accentColor = palette.accentColor,
            widthPx = EXPANDED_BACKDROP_WIDTH_PX,
            heightPx = EXPANDED_BACKDROP_HEIGHT_PX,
            cornerRadiusPx = EXPANDED_BACKDROP_CORNER_RADIUS_PX,
        )
        val collapsedPoster = posterBitmap?.let {
            toCrispRoundedPoster(
                source = it,
                targetWidth = COLLAPSED_POSTER_WIDTH_PX,
                targetHeight = COLLAPSED_POSTER_HEIGHT_PX,
                cornerRadiusPx = COLLAPSED_POSTER_CORNER_RADIUS_PX,
            )
        }
        val expandedPoster = posterBitmap?.let {
            toCrispRoundedPoster(
                source = it,
                targetWidth = POSTER_TARGET_WIDTH_PX,
                targetHeight = POSTER_TARGET_HEIGHT_PX,
                cornerRadiusPx = POSTER_CORNER_RADIUS_PX,
            )
        }
        val collapsedEyebrow = buildCollapsedEyebrow(badgeText, subtitle)

        val collapsed = RemoteViews(context.packageName, R.layout.notification_rich_collapsed).apply {
            bindRichViews(
                content = RichTemplateContent(
                    title = title,
                    subtitle = "",
                    detailText = null,
                    badgeText = collapsedEyebrow,
                    includeDetail = false,
                ),
                style = RichTemplateStyle(
                    backdrop = collapsedBackdrop,
                    posterBitmap = collapsedPoster,
                    primaryTextColor = primaryTextColor,
                    secondaryTextColor = secondaryTextColor,
                    detailTextColor = detailTextColor,
                    badgeTextColor = badgeTextColor,
                ),
            )
        }
        val expanded = RemoteViews(context.packageName, R.layout.notification_rich_expanded).apply {
            bindRichViews(
                content = RichTemplateContent(
                    title = title,
                    subtitle = subtitle,
                    detailText = detailText,
                    badgeText = badgeText,
                    includeDetail = true,
                ),
                style = RichTemplateStyle(
                    backdrop = expandedBackdrop,
                    posterBitmap = expandedPoster,
                    primaryTextColor = primaryTextColor,
                    secondaryTextColor = secondaryTextColor,
                    detailTextColor = detailTextColor,
                    badgeTextColor = badgeTextColor,
                ),
            )
        }

        builder
            .setColor(palette.accentColor)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setLargeIcon(null as Bitmap?)
            .setCustomContentView(collapsed)
            .setCustomBigContentView(expanded)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())

        if (!subText.isNullOrBlank()) {
            builder.setSubText(subText)
        }
        return builder
    }

    internal fun buildCollapsedEyebrow(badgeText: String?, subtitle: String?): String? {
        val cleanBadge = badgeText?.trim().orEmpty()
        val cleanSub = subtitle?.trim().orEmpty()
        val badgeLower = cleanBadge.lowercase()
        val subLower = cleanSub.lowercase()
        val isRedundant = cleanBadge.isNotEmpty() && cleanSub.isNotEmpty() && (
            subLower.contains(badgeLower) ||
                badgeLower.contains(subLower) ||
                (badgeLower.startsWith("episode ") && subLower.startsWith("episode "))
            )
        return when {
            isRedundant -> cleanBadge
            cleanBadge.isNotEmpty() && cleanSub.isNotEmpty() -> "$cleanBadge · $cleanSub"
            cleanBadge.isNotEmpty() -> cleanBadge
            cleanSub.isNotEmpty() -> cleanSub
            else -> null
        }
    }

    fun applyAccentStatusStyle(
        builder: NotificationCompat.Builder,
        @ColorInt accentColor: Int,
        subText: String? = null,
        posterBitmap: Bitmap? = null,
        colorizeOngoing: Boolean = false,
    ): NotificationCompat.Builder {
        builder.setColor(accentColor)
        if (!subText.isNullOrBlank()) {
            builder.setSubText(subText)
        }
        if (posterBitmap != null) {
            builder.setLargeIcon(toCrispRoundedPoster(posterBitmap))
        }
        if (colorizeOngoing) {
            builder.setColorized(true)
        }
        return builder
    }

    private data class RichTemplateContent(
        val title: String,
        val subtitle: String,
        val detailText: String?,
        val badgeText: String?,
        val includeDetail: Boolean,
    )

    private data class RichTemplateStyle(
        val backdrop: Bitmap,
        val posterBitmap: Bitmap?,
        @ColorInt val primaryTextColor: Int,
        @ColorInt val secondaryTextColor: Int,
        @ColorInt val detailTextColor: Int,
        @ColorInt val badgeTextColor: Int,
    )

    private fun RemoteViews.bindRichViews(
        content: RichTemplateContent,
        style: RichTemplateStyle,
    ) {
        setImageViewBitmap(R.id.notif_backdrop, style.backdrop)
        setTextViewText(R.id.notif_title, content.title)
        setTextColor(R.id.notif_title, style.primaryTextColor)
        if (content.subtitle.isNotBlank()) {
            setViewVisibility(R.id.notif_subtitle, View.VISIBLE)
            setTextViewText(R.id.notif_subtitle, content.subtitle)
            setTextColor(R.id.notif_subtitle, style.secondaryTextColor)
        } else {
            setViewVisibility(R.id.notif_subtitle, View.GONE)
        }
        if (!content.badgeText.isNullOrBlank()) {
            setViewVisibility(R.id.notif_badge, View.VISIBLE)
            setTextViewText(R.id.notif_badge, content.badgeText)
            setTextColor(R.id.notif_badge, style.badgeTextColor)
        } else {
            setViewVisibility(R.id.notif_badge, View.GONE)
        }
        if (content.includeDetail) {
            if (!content.detailText.isNullOrBlank()) {
                setViewVisibility(R.id.notif_detail, View.VISIBLE)
                setTextViewText(R.id.notif_detail, content.detailText)
                setTextColor(R.id.notif_detail, style.detailTextColor)
            } else {
                setViewVisibility(R.id.notif_detail, View.GONE)
            }
        }
        if (style.posterBitmap != null) {
            setViewVisibility(R.id.notif_poster, View.VISIBLE)
            setImageViewBitmap(R.id.notif_poster, style.posterBitmap)
        } else {
            setViewVisibility(R.id.notif_poster, View.GONE)
        }
    }

    private fun createGradientBackdrop(
        @ColorInt baseColor: Int,
        @ColorInt accentColor: Int,
        widthPx: Int,
        heightPx: Int,
        cornerRadiusPx: Float,
    ): Bitmap {
        val out = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val endColor = ColorUtils.blendARGB(accentColor, baseColor, BACKDROP_SECONDARY_BLEND)
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f,
                0f,
                widthPx.toFloat(),
                heightPx.toFloat(),
                baseColor,
                endColor,
                Shader.TileMode.CLAMP,
            )
        }
        val fillRect = RectF(0f, 0f, widthPx.toFloat(), heightPx.toFloat())
        canvas.drawRoundRect(fillRect, cornerRadiusPx, cornerRadiusPx, fillPaint)
        val strokeRect = RectF(
            BORDER_INSET_PX,
            BORDER_INSET_PX,
            widthPx.toFloat() - BORDER_INSET_PX,
            heightPx.toFloat() - BORDER_INSET_PX,
        )
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = STROKE_WIDTH_PX
            color = ColorUtils.setAlphaComponent(accentColor, BORDER_ALPHA)
        }
        canvas.drawRoundRect(strokeRect, cornerRadiusPx, cornerRadiusPx, borderPaint)
        return out
    }
}

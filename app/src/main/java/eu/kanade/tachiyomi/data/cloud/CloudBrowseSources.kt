package eu.kanade.tachiyomi.data.cloud

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.model.Extension
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * Persists user-added Cloud Storage Browse Extensions (root or specific folder of
 * Google Drive, Dropbox, MEGA, Microsoft OneDrive, or pCloud) and exposes them as
 * native Hikaru extensions with their official brand vector icons.
 */
@Suppress("TooManyFunctions", "MagicNumber")
object CloudBrowseSources {

    const val PKG_PREFIX = "cloud.source."
    private const val PREF_NAME = "cloud_browse_sources_prefs"
    private const val KEY_ENTRIES = "entries_json"
    private const val SOURCE_ID_PREFIX = 0x434C_0000_0000_0000L
    private const val SOURCE_ID_MASK = 0xFFFF_0000_0000_0000L
    private const val SOURCE_ID_BODY_MASK = 0x0000_FFFF_FFFF_FFFFL
    private const val FNV_OFFSET = -3750763034362895579L
    private const val FNV_PRIME = 1099511628211L
    private const val ICON_PX = 192
    private const val CORNER_RADIUS_PX = 40f
    private const val ICON_PADDING_RATIO = 0.16f
    private const val BORDER_STROKE_PX = 3f
    private const val WHITE_BG = 0xFFFFFFFF.toInt()
    private const val SUBTLE_BORDER = 0x1F000000

    data class Entry(
        val key: String,
        val providerId: String,
        val folderId: String,
        val title: String,
        val folderName: String = "",
    ) {
        val provider: CloudProvider
            get() = CloudProvider.fromId(providerId) ?: CloudProvider.GOOGLE_DRIVE

        val sourceId: Long
            get() = computeSourceId(key)

        val pkgName: String
            get() = "$PKG_PREFIX$key"
    }

    @Volatile
    private var loaded: Boolean = false

    private val _sourcesFlow = MutableStateFlow<List<Entry>>(emptyList())
    val sourcesFlow: StateFlow<List<Entry>> = _sourcesFlow.asStateFlow()

    fun ensureLoaded(context: Context): List<Entry> {
        if (!loaded) {
            synchronized(this) {
                if (!loaded) {
                    val prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                    val parsed = parse(prefs.getString(KEY_ENTRIES, "").orEmpty())
                    _sourcesFlow.value = parsed
                    loaded = true
                }
            }
        }
        return _sourcesFlow.value
    }

    fun isCloudSourceId(sourceId: Long): Boolean =
        (sourceId and SOURCE_ID_MASK) == SOURCE_ID_PREFIX

    fun isCloudPkg(pkgName: String): Boolean =
        pkgName.startsWith(PKG_PREFIX)

    fun keyFor(provider: CloudProvider, folderId: String): String {
        val norm = folderId.trim().ifBlank { "root" }
        return "${provider.id}_${fnv64Hex(norm)}"
    }

    fun contains(entries: List<Entry>, provider: CloudProvider, folderId: String): Boolean {
        val k = keyFor(provider, folderId)
        return entries.any { it.key == k }
    }

    fun addOrUpdate(
        context: Context,
        provider: CloudProvider,
        folderId: String,
        title: String,
        folderName: String = "",
    ): Entry {
        ensureLoaded(context)
        val key = keyFor(provider, folderId)
        val cleanTitle = title.trim().ifBlank {
            if (folderName.isNotBlank()) "${provider.displayName} • $folderName" else provider.displayName
        }
        val entry = Entry(
            key = key,
            providerId = provider.id,
            folderId = folderId,
            title = cleanTitle,
            folderName = folderName.trim(),
        )
        synchronized(this) {
            val current = _sourcesFlow.value.toMutableList()
            val idx = current.indexOfFirst { it.key == key }
            if (idx >= 0) {
                current[idx] = entry
            } else {
                current.add(0, entry)
            }
            persistLocked(context, current)
        }
        enableInSourcePreferences(entry.sourceId)
        return entry
    }

    fun remove(context: Context, provider: CloudProvider, folderId: String) {
        ensureLoaded(context)
        val key = keyFor(provider, folderId)
        synchronized(this) {
            val next = _sourcesFlow.value.filterNot { it.key == key }
            persistLocked(context, next)
        }
    }

    fun removeByPkgName(context: Context, pkgName: String) {
        ensureLoaded(context)
        val key = pkgName.removePrefix(PKG_PREFIX)
        synchronized(this) {
            val next = _sourcesFlow.value.filterNot { it.key == key }
            persistLocked(context, next)
        }
    }

    fun toInstalledExtensions(context: Context, entries: List<Entry>): List<Extension.Installed> =
        entries.map { entry ->
            val source = CloudCatalogueSource(entry)
            val drawable = buildProviderDrawable(context, entry.provider)
            val subLabel = if (entry.folderName.isNotBlank()) {
                "${entry.provider.displayName} • ${entry.folderName}"
            } else {
                entry.provider.displayName
            }
            Extension.Installed(
                name = entry.title,
                pkgName = entry.pkgName,
                versionName = subLabel,
                versionCode = 1L,
                libVersion = 1.6,
                lang = "all",
                isNsfw = false,
                isTorrent = false,
                pkgFactory = null,
                sources = listOf(source),
                icon = drawable,
                hasUpdate = false,
                isObsolete = false,
                isShared = false,
                signatureHash = "cloud",
                repoUrl = null,
                author = entry.provider.displayName,
            )
        }

    fun getDrawableForSource(context: Context, sourceId: Long): Drawable? {
        val entry = ensureLoaded(context).firstOrNull { it.sourceId == sourceId } ?: return null
        return buildProviderDrawable(context, entry.provider)
    }

    fun getTitleForSource(context: Context, sourceId: Long): String? =
        ensureLoaded(context).firstOrNull { it.sourceId == sourceId }?.title

    fun buildProviderDrawable(context: Context, provider: CloudProvider): Drawable {
        val out = Bitmap.createBitmap(ICON_PX, ICON_PX, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val rect = RectF(0f, 0f, ICON_PX.toFloat(), ICON_PX.toFloat())
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = WHITE_BG
            style = Paint.Style.FILL
        }
        canvas.drawRoundRect(rect, CORNER_RADIUS_PX, CORNER_RADIUS_PX, bgPaint)
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = SUBTLE_BORDER
            style = Paint.Style.STROKE
            strokeWidth = BORDER_STROKE_PX
        }
        val inset = BORDER_STROKE_PX / 2f
        val borderRect = RectF(inset, inset, ICON_PX - inset, ICON_PX - inset)
        canvas.drawRoundRect(borderRect, CORNER_RADIUS_PX, CORNER_RADIUS_PX, borderPaint)
        val vector = ContextCompat.getDrawable(context, provider.logoRes)
        if (vector != null) {
            val pad = (ICON_PX * ICON_PADDING_RATIO).toInt()
            vector.setBounds(pad, pad, ICON_PX - pad, ICON_PX - pad)
            vector.draw(canvas)
        }
        return BitmapDrawable(context.resources, out)
    }

    private fun persistLocked(context: Context, entries: List<Entry>) {
        val prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        prefs.edit { putString(KEY_ENTRIES, encode(entries)) }
        _sourcesFlow.value = entries
    }

    private fun enableInSourcePreferences(sourceId: Long) {
        runCatching {
            val sourcePrefs = Injekt.get<SourcePreferences>()
            val langs = sourcePrefs.enabledLanguages().get()
            if ("all" !in langs) {
                sourcePrefs.enabledLanguages().set(langs + "all")
            }
            val disabled = sourcePrefs.disabledSources().get()
            val idStr = sourceId.toString()
            if (idStr in disabled) {
                sourcePrefs.disabledSources().set(disabled - idStr)
            }
        }
    }

    private fun computeSourceId(key: String): Long {
        var h = FNV_OFFSET
        for (ch in key) {
            h = h xor ch.code.toLong()
            h *= FNV_PRIME
        }
        return SOURCE_ID_PREFIX or (h and SOURCE_ID_BODY_MASK)
    }

    private fun fnv64Hex(raw: String): String {
        var h = FNV_OFFSET
        for (ch in raw) {
            h = h xor ch.code.toLong()
            h *= FNV_PRIME
        }
        return java.lang.Long.toUnsignedString(h, 16)
    }

    private fun parse(raw: String): List<Entry> {
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val key = obj.optString("k")
                    val providerId = obj.optString("p")
                    val title = obj.optString("t")
                    if (key.isBlank() || providerId.isBlank() || CloudProvider.fromId(providerId) == null) continue
                    add(
                        Entry(
                            key = key,
                            providerId = providerId,
                            folderId = obj.optString("f"),
                            title = title.ifBlank { providerId },
                            folderName = obj.optString("fn"),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun encode(entries: List<Entry>): String {
        val arr = JSONArray()
        entries.forEach { e ->
            arr.put(
                JSONObject().apply {
                    put("k", e.key)
                    put("p", e.providerId)
                    put("f", e.folderId)
                    put("t", e.title)
                    put("fn", e.folderName)
                },
            )
        }
        return arr.toString()
    }
}

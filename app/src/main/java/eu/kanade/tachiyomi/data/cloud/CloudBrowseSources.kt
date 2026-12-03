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
 * Persists user-added Cloud Storage Browse extensions so each connected cloud storage
 * (Google Drive, Dropbox, MEGA) can appear as a single full-storage Browse extension
 * with auto-grouping, preferred quality, and original filename preferences.
 */
@Suppress("TooManyFunctions")
object CloudBrowseSources {
    private const val PREF_NAME = "hikaru_cloud_browse_sources"
    private const val KEY_ENTRIES = "entries_json"
    private const val PKG_PREFIX = "hikaru.cloud."

    // Distinct 64-bit source ID prefix so cloud sources never collide with Telegram (0x5447_...)
    // or regular third-party extensions.
    private const val SOURCE_ID_PREFIX = 0x434C_0000_0000_0000L
    private const val SOURCE_ID_MASK = 0x7FFF_0000_0000_0000L
    private const val SOURCE_ID_BODY_MASK = 0x0000_FFFF_FFFF_FFFFL
    private const val FNV_OFFSET = -3750763034362895579L
    private const val FNV_PRIME = 1099511628211L

    private const val ICON_PX = 192
    private const val CORNER_RADIUS_PX = 42f
    private const val BORDER_STROKE_PX = 3f
    private const val ICON_PADDING_RATIO = 0.16f
    private const val WHITE_BG = 0xFFFFFFFF.toInt()
    private const val SUBTLE_BORDER = 0x26000000

    data class Entry(
        val key: String,
        val providerId: String,
        val folderId: String,
        val title: String,
        val folderName: String = "",
    ) {
        val provider: CloudProvider
            get() = CloudProvider.fromId(providerId) ?: CloudProvider.GOOGLE_DRIVE

        val pkgName: String
            get() = "$PKG_PREFIX$key"

        val sourceId: Long
            get() = computeSourceId(key)
    }

    @Volatile
    private var loaded = false

    private val _sourcesFlow = MutableStateFlow<List<Entry>>(emptyList())
    val sourcesFlow: StateFlow<List<Entry>> = _sourcesFlow.asStateFlow()

    fun ensureLoaded(context: Context): List<Entry> {
        if (!loaded) {
            synchronized(this) {
                if (!loaded) {
                    val prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                    val raw = prefs.getString(KEY_ENTRIES, "").orEmpty()
                    val parsed = parseAndNormalize(raw)
                    val normalizedJson = encode(parsed)
                    if (raw.isNotBlank() && normalizedJson != raw) {
                        prefs.edit { putString(KEY_ENTRIES, normalizedJson) }
                    }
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

    fun keyFor(provider: CloudProvider): String = provider.id

    fun contains(entries: List<Entry>, provider: CloudProvider): Boolean =
        entries.any { it.providerId == provider.id }

    /**
     * Adds or updates the single full-storage Browse extension for [provider].
     * Always spans the entire cloud storage (never folder-specific) and never duplicates.
     */
    fun addOrUpdate(
        context: Context,
        provider: CloudProvider,
    ): Entry {
        ensureLoaded(context)
        val entry = Entry(
            key = keyFor(provider),
            providerId = provider.id,
            folderId = CloudStorageClient.rootFolderId(provider),
            title = provider.displayName,
            folderName = "",
        )
        synchronized(this) {
            val withoutDupes = _sourcesFlow.value.filterNot { it.providerId == provider.id }
            val next = listOf(entry) + withoutDupes
            persistLocked(context, next)
        }
        enableInSourcePreferences(entry.sourceId)
        return entry
    }

    fun remove(context: Context, provider: CloudProvider) {
        ensureLoaded(context)
        synchronized(this) {
            val next = _sourcesFlow.value.filterNot { it.providerId == provider.id }
            persistLocked(context, next)
        }
    }

    fun removeByPkgName(context: Context, pkgName: String) {
        ensureLoaded(context)
        val key = pkgName.removePrefix(PKG_PREFIX)
        synchronized(this) {
            val next = _sourcesFlow.value.filterNot { it.key == key || it.providerId == key }
            persistLocked(context, next)
        }
    }

    fun toInstalledExtensions(context: Context, entries: List<Entry>): List<Extension.Installed> =
        entries.map { entry ->
            val source = CloudCatalogueSource(entry)
            val drawable = buildProviderDrawable(context, entry.provider)
            Extension.Installed(
                name = entry.provider.displayName,
                pkgName = entry.pkgName,
                versionName = entry.provider.displayName,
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
        ensureLoaded(context).firstOrNull { it.sourceId == sourceId }?.provider?.displayName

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

    private fun parseAndNormalize(raw: String): List<Entry> {
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val seenProviders = HashSet<String>()
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val providerId = obj.optString("p")
                    val provider = CloudProvider.fromId(providerId) ?: continue
                    if (!seenProviders.add(provider.id)) continue
                    add(
                        Entry(
                            key = keyFor(provider),
                            providerId = provider.id,
                            folderId = CloudStorageClient.rootFolderId(provider),
                            title = provider.displayName,
                            folderName = "",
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

package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.comments.model.DantotsuUser
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore

class CommentsPreferences(
    private val preferenceStore: PreferenceStore,
    private val json: Json,
) {

    fun authToken(): Preference<String> =
        preferenceStore.getString(Preference.privateKey("dantotsu_comments_auth_token"), "")

    fun cachedUserJson(): Preference<String> =
        preferenceStore.getString(Preference.privateKey("dantotsu_comments_user_json"), "")

    fun acceptedRulesVersion(): Preference<Int> =
        preferenceStore.getInt("dantotsu_comments_rules_version", 0)

    fun blurProfanity(): Preference<Boolean> =
        preferenceStore.getBoolean("dantotsu_comments_blur_profanity", true)

    fun imageUploadEndpoint(): Preference<String> =
        preferenceStore.getString("hikaru_comments_image_upload_url", "")

    fun imageUploadAuthHeader(): Preference<String> =
        preferenceStore.getString(Preference.privateKey("hikaru_comments_image_upload_auth"), "")

    fun mediaOverride(animeId: Long): Preference<String> =
        preferenceStore.getString("hikaru_comments_media_override_$animeId", "")

    fun loadCachedUser(): DantotsuUser? {
        val raw = cachedUserJson().get()
        if (raw.isBlank()) return null
        return runCatching { json.decodeFromString<DantotsuUser>(raw) }.getOrNull()
    }

    fun saveSession(token: String, user: DantotsuUser) {
        authToken().set(token)
        cachedUserJson().set(json.encodeToString(user))
    }

    fun saveUser(user: DantotsuUser) {
        cachedUserJson().set(json.encodeToString(user))
    }

    fun clearSession() {
        authToken().delete()
        cachedUserJson().delete()
    }

    fun hasAcceptedCurrentRules(): Boolean = acceptedRulesVersion().get() >= CURRENT_RULES_VERSION

    fun markRulesAccepted() {
        acceptedRulesVersion().set(CURRENT_RULES_VERSION)
    }

    fun recentGifsJson(): Preference<String> =
        preferenceStore.getString("hikaru_comments_recent_gifs", "")

    fun favoriteGifsJson(): Preference<String> =
        preferenceStore.getString("hikaru_comments_favorite_gifs", "")

    fun loadRecentGifs(): List<SavedGifEntry> = decodeGifEntries(recentGifsJson().get())

    fun recordRecentGif(entry: SavedGifEntry): List<SavedGifEntry> {
        val updated = (listOf(entry) + loadRecentGifs().filterNot { it.url == entry.url })
            .take(MAX_RECENT_GIFS)
        recentGifsJson().set(encodeGifEntries(updated))
        return updated
    }

    fun loadFavoriteGifs(): List<SavedGifEntry> = decodeGifEntries(favoriteGifsJson().get())

    fun toggleFavoriteGif(entry: SavedGifEntry): List<SavedGifEntry> {
        val current = loadFavoriteGifs()
        val updated = if (current.any { it.url == entry.url }) {
            current.filterNot { it.url == entry.url }
        } else {
            (listOf(entry) + current).take(MAX_FAVORITE_GIFS)
        }
        favoriteGifsJson().set(encodeGifEntries(updated))
        return updated
    }

    private fun encodeGifEntries(entries: List<SavedGifEntry>): String {
        val array = JsonArray(
            entries.map { entry ->
                JsonObject(
                    mapOf(
                        "id" to JsonPrimitive(entry.id),
                        "url" to JsonPrimitive(entry.url),
                        "previewUrl" to JsonPrimitive(entry.previewUrl),
                        "width" to JsonPrimitive(entry.width),
                        "height" to JsonPrimitive(entry.height),
                        "title" to JsonPrimitive(entry.title),
                        "source" to JsonPrimitive(entry.source),
                        "isSticker" to JsonPrimitive(entry.isSticker),
                    ),
                )
            },
        )
        return array.toString()
    }

    private fun decodeGifEntries(raw: String): List<SavedGifEntry> {
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val array = json.parseToJsonElement(raw).jsonArray
            array.mapNotNull { el ->
                val obj = el.jsonObject
                val url = obj["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                val preview = obj["previewUrl"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: url
                val id = obj["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: url
                SavedGifEntry(
                    id = id,
                    url = url,
                    previewUrl = preview,
                    width = obj["width"]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 } ?: DEFAULT_SAVED_GIF_DIM,
                    height = obj["height"]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 } ?: DEFAULT_SAVED_GIF_DIM,
                    title = obj["title"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    source = obj["source"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "KLIPY",
                    isSticker = obj["isSticker"]?.jsonPrimitive?.booleanOrNull == true,
                )
            }
        }.getOrDefault(emptyList())
    }

    companion object {
        const val CURRENT_RULES_VERSION = 1
        private const val MAX_RECENT_GIFS = 40
        private const val MAX_FAVORITE_GIFS = 80
        private const val DEFAULT_SAVED_GIF_DIM = 220
    }
}

package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.comments.model.DantotsuUser
import kotlinx.serialization.json.Json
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

    fun loadRecentGifs(): List<SavedGifEntry> {
        val raw = recentGifsJson().get()
        if (raw.isBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<SavedGifEntry>>(raw) }.getOrDefault(emptyList())
    }

    fun recordRecentGif(entry: SavedGifEntry): List<SavedGifEntry> {
        val updated = (listOf(entry) + loadRecentGifs().filterNot { it.url == entry.url })
            .take(MAX_RECENT_GIFS)
        recentGifsJson().set(json.encodeToString(updated))
        return updated
    }

    fun loadFavoriteGifs(): List<SavedGifEntry> {
        val raw = favoriteGifsJson().get()
        if (raw.isBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<SavedGifEntry>>(raw) }.getOrDefault(emptyList())
    }

    fun toggleFavoriteGif(entry: SavedGifEntry): List<SavedGifEntry> {
        val current = loadFavoriteGifs()
        val updated = if (current.any { it.url == entry.url }) {
            current.filterNot { it.url == entry.url }
        } else {
            (listOf(entry) + current).take(MAX_FAVORITE_GIFS)
        }
        favoriteGifsJson().set(json.encodeToString(updated))
        return updated
    }

    companion object {
        const val CURRENT_RULES_VERSION = 1
        private const val MAX_RECENT_GIFS = 40
        private const val MAX_FAVORITE_GIFS = 80
    }
}

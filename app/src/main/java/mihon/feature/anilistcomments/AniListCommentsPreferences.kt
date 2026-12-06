package mihon.feature.anilistcomments

import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.preference.getEnum

class AniListCommentsPreferences(
    private val preferenceStore: PreferenceStore,
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun blurStrongProfanity() = preferenceStore.getBoolean(
        "anilist_comments_blur_profanity",
        true,
    )

    fun defaultSortMode() = preferenceStore.getEnum(
        "anilist_comments_default_sort",
        CommentSortMode.NEWEST,
    )

    fun dislikedCommentIds() = preferenceStore.getStringSet(
        "anilist_comments_disliked_ids",
        emptySet(),
    )

    fun hiddenCommentIds() = preferenceStore.getStringSet(
        "anilist_comments_hidden_ids",
        emptySet(),
    )

    fun readDislikedIdSet(): ImmutableSet<Int> =
        dislikedCommentIds().get().mapNotNull { it.toIntOrNull() }.toImmutableSet()

    fun readHiddenIdSet(): ImmutableSet<Int> =
        hiddenCommentIds().get().mapNotNull { it.toIntOrNull() }.toImmutableSet()

    private fun mediaOverridesPref() = preferenceStore.getString(
        "anilist_comments_media_overrides_v1",
        "{}",
    )

    fun getMediaOverride(animeId: Long): SavedMediaOverride? {
        val map = readOverrides()
        return map[animeId.toString()]
    }

    fun setMediaOverride(animeId: Long, media: AniListMatchedMedia) {
        val map = readOverrides().toMutableMap()
        map[animeId.toString()] = SavedMediaOverride(
            mediaId = media.mediaId,
            titleUserPreferred = media.titleUserPreferred,
            titleEnglish = media.titleEnglish,
            titleRomaji = media.titleRomaji,
            coverUrl = media.coverUrl,
            episodes = media.episodes,
        )
        mediaOverridesPref().set(json.encodeToString(map))
    }

    fun toggleDislike(commentId: Int): Boolean {
        val key = commentId.toString()
        val current = dislikedCommentIds().get().toMutableSet()
        val nowDisliked = if (key in current) {
            current.remove(key)
            false
        } else {
            current.add(key)
            true
        }
        dislikedCommentIds().set(current)
        return nowDisliked
    }

    fun clearDislike(commentId: Int) {
        val key = commentId.toString()
        val current = dislikedCommentIds().get()
        if (key in current) {
            dislikedCommentIds().set(current - key)
        }
    }

    fun hideComment(commentId: Int) {
        val key = commentId.toString()
        val current = hiddenCommentIds().get()
        if (key !in current) {
            hiddenCommentIds().set(current + key)
        }
    }

    private fun readOverrides(): Map<String, SavedMediaOverride> {
        val raw = mediaOverridesPref().get()
        if (raw.isBlank() || raw == "{}") return emptyMap()
        return runCatching {
            json.decodeFromString<Map<String, SavedMediaOverride>>(raw)
        }.getOrDefault(emptyMap())
    }

    @Serializable
    data class SavedMediaOverride(
        val mediaId: Int,
        val titleUserPreferred: String,
        val titleEnglish: String? = null,
        val titleRomaji: String? = null,
        val coverUrl: String? = null,
        val episodes: Int? = null,
    ) {
        fun toMatchedMedia(): AniListMatchedMedia = AniListMatchedMedia(
            mediaId = mediaId,
            titleUserPreferred = titleUserPreferred,
            titleEnglish = titleEnglish,
            titleRomaji = titleRomaji,
            coverUrl = coverUrl,
            episodes = episodes,
        )
    }
}

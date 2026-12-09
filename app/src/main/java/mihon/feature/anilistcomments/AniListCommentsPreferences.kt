package mihon.feature.anilistcomments

import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.preference.getEnum

class AniListCommentsPreferences(
    private val preferenceStore: PreferenceStore,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val cacheLock = Any()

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

    fun getPinnedMedia(animeId: Long): AniListMatchedMedia? = synchronized(cacheLock) {
        val raw = jsonMapPref(KEY_PINNED_MEDIA).get()
        if (raw.isBlank() || raw == "{}") return@synchronized null
        val map = runCatching {
            json.decodeFromString<Map<String, SavedPinnedMedia>>(raw)
        }.getOrDefault(emptyMap())
        map[animeId.toString()]?.toMatchedMedia()
    }

    fun savePinnedMedia(animeId: Long, media: AniListMatchedMedia) {
        synchronized(cacheLock) {
            val raw = jsonMapPref(KEY_PINNED_MEDIA).get()
            val map = if (raw.isBlank() || raw == "{}") {
                mutableMapOf()
            } else {
                runCatching {
                    json.decodeFromString<Map<String, SavedPinnedMedia>>(raw).toMutableMap()
                }.getOrDefault(mutableMapOf())
            }
            if (map.size >= MAX_PINNED_MEDIA_ENTRIES && animeId.toString() !in map) {
                map.keys.firstOrNull()?.let { map.remove(it) }
            }
            map[animeId.toString()] = SavedPinnedMedia.fromMatchedMedia(media)
            jsonMapPref(KEY_PINNED_MEDIA).set(json.encodeToString(map))
        }
    }

    fun getCanonicalThreadId(mediaId: Int): Int? = synchronized(cacheLock) {
        val raw = jsonMapPref(KEY_CANONICAL_THREADS).get()
        if (raw.isBlank() || raw == "{}") return@synchronized null
        val map = runCatching {
            json.decodeFromString<Map<String, Int>>(raw)
        }.getOrDefault(emptyMap())
        map[mediaId.toString()]
    }

    fun saveCanonicalThreadId(mediaId: Int, threadId: Int) {
        synchronized(cacheLock) {
            val raw = jsonMapPref(KEY_CANONICAL_THREADS).get()
            val map = if (raw.isBlank() || raw == "{}") {
                mutableMapOf()
            } else {
                runCatching {
                    json.decodeFromString<Map<String, Int>>(raw).toMutableMap()
                }.getOrDefault(mutableMapOf())
            }
            map[mediaId.toString()] = threadId
            jsonMapPref(KEY_CANONICAL_THREADS).set(json.encodeToString(map))
        }
    }

    fun clearCanonicalThreadId(mediaId: Int) {
        synchronized(cacheLock) {
            val raw = jsonMapPref(KEY_CANONICAL_THREADS).get()
            if (raw.isBlank() || raw == "{}") return@synchronized
            val map = runCatching {
                json.decodeFromString<Map<String, Int>>(raw).toMutableMap()
            }.getOrDefault(mutableMapOf())
            if (map.remove(mediaId.toString()) != null) {
                jsonMapPref(KEY_CANONICAL_THREADS).set(json.encodeToString(map))
            }
        }
    }

    fun getThreadSnapshot(threadId: Int): CachedThreadSnapshot? = synchronized(cacheLock) {
        val raw = jsonMapPref(KEY_THREAD_SNAPSHOTS).get()
        if (raw.isBlank() || raw == "{}") return@synchronized null
        val map = runCatching {
            json.decodeFromString<Map<String, CachedThreadSnapshot>>(raw)
        }.getOrDefault(emptyMap())
        map[threadId.toString()]
    }

    fun saveThreadSnapshot(
        thread: AniListForumThread,
        comments: List<AniListThreadComment>,
        totalCount: Int,
    ) {
        synchronized(cacheLock) {
            val raw = jsonMapPref(KEY_THREAD_SNAPSHOTS).get()
            val map = if (raw.isBlank() || raw == "{}") {
                mutableMapOf()
            } else {
                runCatching {
                    json.decodeFromString<Map<String, CachedThreadSnapshot>>(raw).toMutableMap()
                }.getOrDefault(mutableMapOf())
            }
            val boundedComments = comments.take(MAX_CACHED_COMMENTS_PER_THREAD)
                .map(CachedCommentEntry::fromModel)
            map[thread.id.toString()] = CachedThreadSnapshot(
                thread = CachedThreadMetadata.fromModel(thread),
                comments = boundedComments,
                totalCount = totalCount,
                cachedAtEpochMs = System.currentTimeMillis(),
            )
            if (map.size > MAX_CACHED_THREAD_SNAPSHOTS) {
                val keysToDrop = map.entries
                    .sortedBy { it.value.cachedAtEpochMs }
                    .take(map.size - MAX_CACHED_THREAD_SNAPSHOTS)
                    .map { it.key }
                keysToDrop.forEach { map.remove(it) }
            }
            jsonMapPref(KEY_THREAD_SNAPSHOTS).set(json.encodeToString(map))
        }
    }

    fun getComposerDraft(animeId: Long): String = synchronized(cacheLock) {
        val raw = jsonMapPref(KEY_COMPOSER_DRAFTS).get()
        if (raw.isBlank() || raw == "{}") return@synchronized ""
        val map = runCatching {
            json.decodeFromString<Map<String, String>>(raw)
        }.getOrDefault(emptyMap())
        map[animeId.toString()].orEmpty()
    }

    fun setComposerDraft(animeId: Long, draft: String) {
        synchronized(cacheLock) {
            val raw = jsonMapPref(KEY_COMPOSER_DRAFTS).get()
            val map = if (raw.isBlank() || raw == "{}") {
                mutableMapOf()
            } else {
                runCatching {
                    json.decodeFromString<Map<String, String>>(raw).toMutableMap()
                }.getOrDefault(mutableMapOf())
            }
            if (draft.isBlank()) {
                map.remove(animeId.toString())
            } else {
                if (map.size >= MAX_COMPOSER_DRAFTS && animeId.toString() !in map) {
                    map.keys.firstOrNull()?.let { map.remove(it) }
                }
                map[animeId.toString()] = draft
            }
            jsonMapPref(KEY_COMPOSER_DRAFTS).set(json.encodeToString(map))
        }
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

    fun getThreadCreationTimestamps(userId: Int): List<Long> = synchronized(cacheLock) {
        val raw = jsonMapPref(KEY_THREAD_CREATIONS).get()
        if (raw.isBlank() || raw == "{}") return@synchronized emptyList()
        val map = runCatching {
            json.decodeFromString<Map<String, List<Long>>>(raw)
        }.getOrDefault(emptyMap())
        map[userId.toString()].orEmpty()
    }

    fun recordThreadCreation(userId: Int, timestampMs: Long) {
        synchronized(cacheLock) {
            val raw = jsonMapPref(KEY_THREAD_CREATIONS).get()
            val map = if (raw.isBlank() || raw == "{}") {
                mutableMapOf()
            } else {
                runCatching {
                    json.decodeFromString<Map<String, List<Long>>>(raw).toMutableMap()
                }.getOrDefault(mutableMapOf())
            }
            val key = userId.toString()
            val pruned = ThreadCreationRateLimiter.prune(map[key].orEmpty(), timestampMs) + timestampMs
            map[key] = pruned.takeLast(MAX_THREAD_CREATION_HISTORY)
            jsonMapPref(KEY_THREAD_CREATIONS).set(json.encodeToString(map))
        }
    }

    private fun jsonMapPref(key: String) = preferenceStore.getString(key, "{}")

    companion object {
        private const val KEY_PINNED_MEDIA = "anilist_comments_pinned_media_v2"
        private const val KEY_CANONICAL_THREADS = "anilist_comments_canonical_threads_v1"
        private const val KEY_THREAD_SNAPSHOTS = "anilist_comments_thread_snapshots_v1"
        private const val KEY_COMPOSER_DRAFTS = "anilist_comments_drafts_v1"
        private const val KEY_THREAD_CREATIONS = "anilist_comments_thread_creations_v1"
        private const val MAX_CACHED_THREAD_SNAPSHOTS = 25
        private const val MAX_CACHED_COMMENTS_PER_THREAD = 60
        private const val MAX_PINNED_MEDIA_ENTRIES = 120
        private const val MAX_COMPOSER_DRAFTS = 40
        private const val MAX_THREAD_CREATION_HISTORY = 12
    }
}

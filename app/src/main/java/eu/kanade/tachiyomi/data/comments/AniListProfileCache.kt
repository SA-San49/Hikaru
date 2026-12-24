package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.comments.model.CommentItem
import eu.kanade.tachiyomi.data.comments.model.CommentThreadUi
import eu.kanade.tachiyomi.data.comments.model.CommentumIdentity
import eu.kanade.tachiyomi.data.comments.model.CommentumProvider
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import java.util.concurrent.ConcurrentHashMap

data class LiveAniListProfile(
    val userId: String,
    val name: String,
    val avatarUrl: String?,
    val fetchedAtMs: Long = System.currentTimeMillis(),
)

/**
 * Resolves and caches live AniList usernames and avatars (in-memory, 10-minute TTL) so that
 * whenever a user changes their AniList avatar or display name, both the comment composer AND
 * every old/new comment & reply reflect the current profile automatically.
 */
object AniListProfileCache {

    private const val PROFILE_TTL_MS = 10L * 60L * 1000L
    private const val VIEWER_TTL_MS = 60L * 1000L
    private const val BATCH_CHUNK_SIZE = 25

    private val profiles = ConcurrentHashMap<String, LiveAniListProfile>()
    @Volatile
    private var rateLimitSkipUntilMs: Long = 0L

    fun putViewer(profile: LiveAniListProfile) {
        if (profile.userId.isBlank()) return
        profiles[profile.userId] = profile.copy(fetchedAtMs = System.currentTimeMillis())
    }

    fun putAll(items: Collection<LiveAniListProfile>) {
        val now = System.currentTimeMillis()
        items.forEach { p ->
            if (p.userId.isNotBlank()) {
                profiles[p.userId] = p.copy(fetchedAtMs = now)
            }
        }
    }

    fun getFreshViewer(userId: String): LiveAniListProfile? {
        if (userId.isBlank()) return null
        val entry = profiles[userId] ?: return null
        return entry.takeIf { System.currentTimeMillis() - it.fetchedAtMs < VIEWER_TTL_MS }
    }

    fun noteRateLimited(retryAfterSeconds: Long?) {
        val waitMs = ((retryAfterSeconds ?: 30L).coerceIn(5L, 120L)) * 1000L
        rateLimitSkipUntilMs = System.currentTimeMillis() + waitMs
    }

    suspend fun resolveAndApply(
        comments: List<CommentItem>,
        viewerIdentity: CommentumIdentity?,
        fetchBatch: suspend (List<String>) -> List<LiveAniListProfile>,
    ): List<CommentItem> {
        if (comments.isEmpty()) return comments
        val now = System.currentTimeMillis()
        val missingIds = LinkedHashSet<String>()
        collectAniListUserIds(comments, missingIds)
        viewerIdentity
            ?.takeIf { it.provider == CommentumProvider.ANILIST && it.userId.isNotBlank() && !it.avatarUrl.isNullOrBlank() }
            ?.let { id ->
                missingIds.remove(id.userId)
                // Always keep the verified signed-in viewer fresh in the cache.
                profiles[id.userId] = LiveAniListProfile(
                    userId = id.userId,
                    name = id.username,
                    avatarUrl = id.avatarUrl,
                    fetchedAtMs = now,
                )
            }

        val toFetch = missingIds.filter { uid ->
            val cached = profiles[uid]
            cached == null || (now - cached.fetchedAtMs) >= PROFILE_TTL_MS
        }
        if (toFetch.isNotEmpty() && now >= rateLimitSkipUntilMs) {
            toFetch.chunked(BATCH_CHUNK_SIZE).forEach { chunk ->
                if (System.currentTimeMillis() < rateLimitSkipUntilMs) return@forEach
                val fetched = runCatching { fetchBatch(chunk) }.getOrNull().orEmpty()
                if (fetched.isNotEmpty()) {
                    putAll(fetched)
                }
            }
        }
        return comments.map { applyToComment(it, viewerIdentity) }
    }

    fun applyToThreads(
        threads: ImmutableList<CommentThreadUi>,
        viewerIdentity: CommentumIdentity?,
    ): ImmutableList<CommentThreadUi> {
        if (threads.isEmpty()) return threads
        return threads.map { thread ->
            val updatedParent = applyToComment(thread.parent, viewerIdentity)
            val updatedReplies = thread.replies.map { applyToComment(it, viewerIdentity) }.toImmutableList()
            if (updatedParent === thread.parent && updatedReplies == thread.replies) {
                thread
            } else {
                thread.copy(parent = updatedParent, replies = updatedReplies)
            }
        }.toImmutableList()
    }

    fun applyToComment(
        item: CommentItem,
        viewerIdentity: CommentumIdentity?,
    ): CommentItem {
        val isAniList = item.clientType.equals(CommentumProvider.ANILIST.apiValue, ignoreCase = true)
        val liveViewer = viewerIdentity?.takeIf {
            isAniList &&
                it.provider == CommentumProvider.ANILIST &&
                it.userId.isNotBlank() &&
                it.userId == item.userId
        }
        val cached = if (isAniList && item.userId.isNotBlank()) profiles[item.userId] else null

        val freshName = liveViewer?.username?.takeIf { it.isNotBlank() }
            ?: cached?.name?.takeIf { it.isNotBlank() }
            ?: item.username
        val freshAvatar = liveViewer?.avatarUrl?.takeIf { it.isNotBlank() }
            ?: cached?.avatarUrl?.takeIf { it.isNotBlank() }
            ?: item.profilePictureUrl

        val updatedReplies = if (item.replies.isEmpty()) {
            item.replies
        } else {
            item.replies.map { applyToComment(it, viewerIdentity) }
        }
        return if (
            freshName == item.username &&
            freshAvatar == item.profilePictureUrl &&
            updatedReplies == item.replies
        ) {
            item
        } else {
            item.copy(
                username = freshName,
                profilePictureUrl = freshAvatar,
                replies = updatedReplies,
            )
        }
    }

    private fun collectAniListUserIds(items: List<CommentItem>, out: MutableSet<String>) {
        for (item in items) {
            if (
                item.clientType.equals(CommentumProvider.ANILIST.apiValue, ignoreCase = true) &&
                item.userId.isNotBlank() &&
                item.userId.all(Char::isDigit)
            ) {
                out.add(item.userId)
            }
            if (item.replies.isNotEmpty()) {
                collectAniListUserIds(item.replies, out)
            }
        }
    }
}

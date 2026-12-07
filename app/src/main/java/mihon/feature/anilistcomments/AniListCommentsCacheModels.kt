package mihon.feature.anilistcomments

import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.serialization.Serializable

@Serializable
data class SavedPinnedMedia(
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

    companion object {
        fun fromMatchedMedia(media: AniListMatchedMedia): SavedPinnedMedia = SavedPinnedMedia(
            mediaId = media.mediaId,
            titleUserPreferred = media.titleUserPreferred,
            titleEnglish = media.titleEnglish,
            titleRomaji = media.titleRomaji,
            coverUrl = media.coverUrl,
            episodes = media.episodes,
        )
    }
}

@Serializable
data class CachedCommentAuthor(
    val id: Int,
    val name: String,
    val avatarUrl: String? = null,
) {
    fun toModel(): AniListCommentAuthor = AniListCommentAuthor(
        id = id,
        name = name,
        avatarUrl = avatarUrl,
    )

    companion object {
        fun fromModel(author: AniListCommentAuthor): CachedCommentAuthor = CachedCommentAuthor(
            id = author.id,
            name = author.name,
            avatarUrl = author.avatarUrl,
        )
    }
}

@Serializable
data class CachedCommentMeta(
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val siteUrl: String? = null,
)

@Serializable
data class CachedCommentEntry(
    val id: Int,
    val threadId: Int,
    val rawBody: String,
    val likeCount: Int,
    val isLiked: Boolean,
    val meta: CachedCommentMeta,
    val author: CachedCommentAuthor,
    val childComments: List<CachedCommentEntry> = emptyList(),
) {
    fun toModel(dislikedIds: Set<Int>): AniListThreadComment {
        val (episodeTag, displayBody) = CommentContentParser.extractEpisodeTagAndBody(rawBody)
        val isDisliked = !isLiked && id in dislikedIds
        return AniListThreadComment(
            id = id,
            threadId = threadId,
            rawBody = rawBody,
            displayBody = displayBody,
            episodeTag = episodeTag,
            votes = AniListCommentVotes(
                likeCount = likeCount,
                isLiked = isLiked,
                isDisliked = isDisliked,
                dislikeCount = if (isDisliked) 1 else 0,
            ),
            meta = AniListCommentMeta(
                createdAt = meta.createdAt,
                updatedAt = meta.updatedAt,
                siteUrl = meta.siteUrl,
            ),
            author = author.toModel(),
            childComments = childComments.map { it.toModel(dislikedIds) }.toImmutableList(),
        )
    }

    companion object {
        fun fromModel(comment: AniListThreadComment): CachedCommentEntry = CachedCommentEntry(
            id = comment.id,
            threadId = comment.threadId,
            rawBody = comment.rawBody,
            likeCount = comment.votes.likeCount,
            isLiked = comment.votes.isLiked,
            meta = CachedCommentMeta(
                createdAt = comment.meta.createdAt,
                updatedAt = comment.meta.updatedAt,
                siteUrl = comment.meta.siteUrl,
            ),
            author = CachedCommentAuthor.fromModel(comment.author),
            childComments = comment.childComments.map(::fromModel),
        )
    }
}

@Serializable
data class CachedThreadStats(
    val replyCount: Int = 0,
    val viewCount: Int = 0,
    val likeCount: Int = 0,
    val isLiked: Boolean = false,
    val isLocked: Boolean = false,
    val isSticky: Boolean = false,
) {
    fun toModel(): AniListThreadStats = AniListThreadStats(
        replyCount = replyCount,
        viewCount = viewCount,
        likeCount = likeCount,
        isLiked = isLiked,
        isLocked = isLocked,
        isSticky = isSticky,
    )

    companion object {
        fun fromModel(stats: AniListThreadStats): CachedThreadStats = CachedThreadStats(
            replyCount = stats.replyCount,
            viewCount = stats.viewCount,
            likeCount = stats.likeCount,
            isLiked = stats.isLiked,
            isLocked = stats.isLocked,
            isSticky = stats.isSticky,
        )
    }
}

@Serializable
data class CachedThreadMetadata(
    val id: Int,
    val title: String,
    val body: String? = null,
    val stats: CachedThreadStats,
    val createdAt: Long = 0L,
    val repliedAt: Long? = null,
    val siteUrl: String? = null,
    val author: CachedCommentAuthor,
    val mediaCategoryIds: List<Int> = emptyList(),
) {
    fun toModel(): AniListForumThread = AniListForumThread(
        id = id,
        title = title,
        body = body,
        stats = stats.toModel(),
        createdAt = createdAt,
        repliedAt = repliedAt,
        siteUrl = siteUrl,
        author = author.toModel(),
        mediaCategoryIds = mediaCategoryIds.toImmutableList(),
    )

    companion object {
        fun fromModel(thread: AniListForumThread): CachedThreadMetadata = CachedThreadMetadata(
            id = thread.id,
            title = thread.title,
            body = thread.body,
            stats = CachedThreadStats.fromModel(thread.stats),
            createdAt = thread.createdAt,
            repliedAt = thread.repliedAt,
            siteUrl = thread.siteUrl,
            author = CachedCommentAuthor.fromModel(thread.author),
            mediaCategoryIds = thread.mediaCategoryIds.toList(),
        )
    }
}

@Serializable
data class CachedThreadSnapshot(
    val thread: CachedThreadMetadata,
    val comments: List<CachedCommentEntry>,
    val totalCount: Int,
    val cachedAtEpochMs: Long,
) {
    fun toThread(): AniListForumThread = thread.toModel()

    fun toComments(dislikedIds: Set<Int>): ImmutableList<AniListThreadComment> =
        if (comments.isEmpty()) {
            persistentListOf()
        } else {
            comments.map { it.toModel(dislikedIds) }.toImmutableList()
        }
}

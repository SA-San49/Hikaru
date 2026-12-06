package mihon.feature.anilistcomments

import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList

internal object CommentTreeOps {
    fun updateById(
        list: ImmutableList<AniListThreadComment>,
        targetId: Int,
        transform: (AniListThreadComment) -> AniListThreadComment,
    ): ImmutableList<AniListThreadComment> = list.map { item ->
        val updatedChildren = if (item.childComments.isNotEmpty()) {
            updateById(item.childComments, targetId, transform)
        } else {
            item.childComments
        }
        val base = if (updatedChildren !== item.childComments) {
            item.copy(childComments = updatedChildren)
        } else {
            item
        }
        if (base.id == targetId) transform(base) else base
    }.toImmutableList()

    fun appendReply(
        list: ImmutableList<AniListThreadComment>,
        parentId: Int,
        reply: AniListThreadComment,
    ): ImmutableList<AniListThreadComment> = list.map { item ->
        when {
            item.id == parentId -> item.copy(childComments = (item.childComments + reply).toImmutableList())
            item.childComments.isNotEmpty() -> item.copy(childComments = appendReply(item.childComments, parentId, reply))
            else -> item
        }
    }.toImmutableList()

    fun removeById(
        list: ImmutableList<AniListThreadComment>,
        targetId: Int,
    ): ImmutableList<AniListThreadComment> = list
        .filterNot { it.id == targetId }
        .map { item ->
            if (item.childComments.isNotEmpty()) {
                item.copy(childComments = removeById(item.childComments, targetId))
            } else {
                item
            }
        }
        .toImmutableList()

    fun findById(
        list: List<AniListThreadComment>,
        targetId: Int,
    ): AniListThreadComment? {
        for (item in list) {
            if (item.id == targetId) return item
            findById(item.childComments, targetId)?.let { return it }
        }
        return null
    }
}

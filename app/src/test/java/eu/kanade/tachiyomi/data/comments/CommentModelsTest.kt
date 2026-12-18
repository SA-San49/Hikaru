package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.comments.model.CommentFilterState
import eu.kanade.tachiyomi.data.comments.model.CommentItem
import eu.kanade.tachiyomi.data.comments.model.CommentSort
import eu.kanade.tachiyomi.data.comments.model.CommentumIdentity
import eu.kanade.tachiyomi.data.comments.model.CommentumProvider
import eu.kanade.tachiyomi.data.comments.model.CommentumRole
import kotlinx.collections.immutable.persistentListOf
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import mihon.feature.announcements.staffRoleBadgeLabel
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CommentModelsTest {

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        coerceInputValues = true
        isLenient = true
    }

    @Test
    fun `parses Commentum v2 media page with nested replies roles and provider-qualified votes`() {
        val payload = """
            {
              "media": { "mediaId": "16498", "mediaTitle": "Attack on Titan" },
              "comments": [
                {
                  "id": 48210,
                  "client_type": "anilist",
                  "user_id": "7681631",
                  "media_id": "16498",
                  "parent_id": null,
                  "content": "Peak episode",
                  "created_at": "2026-07-04T16:21:42.000Z",
                  "deleted": false,
                  "pinned": true,
                  "locked": false,
                  "edited": true,
                  "upvotes": 5,
                  "downvotes": 1,
                  "vote_score": 4,
                  "username": "OwnerUser",
                  "user_avatar": "https://cdn.example/a.png",
                  "user_role": "owner",
                  "tags": ["12"],
                  "user_votes": {
                    "anilist:7681631": "upvote",
                    "mal:7681631": "downvote"
                  },
                  "replies": [
                    {
                      "id": 48211,
                      "client_type": "mal",
                      "user_id": "7681631",
                      "media_id": "16498",
                      "parent_id": 48210,
                      "content": "Agreed!",
                      "created_at": "2026-07-04T16:25:00.000Z",
                      "username": "MalUser",
                      "user_role": "super_admin",
                      "upvotes": 2,
                      "downvotes": 0,
                      "vote_score": 2,
                      "replies": []
                    }
                  ]
                }
              ],
              "stats": { "commentCount": 2 },
              "pagination": { "page": 1, "limit": 20, "total": 1, "totalPages": 1 }
            }
        """.trimIndent()

        val anilistIdentity = CommentumIdentity(
            provider = CommentumProvider.ANILIST,
            userId = "7681631",
            username = "OwnerUser",
            role = CommentumRole.OWNER,
        )
        val malIdentity = CommentumIdentity(
            provider = CommentumProvider.MAL,
            userId = "7681631",
            username = "MalUser",
            role = CommentumRole.SUPER_ADMIN,
        )

        val pageAsAl = CommentumApiParser.parseMediaPage(payload, json, anilistIdentity)
        val parent = pageAsAl.comments.single()
        assertEquals(48210L, parent.commentId)
        assertEquals(CommentumRole.OWNER, parent.userRole)
        assertTrue(parent.pinned)
        assertTrue(parent.edited)
        assertEquals(12, parent.tag)
        assertEquals(CommentItem.VOTE_UP, parent.userVoteType)
        assertTrue(parent.isAuthoredBy(anilistIdentity))
        // Same numeric ID on MAL MUST NOT match AniList author!
        assertFalse(parent.isAuthoredBy(malIdentity))

        val reply = parent.replies.single()
        assertEquals(CommentumRole.SUPER_ADMIN, reply.userRole)
        assertFalse(reply.isAuthoredBy(anilistIdentity))
        assertTrue(reply.isAuthoredBy(malIdentity))

        val pageAsMal = CommentumApiParser.parseMediaPage(payload, json, malIdentity)
        assertEquals(CommentItem.VOTE_DOWN, pageAsMal.comments.single().userVoteType)
    }

    @Test
    fun `legacy bare user_votes key only applies when provider matches comment client_type`() {
        val votes = mapOf("42" to "upvote")
        val alUser = CommentumIdentity(CommentumProvider.ANILIST, "42", "al")
        val malUser = CommentumIdentity(CommentumProvider.MAL, "42", "mal")

        assertEquals(CommentItem.VOTE_UP, CommentItem.resolveUserVote(votes, "anilist", alUser))
        assertEquals(CommentItem.VOTE_NONE, CommentItem.resolveUserVote(votes, "anilist", malUser))
    }

    @Test
    fun `CommentThreadMutations flattens nested replies and handles pin lock and remove`() {
        val grandChild = CommentItem(commentId = 3L, parentCommentId = 2L, content = "Level 2")
        val child = CommentItem(commentId = 2L, parentCommentId = 1L, content = "Level 1", replies = listOf(grandChild))
        val parent = CommentItem(commentId = 1L, content = "Root", replies = listOf(child))

        val ui = CommentThreadMutations.toThreadUi(parent)
        assertEquals(2, ui.replies.size)
        assertEquals(listOf(2L, 3L), ui.replies.map { it.commentId })

        val pinned = CommentThreadMutations.updatePinned(persistentListOf(ui), 1L, pinned = true)
        assertTrue(pinned.single().comment.pinned)

        val locked = CommentThreadMutations.updateLocked(pinned, 1L, locked = true)
        assertTrue(locked.single().comment.locked)

        val afterDelete = CommentThreadMutations.removeComment(locked, 2L)
        assertEquals(listOf(3L), afterDelete.single().replies.map { it.commentId })
    }

    @Test
    fun `CommentFilterState defaults cleanly`() {
        val filter = CommentFilterState()
        assertTrue(filter.isDefault)
        assertEquals(CommentSort.NEWEST, filter.sort)
    }

    @Test
    fun `parses app announcement staff role metadata and falls back to STAFF badge`() {
        val ownerPayload = """
            {
              "announcements": [
                {
                  "id": 77,
                  "app_id": "hikaru",
                  "title": "Hikaru Update",
                  "short_description": "Release notes",
                  "author_name": "San49",
                  "author_id": "anilist:101",
                  "author_role": "app_owner"
                },
                {
                  "id": 78,
                  "app_id": "hikaru",
                  "title": "Maintenance Notice",
                  "short_description": "Scheduled maintenance",
                  "author_name": "Team"
                }
              ]
            }
        """.trimIndent()

        val list = CommentumApiParser.parseAnnouncements(ownerPayload, json)
        assertEquals(2, list.size)
        assertEquals(CommentumRole.APP_OWNER, list[0].authorRole)
        assertEquals("anilist:101", list[0].authorId)
        assertEquals("APP OWNER", staffRoleBadgeLabel(list[0].authorRole))

        assertNull(list[1].authorRole)
        assertEquals("STAFF", staffRoleBadgeLabel(list[1].authorRole))
        assertEquals("MODERATOR", staffRoleBadgeLabel(CommentumRole.MODERATOR))
        assertEquals("SUPER ADMIN", staffRoleBadgeLabel(CommentumRole.SUPER_ADMIN))
        assertEquals("OWNER", staffRoleBadgeLabel(CommentumRole.OWNER))
        assertEquals("ADMIN", staffRoleBadgeLabel(CommentumRole.ADMIN))
    }
}

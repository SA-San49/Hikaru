package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.comments.model.CommentItem
import eu.kanade.tachiyomi.data.comments.model.CommentReportReason
import eu.kanade.tachiyomi.data.comments.model.CommentSort
import eu.kanade.tachiyomi.data.comments.model.CommentumIdentity
import eu.kanade.tachiyomi.data.comments.model.CommentumProvider
import eu.kanade.tachiyomi.data.comments.model.CommentumRole
import eu.kanade.tachiyomi.data.comments.model.ResolvedCommentMedia
import eu.kanade.tachiyomi.network.NetworkHelper
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CommentumApiTest {

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        coerceInputValues = true
        isLenient = true
    }

    private val testSession = CommentumOAuthSession(
        provider = CommentumProvider.ANILIST,
        accessToken = "oauth-test-token",
        trackerUsername = "Tester",
        fingerprint = "anilist:Tester:abc",
    )

    private val testIdentity = CommentumIdentity(
        provider = CommentumProvider.ANILIST,
        userId = "1001",
        username = "Tester",
        role = CommentumRole.OWNER,
        sessionFingerprint = "anilist:Tester:abc",
    )

    @Test
    fun `getMediaComments hits GET media without auth token and parses pagination`() = runTest {
        var capturedUrl = ""
        val api = createApi { req ->
            capturedUrl = req.url.toString()
            jsonResponse(
                req,
                200,
                """{"comments":[{"id":9,"content":"Hello","username":"Alice","client_type":"anilist","user_id":"5"}],"pagination":{"page":1,"limit":20,"total":1,"totalPages":1},"stats":{"commentCount":1}}""",
            )
        }

        val page = api.getMediaComments(mediaId = 21L, clientType = "anilist", page = 1, sort = CommentSort.TOP)
        assertTrue(capturedUrl.startsWith("${CommentumApi.DEFAULT_BASE_URL}/media?"))
        assertTrue(capturedUrl.contains("media_id=21"))
        assertTrue(capturedUrl.contains("sort=top"))
        assertEquals(1, page.comments.size)
        assertEquals("Hello", page.comments.single().content)
    }

    @Test
    fun `createComment sends action create and media_info to POST comments`() = runTest {
        var capturedBody = ""
        val api = createApi { req ->
            capturedBody = readBody(req)
            jsonResponse(
                req,
                201,
                """{"success":true,"comment":{"id":55,"client_type":"anilist","user_id":"1001","media_id":"21","content":"Great ep!","username":"Tester","tags":["4"]}}""",
            )
        }

        val created = api.createComment(
            session = testSession,
            identity = testIdentity,
            media = ResolvedCommentMedia(mediaId = 21L, title = "One Piece"),
            content = "Great ep!",
            episodeTag = 4,
        )
        assertEquals(55L, created.commentId)
        assertEquals(4, created.tag)
        assertTrue(capturedBody.contains("\"action\":\"create\""))
        assertTrue(capturedBody.contains("\"client_type\":\"anilist\""))
        assertTrue(capturedBody.contains("\"media_id\":\"21\""))
    }

    @Test
    fun `voteComment parses updated counts and vote state`() = runTest {
        val api = createApi { req ->
            jsonResponse(req, 200, """{"success":true,"voteScore":3,"upvotes":4,"downvotes":1,"userVote":"upvote"}""")
        }

        val result = api.voteComment(testSession, 55L, CommentItem.VOTE_UP)
        assertEquals(3, result.voteScore)
        assertEquals(4, result.upvotes)
        assertEquals(1, result.downvotes)
        assertEquals(CommentItem.VOTE_UP, result.userVoteType)
    }

    @Test
    fun `401 throws CommentumUnauthorizedException and 403 throws CommentumForbiddenException`() = runTest {
        val api401 = createApi { req -> jsonResponse(req, 401, """{"error":"Invalid OAuth token"}""") }
        val err401 = runCatching { api401.getRole(testSession) }.exceptionOrNull()
        assertTrue(err401 is CommentumUnauthorizedException)
        assertEquals("Invalid OAuth token", err401?.message)

        val api403 = createApi { req -> jsonResponse(req, 403, """{"error":"Cannot moderate owner"}""") }
        val err403 = runCatching { api403.banUser(testSession, "7681631", "anilist", "test") }.exceptionOrNull()
        assertTrue(err403 is CommentumForbiddenException)
        assertEquals("Cannot moderate owner", err403?.message)
    }

    @Test
    fun `429 rate limit throws CommentumRateLimitException and short-circuits follow-up`() = runTest {
        var calls = 0
        val api = createApi { req ->
            calls++
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(429)
                .message("Too Many Requests")
                .header("Retry-After", "10")
                .body("""{"error":"Rate limit exceeded"}""".toResponseBody("application/json".toMediaType()))
                .build()
        }

        val first = runCatching { api.getRole(testSession) }.exceptionOrNull()
        val second = runCatching { api.getRole(testSession) }.exceptionOrNull()
        assertTrue(first is CommentumRateLimitException)
        assertTrue(second is CommentumRateLimitException)
        assertEquals(1, calls)
    }

    @Test
    fun `reports queue and resolve send expected actions`() = runTest {
        val payloads = mutableListOf<String>()
        val api = createApi { req ->
            payloads.add(readBody(req))
            if (payloads.size == 1) {
                jsonResponse(
                    req,
                    200,
                    """{"reports":[{"commentId":77,"content":"Spam link","author":{"id":"9","username":"Spammer","client_type":"anilist"},"media":{"id":"21","title":"One Piece"},"totalReports":2,"reportStatus":"pending","reports":[{"reporter_id":"10","reporter_username":"Mod","reason":"spam","status":"pending","created_at":"2026-01-01T00:00:00Z"}]}],"total":1}""",
                )
            } else {
                jsonResponse(req, 200, """{"success":true}""")
            }
        }

        val queue = api.getReportsQueue(testSession)
        assertEquals(1, queue.size)
        assertEquals(77L, queue.single().commentId)
        assertEquals("Spammer", queue.single().authorUsername)

        api.resolveReport(testSession, 77L, "resolved", deleteComment = true, reviewNotes = "Removed spam")
        assertTrue(payloads[1].contains("\"action\":\"resolve\""))
        assertTrue(payloads[1].contains("\"delete_comment\":true"))
    }

    @Test
    fun `announcements and staff endpoints attach OAuth headers and app_id hikaru`() = runTest {
        val seenHeaders = mutableListOf<Pair<String?, String?>>()
        var lastUrl = ""
        val api = createApi { req ->
            lastUrl = req.url.toString()
            seenHeaders.add(req.header("x-client-type") to req.header("x-access-token"))
            when {
                req.url.encodedPath.endsWith("/announcements/staff") && req.method == "GET" -> {
                    jsonResponse(req, 200, """{"staff":[{"id":1,"username":"owner1","display_name":"Owner","role":"owner","is_active":true}]}""")
                }
                req.url.encodedPath.endsWith("/announcements") && req.method == "GET" -> {
                    jsonResponse(req, 200, """{"announcements":[{"id":10,"app_id":"hikaru","title":"Update","short_description":"v1","status":"published","view_count":42}]}""")
                }
                else -> jsonResponse(req, 200, """{"success":true}""")
            }
        }

        val announcements = api.listAnnouncements(testSession, status = "all")
        assertTrue(lastUrl.contains("app_id=hikaru"))
        assertEquals(1, announcements.size)
        assertEquals("Update", announcements.single().title)

        val staff = api.listStaff(testSession)
        assertEquals(1, staff.size)
        assertEquals(CommentumRole.OWNER, staff.single().role)

        assertTrue(seenHeaders.all { it.first == "anilist" && it.second == "oauth-test-token" })
    }

    @Test
    fun `createReport sends reason and reporter_info`() = runTest {
        var captured = ""
        val api = createApi { req ->
            captured = readBody(req)
            jsonResponse(req, 201, """{"success":true}""")
        }

        api.createReport(testSession, testIdentity, 123L, CommentReportReason.SPOILER, "Spoils ending")
        assertTrue(captured.contains("\"reason\":\"spoiler\""))
        assertTrue(captured.contains("\"notes\":\"Spoils ending\""))
    }

    @Test
    fun `getRole parses all verified role fields`() = runTest {
        val api = createApi { req ->
            jsonResponse(
                req,
                200,
                """{"success":true,"role":"app_owner","user":{"id":"999","username":"AppLead"}}""",
            )
        }

        val identity = api.getRole(testSession)
        assertEquals(CommentumRole.APP_OWNER, identity.role)
        assertEquals("999", identity.userId)
        assertEquals("AppLead", identity.username)
        assertNotNull(identity.sessionFingerprint)
    }

    @Test
    fun `parseUserHistory extracts comment items from history array and separates moderation actions`() {
        val raw = """{
            "user": {
                "user_id": "42",
                "client_type": "anilist",
                "username": "SanUser",
                "banned": false,
                "muted": true,
                "comment_count": 2
            },
            "history": [
                {
                    "id": 901,
                    "action": "comment",
                    "content": "Peak episode!",
                    "media_id": "21",
                    "created_at": "2026-12-14T10:00:00Z"
                },
                {
                    "id": 902,
                    "action": "mute",
                    "reason": "Spamming",
                    "moderator_username": "AdminOne",
                    "created_at": "2026-12-14T11:00:00Z"
                }
            ]
        }"""
        val parsed = CommentumApiParser.parseUserHistory(raw, json, testIdentity)
        assertEquals("42", parsed.user.userId)
        assertTrue(parsed.user.muted)
        assertFalse(parsed.user.banned)
        assertEquals(1, parsed.recentComments.size)
        assertEquals(901L, parsed.recentComments.single().commentId)
        assertEquals("Peak episode!", parsed.recentComments.single().content)
        assertEquals("SanUser", parsed.recentComments.single().username)
        assertEquals(1, parsed.actions.size)
        assertEquals("mute", parsed.actions.single().action)
        assertEquals("Spamming", parsed.actions.single().reason)
    }

    @Test
    fun `parseProfileIntoIdentity keeps higher verified role from getRole`() {
        val raw = """{
            "success": true,
            "user": {
                "user_id": "1001",
                "username": "Tester",
                "role": "moderator",
                "muted": true,
                "shadow_banned": false
            }
        }"""
        val merged = CommentumApiParser.parseProfileIntoIdentity(raw, json, testIdentity)
        assertEquals(CommentumRole.OWNER, merged.role)
        assertTrue(merged.isMuted)
        assertFalse(merged.isShadowBanned)
    }

    private fun createApi(handler: (Request) -> Response): CommentumApi {
        val okHttp = OkHttpClient.Builder()
            .addInterceptor { chain -> handler(chain.request()) }
            .build()
        val networkHelper = mockk<NetworkHelper>()
        every { networkHelper.client } returns okHttp
        return CommentumApi(networkHelper, json)
    }

    private fun jsonResponse(req: Request, code: Int, body: String): Response {
        return Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("HTTP $code")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()
    }

    private fun readBody(req: Request): String {
        val buf = Buffer()
        req.body?.writeTo(buf)
        return buf.readUtf8()
    }
}

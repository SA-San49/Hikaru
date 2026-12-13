package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.comments.model.CommentumProvider
import eu.kanade.tachiyomi.data.track.TrackerManager
import eu.kanade.tachiyomi.data.track.anilist.dto.isExpired

data class CommentumOAuthSession(
    val provider: CommentumProvider,
    val accessToken: String,
    val trackerUsername: String,
    val fingerprint: String,
)

/**
 * Resolves active verified OAuth tokens from Hikaru's logged-in trackers
 * (AniList, MyAnimeList, Simkl) for Commentum v2 backend verification.
 *
 * Never persists or trusts client-side roles; generates a session fingerprint
 * so account switches and logouts immediately invalidate in-memory role state.
 */
class CommentumAuthProvider(
    private val trackerManager: TrackerManager,
    private val prefs: CommentsPreferences,
) {
    fun availableSessions(): List<CommentumOAuthSession> {
        val sessions = mutableListOf<CommentumOAuthSession>()
        loadAnilistSession()?.let(sessions::add)
        loadMalSession()?.let(sessions::add)
        loadSimklSession()?.let(sessions::add)
        return sessions
    }

    fun activeSession(preferred: CommentumProvider? = null): CommentumOAuthSession? {
        val sessions = availableSessions()
        if (sessions.isEmpty()) return null
        val requested = preferred ?: CommentumProvider.fromApi(prefs.preferredProvider().get())
        if (requested != null) {
            sessions.firstOrNull { it.provider == requested }?.let { return it }
        }
        return sessions.first()
    }

    fun hasAnyLoggedInProvider(): Boolean = availableSessions().isNotEmpty()

    fun setPreferredProvider(provider: CommentumProvider) {
        prefs.preferredProvider().set(provider.apiValue)
    }

    private fun loadAnilistSession(): CommentumOAuthSession? {
        val tracker = trackerManager.aniList
        if (!tracker.isLoggedIn) return null
        val oauth = runCatching { tracker.loadOAuth() }.getOrNull() ?: return null
        if (oauth.isExpired()) return null
        val token = oauth.accessToken.trim()
        if (token.isBlank()) return null
        val username = runCatching { tracker.getUsername() }.getOrDefault("")
        return CommentumOAuthSession(
            provider = CommentumProvider.ANILIST,
            accessToken = token,
            trackerUsername = username,
            fingerprint = buildFingerprint(CommentumProvider.ANILIST, username, token),
        )
    }

    private fun loadMalSession(): CommentumOAuthSession? {
        val tracker = trackerManager.myAnimeList
        if (!tracker.isLoggedIn) return null
        val oauth = runCatching { tracker.loadOAuth() }.getOrNull() ?: return null
        if (oauth.isExpired()) return null
        val token = oauth.accessToken.trim()
        if (token.isBlank()) return null
        val username = runCatching { tracker.getUsername() }.getOrDefault("")
        return CommentumOAuthSession(
            provider = CommentumProvider.MAL,
            accessToken = token,
            trackerUsername = username,
            fingerprint = buildFingerprint(CommentumProvider.MAL, username, token),
        )
    }

    private fun loadSimklSession(): CommentumOAuthSession? {
        val tracker = trackerManager.simkl
        if (!tracker.isLoggedIn) return null
        val oauth = runCatching { tracker.restoreToken() }.getOrNull() ?: return null
        val token = oauth.accessToken.trim()
        if (token.isBlank()) return null
        val username = runCatching { tracker.getUsername() }.getOrDefault("")
        return CommentumOAuthSession(
            provider = CommentumProvider.SIMKL,
            accessToken = token,
            trackerUsername = username,
            fingerprint = buildFingerprint(CommentumProvider.SIMKL, username, token),
        )
    }

    private fun buildFingerprint(
        provider: CommentumProvider,
        username: String,
        token: String,
    ): String {
        val tokenHash = token.hashCode().toString(RADIX_HEX)
        return "${provider.apiValue}:$username:$tokenHash"
    }

    companion object {
        private const val RADIX_HEX = 16
    }
}

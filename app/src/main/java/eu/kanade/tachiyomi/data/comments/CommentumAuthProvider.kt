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
 * Resolves the active verified AniList OAuth token from Hikaru's AniList tracker
 * for Commentum v2 backend verification.
 *
 * Comments strictly require AniList login (no MAL/Simkl fallback). Never persists or
 * trusts client-side roles; generates a session fingerprint so account switches and
 * logouts immediately invalidate in-memory role state.
 */
class CommentumAuthProvider(
    private val trackerManager: TrackerManager,
    private val prefs: CommentsPreferences,
) {
    fun availableSessions(): List<CommentumOAuthSession> {
        return listOfNotNull(loadAnilistSession())
    }

    fun activeSession(preferred: CommentumProvider? = null): CommentumOAuthSession? {
        if (preferred != null && preferred != CommentumProvider.ANILIST) {
            return null
        }
        return loadAnilistSession()
    }

    fun hasAnyLoggedInProvider(): Boolean = loadAnilistSession() != null

    fun setPreferredProvider(provider: CommentumProvider) {
        if (provider == CommentumProvider.ANILIST) {
            prefs.preferredProvider().set(CommentumProvider.ANILIST.apiValue)
        }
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

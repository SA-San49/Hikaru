package eu.kanade.tachiyomi.data.cloud

import java.util.Locale

enum class CloudAuthMode(val label: String) {
    BROWSER_OAUTH("Browser login"),
    DIRECT_API_LOGIN("Direct API login"),
}

@Suppress("MagicNumber")
enum class CloudProvider(
    val id: String,
    val displayName: String,
    val shortBadge: String,
    val brandColorHex: Long,
    val authMode: CloudAuthMode,
    val redirectUri: String,
    val clientIdLabel: String,
    val supportsClientSecret: Boolean,
    val developerDocsUrl: String,
    val authSummary: String,
) {
    GOOGLE_DRIVE(
        id = "gdrive",
        displayName = "Google Drive",
        shortBadge = "GD",
        brandColorHex = 0xFF1A73E8,
        authMode = CloudAuthMode.BROWSER_OAUTH,
        redirectUri = "hikaru://cloud-auth/gdrive",
        clientIdLabel = "Google OAuth Client ID",
        supportsClientSecret = true,
        developerDocsUrl = "https://console.cloud.google.com/apis/credentials",
        authSummary = "Signs in via your default browser using Google OAuth 2.0 + PKCE and redirects back to Hikaru.",
    ),
    DROPBOX(
        id = "dropbox",
        displayName = "Dropbox",
        shortBadge = "DB",
        brandColorHex = 0xFF0061FF,
        authMode = CloudAuthMode.BROWSER_OAUTH,
        redirectUri = "hikaru://cloud-auth/dropbox",
        clientIdLabel = "Dropbox App Key",
        supportsClientSecret = false,
        developerDocsUrl = "https://www.dropbox.com/developers/apps",
        authSummary = "Signs in via your default browser using Dropbox OAuth 2.0 + PKCE (no secret needed) and redirects back to Hikaru.",
    ),
    MEGA(
        id = "mega",
        displayName = "MEGA",
        shortBadge = "MG",
        brandColorHex = 0xFFD9272E,
        authMode = CloudAuthMode.DIRECT_API_LOGIN,
        redirectUri = "",
        clientIdLabel = "",
        supportsClientSecret = false,
        developerDocsUrl = "https://mega.io/developers",
        authSummary = "Uses MEGA's official zero-knowledge API login directly in-app with optional 2FA.",
    ),
    TERABOX(
        id = "terabox",
        displayName = "TeraBox",
        shortBadge = "TB",
        brandColorHex = 0xFF2B6BF3,
        authMode = CloudAuthMode.BROWSER_OAUTH,
        redirectUri = "hikaru://cloud-auth/terabox",
        clientIdLabel = "TeraBox Open Platform App Key",
        supportsClientSecret = true,
        developerDocsUrl = "https://www.terabox.com/integrations/docs?lang=en",
        authSummary = "Signs in via your default browser using TeraBox Open Platform OAuth and redirects back to Hikaru.",
    ),
    PCLOUD(
        id = "pcloud",
        displayName = "pCloud",
        shortBadge = "pC",
        brandColorHex = 0xFF17B8D4,
        authMode = CloudAuthMode.BROWSER_OAUTH,
        redirectUri = "hikaru://cloud-auth/pcloud",
        clientIdLabel = "pCloud Client ID",
        supportsClientSecret = true,
        developerDocsUrl = "https://docs.pcloud.com/",
        authSummary = "Signs in via your default browser using pCloud OAuth 2.0 (US & EU regions) and redirects back to Hikaru.",
    ),
    ;

    companion object {
        fun fromId(id: String?): CloudProvider? =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) }
    }
}

data class CloudSession(
    val provider: CloudProvider,
    val accessToken: String,
    val refreshToken: String = "",
    val expiresAtMs: Long = 0L,
    val accountLabel: String = "",
    val apiHost: String = "",
    val extraSecret: String = "",
    val authVariant: String = "",
)

data class CloudEntry(
    val id: String,
    val name: String,
    val isFolder: Boolean,
    val sizeBytes: Long = 0L,
    val mimeType: String = "",
    val modifiedMs: Long = 0L,
    val path: String = "",
    val extraKey: String = "",
) {
    val isVideo: Boolean
        get() {
            if (isFolder) return false
            if (mimeType.startsWith("video/", ignoreCase = true)) return true
            val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
            return ext in VIDEO_EXTENSIONS
        }

    companion object {
        private val VIDEO_EXTENSIONS = setOf(
            "mp4", "mkv", "webm", "avi", "mov", "m4v", "ts", "flv", "wmv", "3gp", "mpg", "mpeg",
        )
    }
}

data class CloudStreamTarget(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val fileName: String,
    val sizeBytes: Long = 0L,
)

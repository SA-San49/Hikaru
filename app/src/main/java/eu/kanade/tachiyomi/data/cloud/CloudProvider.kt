package eu.kanade.tachiyomi.data.cloud

import androidx.annotation.DrawableRes
import eu.kanade.tachiyomi.R

enum class CloudAuthMode(val label: String) {
    BROWSER_OAUTH("Browser sign-in (OAuth 2.0)"),
    DIRECT_API("Direct API sign-in"),
}

enum class CloudProvider(
    val id: String,
    val displayName: String,
    val tagline: String,
    val authMode: CloudAuthMode,
    val brandColorHex: Long,
    val iconSurfaceHex: Long,
    val isLightIconSurface: Boolean,
    @DrawableRes val logoRes: Int,
    val loopbackHost: String,
    val supportsClientSecret: Boolean,
    val requiresClientSecret: Boolean,
    val consoleUrl: String,
    val setupSteps: List<String>,
) {
    GOOGLE_DRIVE(
        id = "google_drive",
        displayName = "Google Drive",
        tagline = "My Drive, Shared with me & Shared Drives",
        authMode = CloudAuthMode.BROWSER_OAUTH,
        brandColorHex = 0xFF4285F4L,
        iconSurfaceHex = 0xFFFFFFFFL,
        isLightIconSurface = true,
        logoRes = R.drawable.ic_cloud_google_drive,
        loopbackHost = "127.0.0.1",
        supportsClientSecret = true,
        requiresClientSecret = false,
        consoleUrl = "https://console.cloud.google.com/apis/credentials",
        setupSteps = listOf(
            "Open Google Cloud Console and enable Google Drive API.",
            "Create an OAuth Client ID of type Desktop app (loopback http://127.0.0.1 is allowed automatically).",
            "Paste the Client ID (and Client Secret if shown) below, then tap Sign in with Google Drive.",
        ),
    ),
    DROPBOX(
        id = "dropbox",
        displayName = "Dropbox",
        tagline = "Personal & team folders via Dropbox API v2",
        authMode = CloudAuthMode.BROWSER_OAUTH,
        brandColorHex = 0xFF0061FFL,
        iconSurfaceHex = 0xFFFFFFFFL,
        isLightIconSurface = true,
        logoRes = R.drawable.ic_cloud_dropbox,
        loopbackHost = "localhost",
        supportsClientSecret = false,
        requiresClientSecret = false,
        consoleUrl = "https://www.dropbox.com/developers/apps",
        setupSteps = listOf(
            "Create a Scoped App in Dropbox App Console with Full Dropbox access.",
            "Under Permissions, enable files.metadata.read, files.content.read, and account_info.read.",
            "Add http://localhost:53682/ under OAuth 2 Redirect URIs, then paste your App Key below.",
        ),
    ),
    MEGA(
        id = "mega",
        displayName = "MEGA",
        tagline = "End-to-end encrypted cloud drive with 2FA",
        authMode = CloudAuthMode.DIRECT_API,
        brandColorHex = 0xFFD9272EL,
        iconSurfaceHex = 0xFFFFFFFFL,
        isLightIconSurface = true,
        logoRes = R.drawable.ic_cloud_mega,
        loopbackHost = "",
        supportsClientSecret = false,
        requiresClientSecret = false,
        consoleUrl = "https://mega.nz",
        setupSteps = listOf(
            "Enter your MEGA account email and password.",
            "If two-factor authentication is enabled on your account, enter your 6-digit 2FA code.",
            "Files decrypt locally on your device during fast streaming and download.",
        ),
    ),
    ONEDRIVE(
        id = "onedrive",
        displayName = "OneDrive",
        tagline = "Microsoft OneDrive personal, business & shared files",
        authMode = CloudAuthMode.BROWSER_OAUTH,
        brandColorHex = 0xFF0078D4L,
        iconSurfaceHex = 0xFFFFFFFFL,
        isLightIconSurface = true,
        logoRes = R.drawable.ic_cloud_onedrive,
        loopbackHost = "localhost",
        supportsClientSecret = true,
        requiresClientSecret = false,
        consoleUrl = "https://portal.azure.com/#view/Microsoft_AAD_RegisteredApps/ApplicationsListBlade",
        setupSteps = listOf(
            "In Azure App Registrations, create an app supporting personal Microsoft & organizational accounts.",
            "Under Authentication -> Add platform -> Mobile and desktop applications, add http://localhost:53682/.",
            "Paste the Application (client) ID below (Client Secret is optional for public desktop apps).",
        ),
    ),
    PCLOUD(
        id = "pcloud",
        displayName = "pCloud",
        tagline = "US & Europe regions with direct streaming",
        authMode = CloudAuthMode.BROWSER_OAUTH,
        brandColorHex = 0xFF1EBCC5L,
        iconSurfaceHex = 0xFFFFFFFFL,
        isLightIconSurface = true,
        logoRes = R.drawable.ic_cloud_pcloud,
        loopbackHost = "localhost",
        supportsClientSecret = true,
        requiresClientSecret = false,
        consoleUrl = "https://docs.pcloud.com/my_apps/",
        setupSteps = listOf(
            "Create an app in pCloud Developer Console and add http://localhost:53682/ as Redirect URI.",
            "Paste your Client ID below (Client Secret is optional — leave blank for token flow).",
            "US and EU data centers are detected automatically on sign-in.",
        ),
    ),
    ;

    val defaultRedirectUri: String
        get() = if (loopbackHost.isNotBlank()) {
            "http://$loopbackHost:${CloudOAuthCallbackServer.DEFAULT_PORT}/"
        } else {
            ""
        }

    companion object {
        fun fromId(id: String?): CloudProvider? = entries.firstOrNull { it.id == id }
    }
}

data class CloudQuota(
    val usedBytes: Long = -1L,
    val totalBytes: Long = -1L,
) {
    val hasValidQuota: Boolean
        get() = totalBytes > 0L && usedBytes >= 0L

    val fraction: Float
        get() = if (!hasValidQuota) 0f else (usedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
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
    val quotaUsedBytes: Long = -1L,
    val quotaTotalBytes: Long = -1L,
) {
    val quota: CloudQuota
        get() = CloudQuota(quotaUsedBytes, quotaTotalBytes)
}

data class CloudEntry(
    val id: String,
    val name: String,
    val isFolder: Boolean,
    val sizeBytes: Long = 0L,
    val mimeType: String = "",
    val modifiedAtMs: Long = 0L,
    val path: String = "",
    val downloadHint: String = "",
    val cryptoKey: String = "",
    val cryptoIv: String = "",
) {
    val isVideo: Boolean
        get() {
            if (isFolder) return false
            if (mimeType.startsWith("video/", ignoreCase = true)) return true
            val ext = name.substringAfterLast('.', "").lowercase()
            return ext in VIDEO_EXTENSIONS
        }

    val isImage: Boolean
        get() {
            if (isFolder) return false
            if (mimeType.startsWith("image/", ignoreCase = true)) return true
            val ext = name.substringAfterLast('.', "").lowercase()
            return ext in IMAGE_EXTENSIONS
        }

    val isAudio: Boolean
        get() {
            if (isFolder) return false
            if (mimeType.startsWith("audio/", ignoreCase = true)) return true
            val ext = name.substringAfterLast('.', "").lowercase()
            return ext in AUDIO_EXTENSIONS
        }

    companion object {
        private val VIDEO_EXTENSIONS = setOf(
            "mp4", "mkv", "webm", "avi", "mov", "m4v", "ts", "flv", "wmv", "3gp", "mpg", "mpeg",
        )
        private val IMAGE_EXTENSIONS = setOf(
            "jpg", "jpeg", "png", "webp", "gif", "bmp", "avif", "heic",
        )
        private val AUDIO_EXTENSIONS = setOf(
            "mp3", "flac", "aac", "ogg", "opus", "wav", "m4a",
        )
    }
}

data class CloudStreamTarget(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val fileName: String,
    val sizeBytes: Long = 0L,
)

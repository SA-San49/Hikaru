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
    val thumbnailUrl: String = "",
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

    val isAllowedMedia: Boolean
        get() = isFolder || isVideo || isImage

    companion object {
        private val VIDEO_EXTENSIONS = setOf(
            "mp4", "mkv", "webm", "avi", "mov", "m4v", "ts", "flv", "wmv", "3gp", "mpg", "mpeg",
        )
        private val IMAGE_EXTENSIONS = setOf(
            "jpg", "jpeg", "png", "webp", "gif", "bmp", "avif", "heic",
        )
    }
}

data class CloudStreamTarget(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val fileName: String,
    val sizeBytes: Long = 0L,
)

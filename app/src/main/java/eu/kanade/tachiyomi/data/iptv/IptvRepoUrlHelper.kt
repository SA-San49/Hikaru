package eu.kanade.tachiyomi.data.iptv

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URI
import java.security.MessageDigest
import java.util.Locale

object IptvRepoUrlHelper {

    private val ALLOWED_STREAM_SCHEMES = setOf("http", "https", "rtsp", "rtsps", "rtmp")
    private val ALLOWED_REPO_SCHEMES = setOf("http", "https")

    fun normalizeHttpUrl(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || containsControlChars(trimmed)) return null
        val parsed = trimmed.toHttpUrlOrNull() ?: return null
        if (parsed.scheme.lowercase(Locale.US) !in ALLOWED_REPO_SCHEMES) return null
        if (parsed.host.isBlank()) return null
        return parsed.toString()
    }

    fun isAllowedStreamUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || containsControlChars(trimmed)) return false
        return try {
            val uri = URI(trimmed)
            val scheme = uri.scheme?.lowercase(Locale.US) ?: return false
            scheme in ALLOWED_STREAM_SCHEMES && !uri.host.isNullOrBlank()
        } catch (_: Exception) {
            false
        }
    }

    fun detectRepoType(normalizedUrl: String): IptvRepoType {
        val path = normalizedUrl.toHttpUrlOrNull()?.encodedPath?.lowercase(Locale.US).orEmpty()
        return if (path.endsWith(".json")) IptvRepoType.JSON_REPO else IptvRepoType.M3U
    }

    fun buildXtreamPlaylistUrl(
        serverUrl: String,
        username: String,
        password: String,
        streamFormat: String,
    ): String? {
        val base = normalizeHttpUrl(serverUrl)?.toHttpUrlOrNull() ?: return null
        val cleanUser = username.trim()
        val cleanPass = password.trim()
        if (cleanUser.isEmpty() || cleanPass.isEmpty()) return null
        val output = if (streamFormat.equals("ts", ignoreCase = true)) "ts" else "m3u8"
        val builder = base.newBuilder()
            .query(null)
            .fragment(null)
        val hasGetPhp = base.pathSegments.lastOrNull()?.equals("get.php", ignoreCase = true) == true
        if (!hasGetPhp) {
            builder.addPathSegment("get.php")
        }
        val baseUrl: HttpUrl = builder
            .addQueryParameter("username", cleanUser)
            .addQueryParameter("password", cleanPass)
            .addQueryParameter("type", "m3u_plus")
            .addQueryParameter("output", output)
            .build()
        return baseUrl.toString()
    }

    fun displayUrl(repo: IptvRepo): String {
        if (repo.type == IptvRepoType.XTREAM) {
            val parsed = repo.url.toHttpUrlOrNull()
            return if (parsed != null) {
                "${parsed.scheme}://${parsed.host}${if (parsed.port != HttpUrl.defaultPort(parsed.scheme)) ":${parsed.port}" else ""} (Xtream)"
            } else {
                "Xtream Codes server"
            }
        }
        return redactQueryCredentials(repo.url)
    }

    fun redactQueryCredentials(rawUrl: String): String {
        val parsed = rawUrl.toHttpUrlOrNull()
        if (parsed == null) {
            return rawUrl.replace(Regex("""([a-zA-Z][a-zA-Z0-9+.-]*://)[^/@\s]+@"""), "$1***@")
        }
        val sensitiveKeys = setOf(
            "username",
            "user",
            "password",
            "pass",
            "pwd",
            "secret",
            "token",
            "access_token",
            "key",
            "apikey",
            "api_key",
            "auth",
            "sig",
            "signature",
        )
        val hasUserInfo = parsed.username.isNotEmpty() || parsed.password.isNotEmpty()
        val hasSensitiveQuery = parsed.queryParameterNames.any { it.lowercase(Locale.US) in sensitiveKeys }
        if (!hasUserInfo && !hasSensitiveQuery) return rawUrl
        val builder = parsed.newBuilder()
        if (hasUserInfo) {
            builder.username("***").password("***")
        }
        parsed.queryParameterNames.forEach { name ->
            if (name.lowercase(Locale.US) in sensitiveKeys) {
                builder.setQueryParameter(name, "***")
            }
        }
        return builder.build().toString()
    }

    fun deriveRepoName(normalizedUrl: String): String {
        val parsed = normalizedUrl.toHttpUrlOrNull() ?: return "IPTV Playlist"
        val lastSegment = parsed.pathSegments.lastOrNull { it.isNotBlank() }
            ?.removeSuffix(".m3u8")
            ?.removeSuffix(".m3u")
            ?.removeSuffix(".json")
            ?.replace('_', ' ')
            ?.replace('-', ' ')
            ?.trim()
        return if (!lastSegment.isNullOrBlank() && lastSegment.lowercase(Locale.US) !in setOf("index", "playlist", "get.php")) {
            lastSegment.replaceFirstChar { it.titlecase(Locale.US) }
        } else {
            parsed.host
        }
    }

    fun sanitizeHeaderValue(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw.trim()
        if (containsControlChars(cleaned)) return null
        return cleaned
    }

    fun stableId(prefix: String, input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        val hex = digest.take(8).joinToString("") { "%02x".format(it) }
        return "${prefix}_$hex"
    }

    private fun containsControlChars(value: String): Boolean {
        return value.any { it.code < 0x20 || it.code == 0x7F }
    }
}

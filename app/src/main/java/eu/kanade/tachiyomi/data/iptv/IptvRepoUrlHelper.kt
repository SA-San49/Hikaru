package eu.kanade.tachiyomi.data.iptv

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.InetAddress
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale

object IptvRepoUrlHelper {
    private val ALLOWED_STREAM_SCHEMES = setOf("http", "https", "rtsp", "rtsps", "rtmp", "srt")
    private val ALLOWED_REPO_SCHEMES = setOf("http", "https")
    private val SENSITIVE_EXACT_KEYS = setOf(
        "username", "user", "password", "pass", "pwd", "secret", "token",
        "key", "apikey", "auth", "sig", "signature", "session", "credential", "bearer",
    )
    private val SENSITIVE_SUFFIXES = listOf("_token", "_key", "_secret", "_pass", "_password", "_auth", "_sig", "_user")
    private val XTREAM_TYPED_PATH = Regex("""/(live|movie|series)/[^/]+/[^/]+/""", RegexOption.IGNORE_CASE)
    private val XTREAM_SHORT_PATH = Regex("""^/[^/]+/[^/]+/\d+(\.[A-Za-z0-9]+)?$""")
    private val URL_IN_TEXT = Regex("""(?:https?|rtsps?|rtmp|srt)://[^\s"'<>]+""", RegexOption.IGNORE_CASE)

    fun normalizeHttpUrl(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || containsControlChars(trimmed)) return null
        val parsed = trimmed.toHttpUrlOrNull() ?: return null
        if (parsed.scheme.lowercase(Locale.US) !in ALLOWED_REPO_SCHEMES || parsed.host.isBlank()) return null
        return parsed.toString()
    }

    fun isInsecureHttpUrl(rawUrl: String): Boolean =
        rawUrl.trim().lowercase(Locale.US).startsWith("http://")

    fun isAllowedStreamUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || containsControlChars(trimmed)) return false
        val schemeEnd = trimmed.indexOf("://")
        if (schemeEnd in 3..5) {
            val fastScheme = when {
                schemeEnd == 4 && trimmed.startsWith("http", ignoreCase = true) -> true
                schemeEnd == 5 && trimmed.startsWith("https", ignoreCase = true) -> true
                else -> false
            }
            if (fastScheme) {
                val authStart = schemeEnd + 3
                val authEnd = findAuthorityEnd(trimmed, authStart)
                if (authEnd > authStart && isSimpleHttpAuthorityValid(trimmed, authStart, authEnd)) {
                    return true
                }
            }
        }
        return try {
            val uri = URI(trimmed)
            val scheme = uri.scheme?.lowercase(Locale.US) ?: return false
            scheme in ALLOWED_STREAM_SCHEMES && !uri.host.isNullOrBlank()
        } catch (_: Exception) {
            false
        }
    }

    private fun findAuthorityEnd(url: String, start: Int): Int {
        for (i in start until url.length) {
            val c = url[i]
            if (c == '/' || c == '?' || c == '#') return i
        }
        return url.length
    }

    private fun isSimpleHttpAuthorityValid(url: String, start: Int, end: Int): Boolean {
        var hostStart = start
        for (i in start until end) {
            val c = url[i]
            if (c == '@') {
                hostStart = i + 1
            } else if (c.isWhitespace() || c == '[' || c == ']' || c == '\\' || c == '%' || c.code > 0x7F) {
                return false
            }
        }
        var colonIdx = -1
        for (i in hostStart until end) {
            val c = url[i]
            if (c == ':') {
                if (colonIdx >= 0) return false
                colonIdx = i
            } else if (!(c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '.' || c == '-')) {
                return false
            }
        }
        val hostEnd = if (colonIdx >= 0) colonIdx else end
        if (hostEnd <= hostStart) return false
        if (url[hostStart] == '-' || url[hostEnd - 1] == '-') return false
        if (colonIdx >= 0) {
            if (colonIdx + 1 >= end) return false
            var port = 0
            for (i in (colonIdx + 1) until end) {
                val c = url[i]
                if (c !in '0'..'9') return false
                port = port * 10 + (c - '0')
                if (port > 65535) return false
            }
            if (port == 0) return false
        }
        return true
    }

    fun isPrivateOrLoopbackHost(host: String): Boolean {
        val clean = host.trim().trim('[', ']').lowercase(Locale.US)
        if (clean.isEmpty() || clean == "localhost" || clean.endsWith(".localhost") || clean.endsWith(".local")) return true
        return try {
            InetAddress.getAllByName(clean).any { isNonPublicAddress(it) }
        } catch (_: Exception) {
            true
        }
    }

    fun isNonPublicAddress(addr: InetAddress): Boolean {
        if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress || addr.isMulticastAddress) {
            return true
        }
        val bytes = addr.address
        if (bytes.size == 4) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            if (b0 == 100 && b1 in 64..127) return true // CGNAT 100.64.0.0/10
        } else if (bytes.size == 16) {
            val b0 = bytes[0].toInt() and 0xFF
            if (b0 and 0xFE == 0xFC) return true // Unique-local fc00::/7
        }
        return false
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
        allowInsecureHttp: Boolean = false,
    ): String? {
        val base = normalizeHttpUrl(serverUrl)?.toHttpUrlOrNull() ?: return null
        if (!allowInsecureHttp && base.scheme.equals("http", ignoreCase = true)) return null
        val cleanUser = username.trim()
        val cleanPass = password.trim()
        if (cleanUser.isEmpty() || cleanPass.isEmpty()) return null
        val output = if (streamFormat.equals("ts", ignoreCase = true)) "ts" else "m3u8"
        val builder = base.newBuilder().query(null).fragment(null)
        if (base.pathSegments.lastOrNull()?.equals("get.php", ignoreCase = true) != true) {
            builder.addPathSegment("get.php")
        }
        return builder
            .addQueryParameter("username", cleanUser)
            .addQueryParameter("password", cleanPass)
            .addQueryParameter("type", "m3u_plus")
            .addQueryParameter("output", output)
            .build()
            .toString()
    }

    fun displayUrl(repo: IptvRepo): String =
        if (repo.type == IptvRepoType.XTREAM) "${copyUrl(repo)} (Xtream)" else redactQueryCredentials(repo.url)

    fun copyUrl(repo: IptvRepo): String {
        if (repo.type != IptvRepoType.XTREAM) return redactQueryCredentials(repo.url)
        val parsed = repo.url.toHttpUrlOrNull() ?: return "Xtream Codes server"
        val port = if (parsed.port != HttpUrl.defaultPort(parsed.scheme)) ":${parsed.port}" else ""
        return "${parsed.scheme}://${parsed.host}$port"
    }

    fun redactQueryCredentials(rawUrl: String): String {
        val parsed = rawUrl.toHttpUrlOrNull()
        if (parsed == null) return redactGenericUrl(rawUrl)
        val builder = parsed.newBuilder()
        var changed = false
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) {
            builder.username("***").password("***")
            changed = true
        }
        val redactedPath = redactXtreamPath(parsed.encodedPath)
        if (redactedPath != parsed.encodedPath) {
            builder.encodedPath(redactedPath)
            changed = true
        }
        parsed.queryParameterNames.forEach { name ->
            if (isSensitiveKey(name)) {
                builder.setQueryParameter(name, "***")
                changed = true
            }
        }
        return if (changed) builder.build().toString() else rawUrl
    }

    fun redactTextCredentials(rawText: String, password: String? = null, username: String? = null): String {
        var out = URL_IN_TEXT.replace(rawText) { redactQueryCredentials(it.value) }
        listOfNotNull(password, username).filter { it.isNotBlank() }.forEach { secret ->
            out = out.replace(secret, "***")
            val encoded = runCatching { URLEncoder.encode(secret, Charsets.UTF_8.name()) }.getOrNull()
            if (!encoded.isNullOrBlank() && encoded != secret) out = out.replace(encoded, "***")
        }
        return out
    }

    private fun redactGenericUrl(rawUrl: String): String {
        var out = rawUrl.replace(Regex("""([a-zA-Z][a-zA-Z0-9+.-]*://)[^/@\s]+@"""), "$1***@")
        out = out.replace(XTREAM_TYPED_PATH) { "/${it.groupValues[1]}/***/***/" }
        val qIdx = out.indexOf('?')
        if (qIdx < 0) return out
        val fragIdx = out.indexOf('#', qIdx)
        val end = if (fragIdx >= 0) fragIdx else out.length
        val query = out.substring(qIdx + 1, end).split('&').joinToString("&") { part ->
            val eq = part.indexOf('=')
            if (eq > 0 && isSensitiveKey(part.substring(0, eq))) "${part.substring(0, eq)}=***" else part
        }
        return out.substring(0, qIdx + 1) + query + out.substring(end)
    }

    private fun redactXtreamPath(path: String): String {
        if (XTREAM_TYPED_PATH.containsMatchIn(path)) {
            return XTREAM_TYPED_PATH.replace(path) { "/${it.groupValues[1]}/***/***/" }
        }
        if (XTREAM_SHORT_PATH.matches(path)) {
            val parts = path.split('/').toMutableList()
            if (parts.size >= 4) {
                parts[1] = "***"
                parts[2] = "***"
                return parts.joinToString("/")
            }
        }
        return path
    }

    private fun isSensitiveKey(rawKey: String): Boolean {
        val key = rawKey.lowercase(Locale.US)
        return key in SENSITIVE_EXACT_KEYS ||
            SENSITIVE_SUFFIXES.any { key.endsWith(it) } ||
            key.contains("token") || key.contains("secret") || key.contains("password")
    }

    fun deriveRepoName(normalizedUrl: String): String {
        val parsed = normalizedUrl.toHttpUrlOrNull() ?: return "IPTV Playlist"
        val seg = parsed.pathSegments.lastOrNull { it.isNotBlank() }
            ?.removeSuffix(".m3u8")?.removeSuffix(".m3u")?.removeSuffix(".json")
            ?.replace('_', ' ')?.replace('-', ' ')?.trim()
        if (!seg.isNullOrBlank() && seg.lowercase(Locale.US) !in setOf("index", "playlist", "get.php")) {
            if (seg.length == 2 && seg.all { it.isLetter() }) {
                val country = IptvChannelMeta.formatCountryLabel(seg)
                if (country != seg.uppercase(Locale.US)) return "$country IPTV"
            }
            return seg.replaceFirstChar { it.titlecase(Locale.US) }
        }
        return parsed.host
    }

    fun sanitizeHeaderValue(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw.trim()
        return if (containsControlChars(cleaned)) null else cleaned
    }

    private val HEX_CHARS = charArrayOf('0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'a', 'b', 'c', 'd', 'e', 'f')
    private val SHA256_LOCAL = object : ThreadLocal<MessageDigest>() {
        override fun initialValue(): MessageDigest = MessageDigest.getInstance("SHA-256")
    }

    fun stableId(prefix: String, input: String): String {
        val md = SHA256_LOCAL.get()!!
        md.reset()
        val digest = md.digest(input.toByteArray(Charsets.UTF_8))
        val pLen = prefix.length
        val chars = CharArray(pLen + 1 + 16)
        prefix.toCharArray(chars, 0, 0, pLen)
        chars[pLen] = '_'
        var out = pLen + 1
        for (i in 0 until 8) {
            val b = digest[i].toInt() and 0xFF
            chars[out++] = HEX_CHARS[b ushr 4]
            chars[out++] = HEX_CHARS[b and 0x0F]
        }
        return String(chars)
    }

    private fun containsControlChars(value: String): Boolean {
        for (i in 0 until value.length) {
            val c = value[i].code
            if (c < 0x20 || c == 0x7F) return true
        }
        return false
    }
}

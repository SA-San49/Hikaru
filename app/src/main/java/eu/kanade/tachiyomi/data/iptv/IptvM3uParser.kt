package eu.kanade.tachiyomi.data.iptv

import java.io.BufferedReader
import java.net.URLDecoder
import java.util.Locale

/**
 * Streaming Extended M3U / M3U8 parser supporting standard IPTV metadata tags:
 * #EXTM3U, #EXTINF attributes (tvg-id, tvg-name, tvg-logo, tvg-chno, tvg-country,
 * tvg-language, group-title), #EXTGRP, #EXTVLCOPT (http-user-agent, http-referrer,
 * http-origin), and Kodi/MPV pipe-separated stream headers.
 */
object IptvM3uParser {

    const val DEFAULT_MAX_CHANNELS = 20_000
    private val ATTR_REGEX = Regex("([A-Za-z0-9_-]+)=\"([^\"]*)\"")

    fun parse(
        reader: BufferedReader,
        repoId: String = "",
        repoName: String = "",
        defaultUserAgent: String? = null,
        startingChannelNumber: Int = 1,
        maxChannels: Int = DEFAULT_MAX_CHANNELS,
    ): List<IptvChannel> {
        val result = ArrayList<IptvChannel>()
        val seenUrls = HashSet<String>()

        var pendingName = ""
        var pendingGroup = "General"
        var pendingLogo: String? = null
        var pendingTvgId: String? = null
        var pendingCountry: String? = null
        var pendingLanguage: String? = null
        var pendingChNo: Int? = null
        var pendingUserAgent: String? = null
        var pendingReferrer: String? = null
        var pendingOrigin: String? = null
        var seqNumber = startingChannelNumber.coerceAtLeast(1)

        fun resetPending() {
            pendingName = ""
            pendingGroup = "General"
            pendingLogo = null
            pendingTvgId = null
            pendingCountry = null
            pendingLanguage = null
            pendingChNo = null
            pendingUserAgent = null
            pendingReferrer = null
            pendingOrigin = null
        }

        val fallbackUa = IptvRepoUrlHelper.sanitizeHeaderValue(defaultUserAgent)

        var rawLine: String?
        while (reader.readLine().also { rawLine = it } != null) {
            if (result.size >= maxChannels) break
            val line = rawLine!!.trim().removePrefix("﻿")
            if (line.isEmpty()) continue

            when {
                line.startsWith("#EXTM3U", ignoreCase = true) -> continue
                line.startsWith("#EXTINF:", ignoreCase = true) -> {
                    val commaIdx = findTitleSeparatorIndex(line)
                    val metaPart = if (commaIdx > 0) line.substring(8, commaIdx) else line.substring(8)
                    val titlePart = if (commaIdx >= 0 && commaIdx + 1 < line.length) {
                        line.substring(commaIdx + 1).trim()
                    } else {
                        ""
                    }
                    var tvgName: String? = null
                    pendingGroup = "General"
                    pendingLogo = null
                    pendingTvgId = null
                    pendingCountry = null
                    pendingLanguage = null
                    pendingChNo = null
                    pendingUserAgent = null
                    pendingReferrer = null
                    pendingOrigin = null
                    ATTR_REGEX.findAll(metaPart).forEach { match ->
                        val key = match.groupValues[1].lowercase(Locale.US)
                        val value = match.groupValues[2].trim()
                        if (value.isNotEmpty()) {
                            when (key) {
                                "group-title" -> {
                                    val firstGroup = value.substringBefore(';').trim()
                                    if (firstGroup.isNotEmpty()) pendingGroup = firstGroup
                                }
                                "tvg-logo" -> {
                                    pendingLogo = IptvRepoUrlHelper.normalizeHttpUrl(value)
                                }
                                "tvg-id" -> pendingTvgId = value
                                "tvg-name" -> tvgName = value
                                "tvg-country" -> pendingCountry = value
                                "tvg-language" -> pendingLanguage = value
                                "tvg-chno" -> pendingChNo = value.toIntOrNull()?.takeIf { it > 0 }
                            }
                        }
                    }
                    pendingName = titlePart.ifBlank { tvgName.orEmpty() }.ifBlank { "Channel $seqNumber" }
                }
                line.startsWith("#EXTGRP:", ignoreCase = true) -> {
                    val grp = line.substring(8).trim().substringBefore(';').trim()
                    if (grp.isNotEmpty()) pendingGroup = grp
                }
                line.startsWith("#EXTVLCOPT:", ignoreCase = true) -> {
                    val opt = line.substring(11).trim()
                    when {
                        opt.startsWith("http-user-agent=", ignoreCase = true) -> {
                            pendingUserAgent = IptvRepoUrlHelper.sanitizeHeaderValue(opt.substringAfter('='))
                        }
                        opt.startsWith("http-referrer=", ignoreCase = true) -> {
                            pendingReferrer = IptvRepoUrlHelper.sanitizeHeaderValue(opt.substringAfter('='))
                        }
                        opt.startsWith("http-origin=", ignoreCase = true) -> {
                            pendingOrigin = IptvRepoUrlHelper.sanitizeHeaderValue(opt.substringAfter('='))
                        }
                    }
                }
                line.startsWith("#") -> continue
                else -> {
                    val pipeIdx = line.indexOf('|')
                    val cleanUrl = (if (pipeIdx > 0) line.substring(0, pipeIdx) else line).trim()
                    val pipeHeaders = if (pipeIdx > 0 && pipeIdx + 1 < line.length) {
                        parsePipeHeaders(line.substring(pipeIdx + 1))
                    } else {
                        emptyMap()
                    }
                    val validUrl = IptvRepoUrlHelper.isAllowedStreamUrl(cleanUrl)
                    val isUnique = validUrl && seenUrls.add(cleanUrl)
                    if (validUrl && isUnique) {
                        val channelNumber = pendingChNo ?: seqNumber
                        val urlLower = cleanUrl.lowercase(Locale.US)
                        val groupLower = pendingGroup.lowercase(Locale.US)
                        val isVod = groupLower.contains("movie") ||
                            groupLower.contains("vod") ||
                            urlLower.substringBefore('?').endsWith(".mp4") ||
                            urlLower.substringBefore('?').endsWith(".mkv")
                        val userAgent = IptvRepoUrlHelper.sanitizeHeaderValue(
                            pipeHeaders["user-agent"] ?: pendingUserAgent ?: fallbackUa,
                        )
                        val referrer = IptvRepoUrlHelper.sanitizeHeaderValue(
                            pipeHeaders["referer"] ?: pipeHeaders["referrer"] ?: pendingReferrer,
                        )
                        val origin = IptvRepoUrlHelper.sanitizeHeaderValue(
                            pipeHeaders["origin"] ?: pendingOrigin,
                        )
                        val stableId = IptvRepoUrlHelper.stableId("ch", "$repoId|$cleanUrl")
                        result.add(
                            IptvChannel(
                                id = stableId,
                                number = channelNumber,
                                name = pendingName.ifBlank { "Channel $channelNumber" },
                                streamUrl = cleanUrl,
                                groupTitle = pendingGroup.ifBlank { "General" },
                                logoUrl = pendingLogo,
                                tvgId = pendingTvgId,
                                country = pendingCountry,
                                language = pendingLanguage,
                                userAgent = userAgent,
                                referrer = referrer,
                                origin = origin,
                                isVod = isVod,
                                repoId = repoId,
                                repoName = repoName,
                            ),
                        )
                        seqNumber++
                    }
                    // Always reset pending metadata after every stream line so headers never leak.
                    resetPending()
                }
            }
        }
        return result
    }

    private fun parsePipeHeaders(rawQuery: String): Map<String, String> {
        val headers = HashMap<String, String>()
        rawQuery.split('&').forEach { pair ->
            val eqIdx = pair.indexOf('=')
            if (eqIdx <= 0) return@forEach
            val key = decodePart(pair.substring(0, eqIdx)).lowercase(Locale.US)
            val value = decodePart(pair.substring(eqIdx + 1))
            if (key.isNotBlank() && value.isNotBlank()) {
                headers[key] = value
            }
        }
        return headers
    }

    private fun decodePart(raw: String): String {
        return try {
            URLDecoder.decode(raw, Charsets.UTF_8.name()).trim()
        } catch (_: Exception) {
            raw.trim()
        }
    }

    private fun findTitleSeparatorIndex(extinfLine: String): Int {
        var inQuotes = false
        for (i in 8 until extinfLine.length) {
            val ch = extinfLine[i]
            if (ch == '"') {
                inQuotes = !inQuotes
            } else if (ch == ',' && !inQuotes) {
                return i
            }
        }
        return -1
    }
}

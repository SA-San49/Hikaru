package eu.kanade.tachiyomi.data.iptv

import java.io.BufferedReader
import java.net.URLDecoder
import java.util.Locale

object IptvM3uParser {
    const val DEFAULT_MAX_CHANNELS = 20_000
    private val ATTR_REGEX = Regex("([A-Za-z0-9_-]+)=\"([^\"]*)\"")
    private val VOD_GROUPS = listOf("movie", "movies", "vod", "series", "film", "films", "on demand", "catchup")
    private val VOD_EXTS = listOf(".mp4", ".mkv", ".avi", ".mov", ".webm", ".m4v", ".wmv", ".ogv", ".mpg", ".mpeg", ".m4s")
    private val VOD_PATHS = listOf("/movie/", "/movies/", "/series/", "/vod/", "/timeshift/")
    private val VOD_TYPES = setOf("vod", "movie", "movies", "series", "film", "films", "episode", "show")

    fun parse(
        reader: BufferedReader,
        repoId: String = "",
        repoName: String = "",
        defaultUserAgent: String? = null,
        startingChannelNumber: Int = 1,
        maxChannels: Int = DEFAULT_MAX_CHANNELS,
        initialBatchSize: Int = 0,
        onInitialBatch: ((List<IptvChannel>) -> Unit)? = null,
    ): List<IptvChannel> {
        val result = ArrayList<IptvChannel>()
        val seenUrls = HashSet<String>()
        var emittedInitial = false
        var pendingName = ""
        var pendingGroup = "General"
        var pendingLogo: String? = null
        var pendingTvgId: String? = null
        var pendingCountry: String? = null
        var pendingLanguage: String? = null
        var pendingResolution: String? = null
        var pendingQualityLabel: String? = null
        var pendingChNo: Int? = null
        var pendingUserAgent: String? = null
        var pendingReferrer: String? = null
        var pendingOrigin: String? = null
        var pendingHasVodMeta = false
        var seqNumber = startingChannelNumber.coerceAtLeast(1)

        fun resetPending() {
            pendingName = ""
            pendingGroup = "General"
            pendingLogo = null
            pendingTvgId = null
            pendingCountry = null
            pendingLanguage = null
            pendingResolution = null
            pendingQualityLabel = null
            pendingChNo = null
            pendingUserAgent = null
            pendingReferrer = null
            pendingOrigin = null
            pendingHasVodMeta = false
        }

        val fallbackUa = IptvRepoUrlHelper.sanitizeHeaderValue(defaultUserAgent)
        var rawLine: String?
        while (reader.readLine().also { rawLine = it } != null) {
            if (result.size >= maxChannels) break
            val line = rawLine!!.trim().removePrefix("\uFEFF")
            if (line.isEmpty()) continue
            when {
                line.startsWith("#EXTM3U", ignoreCase = true) -> continue
                line.startsWith("#EXTINF:", ignoreCase = true) -> {
                    resetPending()
                    val commaIdx = findTitleSeparatorIndex(line)
                    val metaPart = if (commaIdx > 0) line.substring(8, commaIdx) else line.substring(8)
                    val titlePart = if (commaIdx >= 0 && commaIdx + 1 < line.length) line.substring(commaIdx + 1).trim() else ""
                    var tvgName: String? = null
                    val durToken = metaPart.trim().substringBefore(' ').substringBefore(',')
                    if ((durToken.toDoubleOrNull() ?: -1.0) > 0.0) pendingHasVodMeta = true
                    ATTR_REGEX.findAll(metaPart).forEach { match ->
                        val key = match.groupValues[1].lowercase(Locale.US)
                        val value = match.groupValues[2].trim()
                        if (value.isEmpty()) return@forEach
                        when (key) {
                            "group-title" -> value.substringBefore(';').trim().takeIf { it.isNotEmpty() }?.let { pendingGroup = it }
                            "tvg-logo" -> pendingLogo = IptvRepoUrlHelper.normalizeHttpUrl(value)
                            "tvg-id" -> pendingTvgId = value
                            "tvg-name" -> tvgName = value
                            "tvg-country" -> pendingCountry = value
                            "tvg-language" -> pendingLanguage = value
                            "tvg-resolution" -> pendingResolution = value
                            "tvg-quality" -> pendingQualityLabel = value
                            "http-user-agent" -> pendingUserAgent = IptvRepoUrlHelper.sanitizeHeaderValue(value)
                            "http-referrer", "http-referer" -> pendingReferrer = IptvRepoUrlHelper.sanitizeHeaderValue(value)
                            "http-origin" -> pendingOrigin = IptvRepoUrlHelper.sanitizeHeaderValue(value)
                            "tvg-chno" -> pendingChNo = value.toIntOrNull()?.takeIf { it > 0 }
                            "tvg-type", "type", "content-type" -> if (value.lowercase(Locale.US) in VOD_TYPES) pendingHasVodMeta = true
                        }
                    }
                    pendingName = titlePart.ifBlank { tvgName.orEmpty() }.ifBlank { "Channel $seqNumber" }
                }
                line.startsWith("#EXTGRP:", ignoreCase = true) -> {
                    line.substring(8).trim().substringBefore(';').trim().takeIf { it.isNotEmpty() }?.let { pendingGroup = it }
                }
                line.startsWith("#EXTVLCOPT:", ignoreCase = true) -> {
                    val opt = line.substring(11).trim()
                    when {
                        opt.startsWith("http-user-agent=", ignoreCase = true) -> {
                            IptvRepoUrlHelper.sanitizeHeaderValue(opt.substringAfter('='))?.let { pendingUserAgent = it }
                        }
                        opt.startsWith("http-referrer=", ignoreCase = true) || opt.startsWith("http-referer=", ignoreCase = true) -> {
                            IptvRepoUrlHelper.sanitizeHeaderValue(opt.substringAfter('='))?.let { pendingReferrer = it }
                        }
                        opt.startsWith("http-origin=", ignoreCase = true) -> {
                            IptvRepoUrlHelper.sanitizeHeaderValue(opt.substringAfter('='))?.let { pendingOrigin = it }
                        }
                    }
                }
                line.startsWith("#") -> continue
                else -> {
                    val pipeIdx = line.indexOf('|')
                    val cleanUrl = (if (pipeIdx > 0) line.substring(0, pipeIdx) else line).trim()
                    val pipeHeaders = if (pipeIdx > 0 && pipeIdx + 1 < line.length) parsePipeHeaders(line.substring(pipeIdx + 1)) else emptyMap()
                    val validUrl = IptvRepoUrlHelper.isAllowedStreamUrl(cleanUrl)
                    if (validUrl && seenUrls.add(cleanUrl)) {
                        val channelNumber = pendingChNo ?: seqNumber
                        val ua = IptvRepoUrlHelper.sanitizeHeaderValue(pipeHeaders["user-agent"] ?: pendingUserAgent ?: fallbackUa)
                        val ref = IptvRepoUrlHelper.sanitizeHeaderValue(pipeHeaders["referer"] ?: pipeHeaders["referrer"] ?: pendingReferrer)
                        val orig = IptvRepoUrlHelper.sanitizeHeaderValue(pipeHeaders["origin"] ?: pendingOrigin)
                        result.add(
                            IptvChannel(
                                id = IptvRepoUrlHelper.stableId("ch", "$repoId|$cleanUrl"),
                                number = channelNumber,
                                name = pendingName.ifBlank { "Channel $channelNumber" },
                                streamUrl = cleanUrl,
                                groupTitle = pendingGroup.ifBlank { "General" },
                                logoUrl = pendingLogo,
                                tvgId = pendingTvgId,
                                country = pendingCountry,
                                language = pendingLanguage,
                                resolution = pendingResolution,
                                qualityLabel = pendingQualityLabel,
                                userAgent = ua,
                                referrer = ref,
                                origin = orig,
                                isVod = pendingHasVodMeta || detectVod(pendingGroup, cleanUrl),
                                repoId = repoId,
                                repoName = repoName,
                            ),
                        )
                        seqNumber++
                        if (!emittedInitial && onInitialBatch != null && initialBatchSize > 0 && result.size == initialBatchSize) {
                            emittedInitial = true
                            onInitialBatch(ArrayList(result))
                        }
                    }
                    resetPending()
                }
            }
        }
        return result
    }

    private fun detectVod(groupTitle: String, url: String): Boolean {
        val groupLower = groupTitle.lowercase(Locale.US)
        val pathLower = url.substringBefore('?').substringBefore('#').lowercase(Locale.US)
        return VOD_GROUPS.any { groupLower.contains(it) } ||
            VOD_PATHS.any { pathLower.contains(it) } ||
            VOD_EXTS.any { pathLower.endsWith(it) }
    }

    private fun parsePipeHeaders(rawQuery: String): Map<String, String> {
        val headers = HashMap<String, String>()
        rawQuery.split('&').forEach { pair ->
            val eqIdx = pair.indexOf('=')
            if (eqIdx <= 0) return@forEach
            val key = decodePart(pair.substring(0, eqIdx)).lowercase(Locale.US)
            val value = decodePart(pair.substring(eqIdx + 1))
            if (key.isNotBlank() && value.isNotBlank()) headers[key] = value
        }
        return headers
    }

    private fun decodePart(raw: String): String =
        try { URLDecoder.decode(raw, Charsets.UTF_8.name()).trim() } catch (_: Exception) { raw.trim() }

    private fun findTitleSeparatorIndex(extinfLine: String): Int {
        var inQuotes = false
        for (i in 8 until extinfLine.length) {
            val ch = extinfLine[i]
            if (ch == '"') inQuotes = !inQuotes else if (ch == ',' && !inQuotes) return i
        }
        return -1
    }
}

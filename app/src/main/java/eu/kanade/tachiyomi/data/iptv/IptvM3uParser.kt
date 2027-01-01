package eu.kanade.tachiyomi.data.iptv

import java.io.BufferedReader
import java.net.URLDecoder
import java.util.Locale

object IptvM3uParser {
    const val DEFAULT_MAX_CHANNELS = 20_000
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
        val result = ArrayList<IptvChannel>(minOf(maxChannels, 2048).coerceAtLeast(16))
        val seenUrls = HashSet<String>(minOf(maxChannels, 4096).coerceAtLeast(32))
        // Deduplicate repeated metadata strings so 20k-channel playlists use much less heap.
        val internPool = HashMap<String, String>(256)
        var lastLogoRaw: String? = null
        var lastLogoNormalized: String? = null
        fun internSmall(value: String?): String? {
            if (value == null) return null
            if (value.isEmpty()) return value
            val existing = internPool[value]
            if (existing != null) return existing
            if (internPool.size < 4096) internPool[value] = value
            return value
        }
        var emittedInitial = false
        var isFirstLine = true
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
        var lineCounter = 0
        while (reader.readLine().also { rawLine = it } != null) {
            if (result.size >= maxChannels) break
            lineCounter++
            if ((lineCounter and 511) == 0) {
                if (Thread.currentThread().isInterrupted) break
                if ((lineCounter and 1023) == 0) Thread.yield()
            }
            var line = rawLine!!.trim()
            if (isFirstLine) {
                isFirstLine = false
                if (line.startsWith('\uFEFF')) line = line.substring(1).trim()
            }
            if (line.isEmpty()) continue
            val first = line[0]
            if (first == '#') {
                when {
                    line.startsWith("#EXTINF:", ignoreCase = true) -> {
                        resetPending()
                        val commaIdx = findTitleSeparatorIndex(line)
                        val metaEnd = if (commaIdx > 0) commaIdx else line.length
                        val titlePart = if (commaIdx >= 0 && commaIdx + 1 < line.length) line.substring(commaIdx + 1).trim() else ""
                        var tvgName: String? = null

                        // Parse optional duration token right after "#EXTINF:"
                        var dStart = 8
                        while (dStart < metaEnd && line[dStart].isWhitespace()) dStart++
                        var dEnd = dStart
                        while (dEnd < metaEnd && !line[dEnd].isWhitespace()) dEnd++
                        var attrStart = dStart
                        if (dEnd > dStart) {
                            val dur = line.substring(dStart, dEnd).toDoubleOrNull()
                            if (dur != null) {
                                if (dur > 0.0) pendingHasVodMeta = true
                                attrStart = dEnd
                            }
                        }

                        // Zero-regex attribute scan: 4-8x faster with minimal GC pressure on large playlists.
                        scanAttributes(line, attrStart, metaEnd) { key, value ->
                            when (key) {
                                "group-title" -> {
                                    val semi = value.indexOf(';')
                                    val firstGroup = (if (semi >= 0) value.substring(0, semi) else value).trim()
                                    if (firstGroup.isNotEmpty()) pendingGroup = internSmall(firstGroup) ?: firstGroup
                                }
                                "tvg-logo" -> {
                                    pendingLogo = if (value == lastLogoRaw) {
                                        lastLogoNormalized
                                    } else {
                                        lastLogoRaw = value
                                        IptvRepoUrlHelper.normalizeHttpUrl(value).also { lastLogoNormalized = it }
                                    }
                                }
                                "tvg-id" -> pendingTvgId = value
                                "tvg-name" -> tvgName = value
                                "tvg-country" -> pendingCountry = internSmall(value)
                                "tvg-language" -> pendingLanguage = internSmall(value)
                                "tvg-resolution" -> pendingResolution = internSmall(value)
                                "tvg-quality" -> pendingQualityLabel = internSmall(value)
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
                        val grp = line.substring(8).trim().substringBefore(';').trim()
                        if (grp.isNotEmpty()) pendingGroup = internSmall(grp) ?: grp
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
                }
            } else {
                val pipeIdx = line.indexOf('|')
                val cleanUrl = (if (pipeIdx > 0) line.substring(0, pipeIdx) else line).trim()
                val validUrl = IptvRepoUrlHelper.isAllowedStreamUrl(cleanUrl)
                if (validUrl && seenUrls.add(cleanUrl)) {
                    val pipeHeaders = if (pipeIdx > 0 && pipeIdx + 1 < line.length) {
                        parsePipeHeaders(line.substring(pipeIdx + 1))
                    } else {
                        emptyMap()
                    }
                    val channelNumber = pendingChNo ?: seqNumber
                    val ua = internSmall(IptvRepoUrlHelper.sanitizeHeaderValue(pipeHeaders["user-agent"] ?: pendingUserAgent ?: fallbackUa))
                    val ref = internSmall(IptvRepoUrlHelper.sanitizeHeaderValue(pipeHeaders["referer"] ?: pipeHeaders["referrer"] ?: pendingReferrer))
                    val orig = internSmall(IptvRepoUrlHelper.sanitizeHeaderValue(pipeHeaders["origin"] ?: pendingOrigin))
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
        return result
    }

    private inline fun scanAttributes(
        line: String,
        start: Int,
        end: Int,
        onAttr: (key: String, value: String) -> Unit,
    ) {
        var i = start
        while (i < end) {
            while (i < end && line[i].isWhitespace()) i++
            val keyStart = i
            while (i < end && isAttrKeyChar(line[i])) i++
            val keyEnd = i
            if (keyEnd == keyStart) {
                i++
                continue
            }
            if (i >= end || line[i] != '=') continue
            i++ // skip '='
            if (i >= end || line[i] != '"') continue
            val valStart = ++i
            while (i < end && line[i] != '"') i++
            val valEnd = i
            if (i < end && line[i] == '"') i++
            if (valEnd > valStart) {
                val value = line.substring(valStart, valEnd).trim()
                if (value.isNotEmpty()) {
                    onAttr(line.substring(keyStart, keyEnd).lowercase(Locale.US), value)
                }
            }
        }
    }

    private fun isAttrKeyChar(ch: Char): Boolean =
        ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '_' || ch == '-'

    private fun detectVod(groupTitle: String, url: String): Boolean {
        val groupLower = groupTitle.lowercase(Locale.US)
        val qIdx = url.indexOf('?')
        val hIdx = url.indexOf('#')
        val endIdx = when {
            qIdx >= 0 && hIdx >= 0 -> minOf(qIdx, hIdx)
            qIdx >= 0 -> qIdx
            hIdx >= 0 -> hIdx
            else -> url.length
        }
        val pathLower = url.substring(0, endIdx).lowercase(Locale.US)
        return VOD_GROUPS.any { groupLower.contains(it) } ||
            VOD_PATHS.any { pathLower.contains(it) } ||
            VOD_EXTS.any { pathLower.endsWith(it) }
    }

    private fun parsePipeHeaders(rawQuery: String): Map<String, String> {
        val headers = HashMap<String, String>(4)
        var start = 0
        val len = rawQuery.length
        while (start < len) {
            val amp = rawQuery.indexOf('&', start)
            val end = if (amp >= 0) amp else len
            var eqIdx = -1
            for (i in (start + 1) until end) {
                if (rawQuery[i] == '=') {
                    eqIdx = i
                    break
                }
            }
            if (eqIdx > start) {
                val key = decodePart(rawQuery.substring(start, eqIdx)).lowercase(Locale.US)
                val value = decodePart(rawQuery.substring(eqIdx + 1, end))
                if (key.isNotBlank() && value.isNotBlank()) headers[key] = value
            }
            start = end + 1
        }
        return headers
    }

    private fun decodePart(raw: String): String =
        if ('%' in raw || '+' in raw) {
            try { URLDecoder.decode(raw, Charsets.UTF_8.name()).trim() } catch (_: Exception) { raw.trim() }
        } else {
            raw.trim()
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

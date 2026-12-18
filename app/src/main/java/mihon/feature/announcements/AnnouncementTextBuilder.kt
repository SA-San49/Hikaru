package mihon.feature.announcements

object AnnouncementTextBuilder {

    fun preferredTitle(
        english: String?,
        romaji: String?,
        userPreferred: String?,
        native: String? = null,
        synonyms: List<String> = emptyList(),
        relatedEnglishTitle: String? = null,
    ): String? {
        val officialEnglish = english?.trim()?.takeIf { it.isNotEmpty() }
        if (officialEnglish != null) return officialEnglish

        val synonymEnglish = selectEnglishSynonym(synonyms, romaji)
        if (synonymEnglish != null) return synonymEnglish

        val inherited = deriveEnglishFromRelated(relatedEnglishTitle, romaji)
        if (inherited != null) return inherited

        val userPref = userPreferred?.trim()?.takeIf { it.isNotEmpty() }
        val rom = romaji?.trim()?.takeIf { it.isNotEmpty() }
        if (userPref != null && rom != null && !userPref.equals(rom, ignoreCase = true) && isLikelyEnglishTitle(userPref)) {
            return userPref
        }

        return rom ?: userPref ?: native?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun hasConfirmedEnglishTitle(
        english: String?,
        userPreferred: String?,
        romaji: String?,
        synonyms: List<String> = emptyList(),
    ): Boolean {
        if (!english.isNullOrBlank()) return true
        if (selectEnglishSynonym(synonyms, romaji) != null) return true
        val up = userPreferred?.trim()?.takeIf { it.isNotEmpty() }
        val rom = romaji?.trim()?.takeIf { it.isNotEmpty() }
        return up != null && rom != null && !up.equals(rom, ignoreCase = true) && isLikelyEnglishTitle(up)
    }

    fun selectEnglishSynonym(synonyms: List<String>, romaji: String?): String? {
        if (synonyms.isEmpty()) return null
        val romajiClean = romaji?.trim().orEmpty()
        val scored = synonyms.asSequence()
            .map { it.trim() }
            .filter { it.length >= MIN_SYNONYM_LENGTH && !it.equals(romajiClean, ignoreCase = true) }
            .filter { containsLatinLetters(it) && !containsNonLatinScripts(it) }
            .filter { !it.startsWith("http", ignoreCase = true) }
            .map { candidate -> candidate to scoreEnglishLikelihood(candidate) }
            .filter { (_, score) -> score >= MIN_ENGLISH_SYNONYM_SCORE }
            .maxByOrNull { (_, score) -> score }
        return scored?.first
    }

    fun isLikelyEnglishTitle(candidate: String): Boolean {
        val trimmed = candidate.trim()
        if (trimmed.isEmpty() || !containsLatinLetters(trimmed) || containsNonLatinScripts(trimmed)) {
            return false
        }
        return scoreEnglishLikelihood(trimmed) >= MIN_ENGLISH_SYNONYM_SCORE
    }

    private fun scoreEnglishLikelihood(candidate: String): Int {
        val tokens = candidate.lowercase()
            .replace(TOKEN_SPLIT_REGEX, " ")
            .trim()
            .split(' ')
            .filter { it.isNotEmpty() }
        var score = 0
        for (token in tokens) {
            if (token in ENGLISH_TITLE_KEYWORDS) score += WEIGHT_ENGLISH_KEYWORD
            if (token in ROMAJI_PARTICLES_AND_WORDS) score -= WEIGHT_ROMAJI_PENALTY
            if (token in OTHER_EUROPEAN_MARKERS) score -= WEIGHT_FOREIGN_PENALTY
        }
        if (candidate.contains('\'') && !candidate.contains("''")) score += WEIGHT_APOSTROPHE
        if (tokens.size >= 2 && score >= 0) {
            score += WEIGHT_MULTI_WORD
        }
        if (tokens.size == 1 && candidate.length <= MAX_SHORT_ACRONYM_LENGTH && candidate.all { it.isUpperCase() }) {
            score -= WEIGHT_SHORT_ACRONYM_PENALTY
        }
        for (token in tokens) {
            if (ROMAJI_ENDING_MARKERS.any { token.endsWith(it) && token.length > it.length + 2 }) {
                score -= WEIGHT_ROMAJI_SUFFIX
            }
        }
        return score
    }

    private fun deriveEnglishFromRelated(relatedEnglish: String?, romaji: String?): String? {
        val base = relatedEnglish?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val suffix = extractSeasonOrPartSuffix(romaji) ?: return null
        return if (base.endsWith(suffix, ignoreCase = true)) base else "$base $suffix"
    }

    fun extractSeasonOrPartSuffix(title: String?): String? {
        val text = title?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        SEASON_NUMBER_REGEX.find(text)?.let { match ->
            val num = match.groupValues[1]
            return "Season $num"
        }
        ORDINAL_SEASON_REGEX.find(text)?.let { match ->
            val ord = match.groupValues[1]
            val num = ord.filter { it.isDigit() }
            if (num.isNotEmpty()) return "Season $num"
        }
        PART_COUR_REGEX.find(text)?.let { match ->
            val kind = match.groupValues[1].replaceFirstChar { it.uppercase() }
            val num = match.groupValues[2]
            return "$kind $num"
        }
        FINAL_SEASON_REGEX.find(text)?.let { return "Final Season" }
        return null
    }

    private fun containsLatinLetters(text: String): Boolean = text.any { it in 'a'..'z' || it in 'A'..'Z' }

    private fun containsNonLatinScripts(text: String): Boolean {
        for (ch in text) {
            val code = ch.code
            val isCjkOrKana = code in RANGE_HIRAGANA_START..RANGE_HIRAGANA_END ||
                code in RANGE_KATAKANA_START..RANGE_KATAKANA_END ||
                code in RANGE_CJK_START..RANGE_CJK_END ||
                code in RANGE_HANGUL_START..RANGE_HANGUL_END ||
                code in RANGE_CYRILLIC_START..RANGE_CYRILLIC_END ||
                code in RANGE_ARABIC_START..RANGE_ARABIC_END ||
                code in RANGE_THAI_START..RANGE_THAI_END
            if (isCjkOrKana) return true
        }
        return false
    }

    fun countryName(code: String?): String? = when (code?.trim()?.uppercase()) {
        "JP" -> "Japan"
        "CN" -> "China"
        "KR" -> "South Korea"
        "TW" -> "Taiwan"
        "US" -> "United States"
        "GB" -> "United Kingdom"
        "FR" -> "France"
        else -> code?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun sourceLabel(source: String?): String? = when (source?.uppercase()) {
        "MANGA" -> "Manga"
        "LIGHT_NOVEL" -> "Light Novel"
        "VISUAL_NOVEL" -> "Visual Novel"
        "GAME", "VIDEO_GAME" -> "Video Game"
        "WEB_NOVEL" -> "Web Novel"
        "NOVEL" -> "Novel"
        "ONE_SHOT" -> "One-shot"
        "WEB_MANGA" -> "Web Manga"
        "COMIC" -> "Comic"
        "DOUJINSHI" -> "Doujinshi"
        "PICTURE_BOOK" -> "Picture Book"
        "MULTIMEDIA_PROJECT" -> "Multimedia Project"
        "LIVE_ACTION" -> "Live Action"
        "OTHER" -> "Other Source"
        "ORIGINAL" -> null
        else -> null
    }

    fun formatLabel(format: String?): String = when (format?.uppercase()) {
        "TV" -> "TV"
        "TV_SHORT" -> "TV Short"
        "MOVIE" -> "Movie"
        "OVA" -> "OVA"
        "ONA" -> "ONA"
        "SPECIAL" -> "Special"
        "MUSIC" -> "Music"
        else -> "TV"
    }

    fun categoryForFormat(format: String?): AnnouncementCategory = when (format?.uppercase()) {
        "MOVIE" -> AnnouncementCategory.MOVIE
        "ONA" -> AnnouncementCategory.ONA
        "OVA" -> AnnouncementCategory.OVA
        "SPECIAL" -> AnnouncementCategory.SPECIAL
        "TV_SHORT" -> AnnouncementCategory.TV_SHORT
        "MUSIC" -> AnnouncementCategory.MUSIC
        else -> AnnouncementCategory.TV
    }

    fun relationLabel(relationType: String?): String = when (relationType?.uppercase()) {
        "ADAPTATION" -> "Adapted From"
        "PREQUEL" -> "Prequel"
        "SEQUEL" -> "Sequel"
        "PARENT" -> "Main Story"
        "SIDE_STORY" -> "Side Story"
        "SPIN_OFF" -> "Spin-off"
        "ALTERNATIVE" -> "Alternative"
        "REMAKE" -> "Remake"
        "SUMMARY" -> "Summary"
        "CHARACTER" -> "Shared Character"
        "COMPILATION" -> "Compilation"
        "CONTAINS" -> "Contains"
        else -> relationType?.lowercase()?.replace('_', ' ')?.replaceFirstChar(Char::uppercase) ?: "Related"
    }

    fun classifyRelationKind(
        source: String?,
        relationTypes: Collection<String>,
    ): AnnouncementRelationKind {
        val upper = relationTypes.map { it.uppercase() }.toSet()
        return when {
            "PREQUEL" in upper -> AnnouncementRelationKind.SEQUEL
            "SPIN_OFF" in upper || "SIDE_STORY" in upper -> AnnouncementRelationKind.SPIN_OFF
            "ALTERNATIVE" in upper || "REMAKE" in upper -> AnnouncementRelationKind.ALTERNATIVE
            "ADAPTATION" in upper || source in ADAPTABLE_SOURCES -> AnnouncementRelationKind.ADAPTATION
            source == "ORIGINAL" -> AnnouncementRelationKind.ORIGINAL
            else -> AnnouncementRelationKind.RELATED
        }
    }

    fun seasonLabel(season: String?, year: Int?): String? {
        val s = season?.lowercase()?.replaceFirstChar(Char::uppercase)
        return when {
            s != null && year != null -> "$s $year"
            year != null -> year.toString()
            else -> s
        }
    }

    fun cleanDescription(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return raw
            .replace(BR_REGEX, "\n")
            .replace(HTML_TAG_REGEX, "")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&nbsp;", " ")
            .replace("&mdash;", "—")
            .replace("&ndash;", "–")
            .replace(MULTI_NEWLINE_REGEX, "\n\n")
            .trim()
    }

    private const val MIN_SYNONYM_LENGTH = 3
    private const val MIN_ENGLISH_SYNONYM_SCORE = 3
    private const val MAX_SHORT_ACRONYM_LENGTH = 5
    private const val WEIGHT_ENGLISH_KEYWORD = 3
    private const val WEIGHT_ROMAJI_PENALTY = 5
    private const val WEIGHT_FOREIGN_PENALTY = 6
    private const val WEIGHT_APOSTROPHE = 2
    private const val WEIGHT_MULTI_WORD = 1
    private const val WEIGHT_SHORT_ACRONYM_PENALTY = 4
    private const val WEIGHT_ROMAJI_SUFFIX = 2

    private const val RANGE_HIRAGANA_START = 0x3040
    private const val RANGE_HIRAGANA_END = 0x309F
    private const val RANGE_KATAKANA_START = 0x30A0
    private const val RANGE_KATAKANA_END = 0x30FF
    private const val RANGE_CJK_START = 0x4E00
    private const val RANGE_CJK_END = 0x9FFF
    private const val RANGE_HANGUL_START = 0xAC00
    private const val RANGE_HANGUL_END = 0xD7AF
    private const val RANGE_CYRILLIC_START = 0x0400
    private const val RANGE_CYRILLIC_END = 0x04FF
    private const val RANGE_ARABIC_START = 0x0600
    private const val RANGE_ARABIC_END = 0x06FF
    private const val RANGE_THAI_START = 0x0E00
    private const val RANGE_THAI_END = 0x0E7F

    private val BR_REGEX = Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE)
    private val HTML_TAG_REGEX = Regex("""</?[a-zA-Z][^>]*>""")
    private val MULTI_NEWLINE_REGEX = Regex("""\n{3,}""")
    private val TOKEN_SPLIT_REGEX = Regex("""[^a-zA-Z0-9']+""")
    private val SEASON_NUMBER_REGEX = Regex("""(?i)\bseason\s+(\d+)\b""")
    private val ORDINAL_SEASON_REGEX = Regex("""(?i)\b(\d+(?:st|nd|rd|th))\s+season\b""")
    private val PART_COUR_REGEX = Regex("""(?i)\b(part|cour)\s+(\d+)\b""")
    private val FINAL_SEASON_REGEX = Regex("""(?i)\b(?:the\s+)?final\s+season\b""")

    private val ENGLISH_TITLE_KEYWORDS = setOf(
        "the", "of", "and", "in", "to", "a", "an", "for", "with", "from", "on", "at", "by", "as",
        "is", "are", "was", "be", "my", "your", "our", "his", "her", "their", "this", "that", "who",
        "what", "when", "where", "why", "how", "i", "you", "we", "they", "season", "movie", "film",
        "story", "tales", "chronicles", "legend", "world", "life", "love", "heart", "soul", "girl",
        "boy", "man", "woman", "king", "queen", "prince", "princess", "knight", "magic", "sword",
        "dragon", "demon", "angel", "god", "goddess", "hero", "villainess", "witch", "saint",
        "academy", "school", "high", "club", "day", "days", "night", "nights", "summer", "winter",
        "spring", "autumn", "reincarnated", "slime", "dungeon", "level", "quest", "adventure",
        "chronicle", "records", "diary", "diaries", "notebook", "secrets", "secret", "after",
        "before", "into", "over", "under", "beyond", "between", "through", "another", "ordinary",
        "new", "old", "little", "big", "great", "dark", "light", "white", "black", "blue", "red",
        "golden", "silver", "crimson", "part", "final", "returns", "return", "part", "episode",
    )

    private val ROMAJI_PARTICLES_AND_WORDS = setOf(
        "no", "wa", "ga", "wo", "ni", "de", "mo", "ya", "ka", "yo", "ne", "desu", "masu", "kara",
        "made", "shite", "koto", "mono", "hito", "toki", "nani", "dare", "doko", "kore", "sore",
        "boku", "ore", "watashi", "kimi", "anata", "kanojo", "kareshi", "sensei", "senpai", "kouhai",
        "mahou", "maou", "yuusha", "sekai", "tensei", "isekai", "shoujo", "shounen", "seinen",
        "gakuen", "koukou", "monogatari", "nikki", "sensou", "shinjitsu", "yume", "kokoro",
        "futsuu", "keionbu", "hanakimi", "kawaii", "suki", "kirai", "tsuyoi", "yowai", "shiranai",
        "tabetai", "naritai", "dekiru", "shinai", "ja", "nai", "tte", "noda", "nanoni",
    )

    private val OTHER_EUROPEAN_MARKERS = setOf(
        "el", "la", "los", "las", "del", "una", "con", "por", "para", "le", "les", "des", "une",
        "dans", "sur", "der", "die", "das", "und", "mit", "ein", "eine", "il", "gli", "della",
        "che", "per", "nao", "com", "uma", "dos", "das",
    )

    private val ROMAJI_ENDING_MARKERS = listOf("chou", "kyuu", "shuu", "ryuu", "jutsushi", "tachi")

    private val ADAPTABLE_SOURCES = setOf(
        "MANGA",
        "LIGHT_NOVEL",
        "VISUAL_NOVEL",
        "GAME",
        "VIDEO_GAME",
        "WEB_NOVEL",
        "NOVEL",
        "WEB_MANGA",
        "COMIC",
        "DOUJINSHI",
        "PICTURE_BOOK",
        "MULTIMEDIA_PROJECT",
        "LIVE_ACTION",
        "OTHER",
    )
}

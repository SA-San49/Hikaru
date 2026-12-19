package mihon.feature.announcements

import java.util.Locale

/**
 * Classifies anime announcements as 18+ / adult beyond AniList's bare `isAdult` flag.
 * AniList leaves several ecchi-borderline / AnimeFesta / ComicFesta R-18 titles with
 * `isAdult = false`, so we also inspect genres, tags, and known adult studio markers.
 */
object AnnouncementAdultClassifier {

    private val ADULT_GENRES = setOf("hentai", "erotica")

    private val EXPLICIT_ADULT_TAGS = setOf(
        "hentai",
        "erotica",
        "explicit sex",
        "sex",
        "fellatio",
        "cunnilingus",
        "masturbation",
        "rape",
        "netorare",
        "incest",
        "ahegao",
        "boobjob",
        "anal sex",
        "bondage",
        "threesome",
        "orgy",
        "prostitution",
        "voyeurism",
        "lactation",
        "futanari",
        "tentacles",
        "group sex",
        "handjob",
        "footjob",
        "nakadashi",
        "public sex",
    )

    private val ADULT_STUDIOS = setOf(
        "houkiboshi",
        "suiseisha",
        "queen bee",
        "pink pineapple",
        "mary jane",
        "bunnywalker",
        "t-rex",
        "po ro",
        "collaboration works",
        "seven",
        "studio hokiboshi",
        "studio comet",
        "magic bus",
        "comet",
        "nur",
        "ant",
        "milky",
        "majin",
        "shion",
        "sanzigen adult",
    )

    private const val SEXUAL_CONTENT_RANK_THRESHOLD = 40
    private const val NUDITY_RANK_THRESHOLD = 60
    private const val SHORT_EPISODE_MINUTES = 12
    private const val ZERO_DURATION = 0

    fun isAdult(
        isAdultFlag: Boolean,
        genres: List<String>,
        tags: List<AnnouncementTag>,
        studios: List<String>,
        durationMinutes: Int? = null,
    ): Boolean {
        if (isAdultFlag) return true

        val lowerGenres = genres.map { it.trim().lowercase(Locale.ENGLISH) }
        if (lowerGenres.any { it in ADULT_GENRES }) return true

        val lowerTags = tags.map { it.name.trim().lowercase(Locale.ENGLISH) to it.rank }
        if (lowerTags.any { (name, _) -> name in EXPLICIT_ADULT_TAGS }) return true
        if (lowerTags.any { (name, rank) -> name == "sexual content" && rank >= SEXUAL_CONTENT_RANK_THRESHOLD }) {
            return true
        }

        val hasStrongNudity = lowerTags.any { (name, rank) ->
            name == "nudity" && rank >= NUDITY_RANK_THRESHOLD
        }
        val isShortForm = durationMinutes != null &&
            durationMinutes > ZERO_DURATION &&
            durationMinutes <= SHORT_EPISODE_MINUTES
        val lowerStudios = studios.map { it.trim().lowercase(Locale.ENGLISH) }
        val isAdultStudio = lowerStudios.any { studio ->
            ADULT_STUDIOS.any { marker -> studio == marker || studio.contains("houkiboshi") || studio.contains("suiseisha") }
        }
        if (isAdultStudio && (hasStrongNudity || isShortForm || lowerGenres.contains("ecchi"))) {
            return true
        }
        return false
    }
}

fun AnnouncementEntry.isEffectiveAdult(): Boolean = AnnouncementAdultClassifier.isAdult(
    isAdultFlag = isAdult,
    genres = genres,
    tags = tags,
    studios = studios,
    durationMinutes = duration,
)

fun AnnouncementDetail.isEffectiveAdult(): Boolean = AnnouncementAdultClassifier.isAdult(
    isAdultFlag = isAdult,
    genres = genres,
    tags = tags,
    studios = studios.map { it.name },
    durationMinutes = duration,
)

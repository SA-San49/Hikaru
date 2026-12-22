package mihon.feature.announcements

/**
 * Classifies anime announcements as 18+ / adult strictly using AniList's actual `isAdult` flag.
 *
 * Previously this inspected non-adult tags (e.g. "Incest", "Sex", "Bondage" at any rank) and
 * mainstream studio names, which falsely labeled shows such as OSHI NO KO Season 3 and
 * You are a Four Leaf Clover (`isAdult = false` on AniList) as 18+.
 */
object AnnouncementAdultClassifier {

    @Suppress("UnusedParameter")
    fun isAdult(
        isAdultFlag: Boolean,
        genres: List<String> = emptyList(),
        tags: List<AnnouncementTag> = emptyList(),
        studios: List<String> = emptyList(),
        durationMinutes: Int? = null,
    ): Boolean = isAdultFlag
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

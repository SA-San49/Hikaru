package eu.kanade.tachiyomi.data.comments

import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Parses UTC timestamps returned by Commentum v2 / Supabase and formats them
 * in the user's local timezone:
 * - Within 24 hours: "X Hours Y Minutes ago" (e.g., "12 Hours 30 Minutes ago"),
 *   "X Hours ago", "Y Minutes ago", or "Just now".
 * - At or after 24 hours: "dd/MM/yy" in local time (e.g., "14/12/26").
 */
object CommentTimestampFormatter {

    private const val DATE_PREFIX_LENGTH = 10
    private const val TIME_START_INDEX = 11
    private const val HOURS_IN_DAY = 24L
    private const val MINUTES_IN_HOUR = 60L
    private const val EPOCH_MILLIS_THRESHOLD = 100_000_000_000L

    private val DATE_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM/yy", Locale.US)
    private val DATE_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM/yy · HH:mm", Locale.US)

    private val SHORT_OFFSET_REGEX = Regex("""([+-]\d{2})$""")
    private val COMPACT_OFFSET_REGEX = Regex("""([+-]\d{2})(\d{2})$""")
    private val NAIVE_SPACE_DATE_REGEX = Regex("""^\d{4}-\d{2}-\d{2}\s+\d{2}:\d{2}(:\d{2}(\.\d+)?)?$""")
    private val NAIVE_ISO_DATE_REGEX = Regex("""^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(:\d{2}(\.\d+)?)?$""")

    fun parseUtcInstant(rawTimestamp: String?): Instant? {
        val raw = rawTimestamp?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        raw.toLongOrNull()?.let { numeric ->
            return if (numeric >= EPOCH_MILLIS_THRESHOLD) {
                Instant.ofEpochMilli(numeric)
            } else {
                Instant.ofEpochSecond(numeric)
            }
        }
        val normalized = normalizePostgresUtc(raw)
        return runCatching { Instant.parse(normalized) }.getOrNull()
            ?: runCatching { OffsetDateTime.parse(normalized).toInstant() }.getOrNull()
            ?: runCatching { ZonedDateTime.parse(normalized).toInstant() }.getOrNull()
            ?: runCatching {
                LocalDateTime.parse(normalized, DateTimeFormatter.ISO_LOCAL_DATE_TIME)
                    .toInstant(ZoneOffset.UTC)
            }.getOrNull()
    }

    private fun normalizePostgresUtc(raw: String): String {
        var value = raw.trim()
        if (value.length > DATE_PREFIX_LENGTH && value[DATE_PREFIX_LENGTH] == ' ') {
            value = value.substring(0, DATE_PREFIX_LENGTH) + "T" + value.substring(TIME_START_INDEX)
        }
        value = SHORT_OFFSET_REGEX.replace(value) { "${it.groupValues[1]}:00" }
        value = COMPACT_OFFSET_REGEX.replace(value) { "${it.groupValues[1]}:${it.groupValues[2]}" }
        if (NAIVE_ISO_DATE_REGEX.matches(value) || NAIVE_SPACE_DATE_REGEX.matches(value)) {
            value = "${value}Z"
        }
        return value
    }

    fun formatCommentTimestamp(
        rawTimestamp: String?,
        now: Instant = Instant.now(),
        localZone: ZoneId = ZoneId.systemDefault(),
    ): String {
        val createdAt = parseUtcInstant(rawTimestamp) ?: return ""
        val elapsed = Duration.between(createdAt, now)
        if (elapsed.isNegative) {
            return "Just now"
        }
        val totalHours = elapsed.toHours()
        if (totalHours < HOURS_IN_DAY) {
            val remainingMinutes = elapsed.toMinutes() % MINUTES_IN_HOUR
            return when {
                totalHours > 0L && remainingMinutes > 0L -> {
                    "${formatUnit(totalHours, "Hour")} ${formatUnit(remainingMinutes, "Minute")} ago"
                }
                totalHours > 0L -> "${formatUnit(totalHours, "Hour")} ago"
                remainingMinutes > 0L -> "${formatUnit(remainingMinutes, "Minute")} ago"
                else -> "Just now"
            }
        }
        return createdAt.atZone(localZone).format(DATE_FORMATTER)
    }

    fun formatLocalDate(
        rawTimestamp: String?,
        localZone: ZoneId = ZoneId.systemDefault(),
    ): String {
        val instant = parseUtcInstant(rawTimestamp) ?: return ""
        return instant.atZone(localZone).format(DATE_FORMATTER)
    }

    fun formatLocalDateTime(
        rawTimestamp: String?,
        localZone: ZoneId = ZoneId.systemDefault(),
    ): String {
        val instant = parseUtcInstant(rawTimestamp) ?: return ""
        return instant.atZone(localZone).format(DATE_TIME_FORMATTER)
    }

    private fun formatUnit(count: Long, singular: String): String {
        return if (count == 1L) "1 $singular" else "$count ${singular}s"
    }
}

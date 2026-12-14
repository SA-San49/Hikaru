package eu.kanade.tachiyomi.data.comments

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.ZoneId

class CommentTimestampFormatterTest {

    @Test
    fun `formats timestamps within 24 hours in exact Hours and Minutes ago format`() {
        val now = Instant.parse("2026-12-14T18:00:00Z")

        assertEquals(
            "12 Hours 30 Minutes ago",
            CommentTimestampFormatter.formatCommentTimestamp(
                rawTimestamp = "2026-12-14T05:30:00Z",
                now = now,
                localZone = ZoneId.of("UTC"),
            ),
        )
        assertEquals(
            "1 Hour 1 Minute ago",
            CommentTimestampFormatter.formatCommentTimestamp(
                rawTimestamp = "2026-12-14T16:59:00Z",
                now = now,
                localZone = ZoneId.of("UTC"),
            ),
        )
        assertEquals(
            "3 Hours ago",
            CommentTimestampFormatter.formatCommentTimestamp(
                rawTimestamp = "2026-12-14T15:00:00Z",
                now = now,
                localZone = ZoneId.of("UTC"),
            ),
        )
        assertEquals(
            "45 Minutes ago",
            CommentTimestampFormatter.formatCommentTimestamp(
                rawTimestamp = "2026-12-14T17:15:00Z",
                now = now,
                localZone = ZoneId.of("UTC"),
            ),
        )
        assertEquals(
            "Just now",
            CommentTimestampFormatter.formatCommentTimestamp(
                rawTimestamp = "2026-12-14T17:59:45Z",
                now = now,
                localZone = ZoneId.of("UTC"),
            ),
        )
    }

    @Test
    fun `formats timestamps at or older than 24 hours as day month year in user local timezone`() {
        val now = Instant.parse("2026-12-15T18:00:00Z")
        // 2026-12-13T23:30:00Z is 13/12/26 in UTC, but 14/12/26 in Asia/Tokyo (+09:00)
        assertEquals(
            "14/12/26",
            CommentTimestampFormatter.formatCommentTimestamp(
                rawTimestamp = "2026-12-13T23:30:00Z",
                now = now,
                localZone = ZoneId.of("Asia/Tokyo"),
            ),
        )
        assertEquals(
            "13/12/26",
            CommentTimestampFormatter.formatCommentTimestamp(
                rawTimestamp = "2026-12-13T23:30:00Z",
                now = now,
                localZone = ZoneId.of("UTC"),
            ),
        )
    }

    @Test
    fun `parses Postgres and naive UTC timestamp variants cleanly`() {
        val now = Instant.parse("2026-12-14T18:00:00Z")
        assertEquals(
            "2 Hours ago",
            CommentTimestampFormatter.formatCommentTimestamp(
                rawTimestamp = "2026-12-14 16:00:00+00",
                now = now,
                localZone = ZoneId.of("UTC"),
            ),
        )
        assertEquals(
            "2 Hours ago",
            CommentTimestampFormatter.formatCommentTimestamp(
                rawTimestamp = "2026-12-14 16:00:00+0000",
                now = now,
                localZone = ZoneId.of("UTC"),
            ),
        )
        assertEquals(
            "2 Hours ago",
            CommentTimestampFormatter.formatCommentTimestamp(
                rawTimestamp = "2026-12-14 16:00:00",
                now = now,
                localZone = ZoneId.of("UTC"),
            ),
        )
    }
}

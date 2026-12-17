package mihon.feature.airingschedule

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LiveChartScheduleParserTest {

    @Test
    fun `fallback schedule request always selects English titles`() {
        assertEquals("english", LiveChartScheduleRepository.LIVE_CHART_TITLE_LANGUAGE)
    }

    @Test
    fun `parses current LiveChart timeslot and anime-item markup`() {
        val entries = LiveChartScheduleParser.parse(
            html = """
                <div class="lc-timetable-timeslot" data-timestamp="1500">
                    <div class="lc-timetable-anime-block"
                        data-anime-item-id="987"
                        data-anime-item-english-title="Frieren: Beyond Journey's End"
                        data-anime-item-romanized-native-title="Sousou no Frieren"
                        data-anime-item-total-episodes="28">
                        <img class="lc-timetable-anime-block__poster"
                            src="https://u.livechart.me/anime/987/poster_image/small.jpg"
                            srcset="https://u.livechart.me/anime/987/poster_image/small.jpg 1x, https://u.livechart.me/anime/987/poster_image/large.jpg 2x">
                        <a class="lc-timetable-anime-block__title" href="/anime/987">Frieren: Beyond Journey's End</a>
                        <a class="lc-timetable-anime-block__label" href="/anime/987/schedules/6543">
                            EP14 · TV (JP)
                        </a>
                    </div>
                </div>
            """.trimIndent(),
            weekStart = 1000,
            weekEnd = 2000,
        )

        assertEquals(1, entries.size)
        assertEquals(
            AiringScheduleEntry(
                scheduleId = 6543,
                airingAt = 1500,
                episode = 14,
                mediaId = -987,
                titleUserPreferred = "Frieren: Beyond Journey's End",
                titleEnglish = "Frieren: Beyond Journey's End",
                titleRomaji = "Sousou no Frieren",
                coverImageUrl = "https://u.livechart.me/anime/987/poster_image/large.jpg",
                totalEpisodes = 28,
                format = "TV",
                isAdult = false,
            ),
            entries.single(),
        )
    }

    @Test
    fun `filters current LiveChart timeslots outside requested range`() {
        val entries = LiveChartScheduleParser.parse(
            html = """
                <div class="lc-timetable-timeslot" data-timestamp="999">
                    <div class="lc-timetable-anime-block" data-anime-item-id="1" data-anime-item-english-title="Before">
                        <a class="lc-timetable-anime-block__title" href="/anime/1">Before</a>
                        <a class="lc-timetable-anime-block__label" href="/anime/1/schedules/10">EP1 · ONA</a>
                    </div>
                </div>
                <div class="lc-timetable-timeslot" data-timestamp="1500">
                    <div class="lc-timetable-anime-block" data-anime-item-id="2" data-anime-item-english-title="Inside">
                        <a class="lc-timetable-anime-block__title" href="/anime/2">Inside</a>
                        <a class="lc-timetable-anime-block__label" href="/anime/2/schedules/20">EP5 · ONA (JP)</a>
                    </div>
                </div>
                <div class="lc-timetable-timeslot" data-timestamp="2000">
                    <div class="lc-timetable-anime-block" data-anime-item-id="3" data-anime-item-english-title="Boundary">
                        <a class="lc-timetable-anime-block__title" href="/anime/3">Boundary</a>
                        <a class="lc-timetable-anime-block__label" href="/anime/3/schedules/30">EP2 · TV</a>
                    </div>
                </div>
            """.trimIndent(),
            weekStart = 1000,
            weekEnd = 2000,
        )

        assertEquals(1, entries.size)
        assertEquals("Inside", entries.single().titleUserPreferred)
        assertEquals("ONA", entries.single().format)
        assertEquals(5, entries.single().episode)
    }

    @Test
    fun `parses schedule blocks into the shared airing model`() {
        val entries = LiveChartScheduleParser.parse(
            html = """
                <div class="lc-timetable-anime-block"
                    data-schedule-anime-id="123"
                    data-schedule-anime-title="Example Anime"
                    data-schedule-anime-release-date-value="1500"
                    data-schedule-anime-total-episodes-value="24">
                    <img data-schedule-anime-target="poster" src="/posters/example.jpg">
                    <a class="lc-tt-anime-title" title="Example Anime" href="/anime/123">Example Anime</a>
                    <a class="lc-tt-release-label" href="/anime/123/schedules/456">
                        <span class="font-medium">EP12</span> · TV (JP)
                    </a>
                </div>
            """.trimIndent(),
            weekStart = 1000,
            weekEnd = 2000,
        )

        assertEquals(1, entries.size)
        assertEquals(
            AiringScheduleEntry(
                scheduleId = 456,
                airingAt = 1500,
                episode = 12,
                mediaId = -123,
                titleUserPreferred = "Example Anime",
                titleEnglish = "Example Anime",
                titleRomaji = "Example Anime",
                coverImageUrl = "https://www.livechart.me/posters/example.jpg",
                totalEpisodes = 24,
            ),
            entries.single(),
        )
    }

    @Test
    fun `filters entries outside requested week and keeps entries without episode metadata`() {
        val entries = LiveChartScheduleParser.parse(
            html = """
                <div class="lc-timetable-anime-block"
                    data-schedule-anime-id="1"
                    data-schedule-anime-title="Before"
                    data-schedule-anime-release-date-value="999">
                    <a class="lc-tt-release-label" href="/anime/1/schedules/10">EP1</a>
                </div>
                <div class="lc-timetable-anime-block"
                    data-schedule-anime-id="2"
                    data-schedule-anime-title="Movie Event"
                    data-schedule-anime-release-date-value="1500">
                    <a class="lc-tt-release-label" href="/anime/2/schedules/20">Movie · TV (JP)</a>
                </div>
                <div class="lc-timetable-anime-block"
                    data-schedule-anime-id="3"
                    data-schedule-anime-title="After"
                    data-schedule-anime-release-date-value="2001">
                    <a class="lc-tt-release-label" href="/anime/3/schedules/30">EP2</a>
                </div>
            """.trimIndent(),
            weekStart = 1000,
            weekEnd = 2000,
        )

        assertEquals(1, entries.size)
        assertEquals("Movie Event", entries.single().titleUserPreferred)
        assertEquals(0, entries.single().episode)
        assertTrue(entries.single().mediaId < 0)
    }

    @Test
    fun `excludes the exclusive next-week boundary`() {
        val entries = LiveChartScheduleParser.parse(
            html = """
                <div class="lc-timetable-anime-block"
                    data-schedule-anime-id="1"
                    data-schedule-anime-title="Next Week"
                    data-schedule-anime-release-date-value="2000">
                    <a class="lc-tt-release-label" href="/anime/1/schedules/10">EP1</a>
                </div>
            """.trimIndent(),
            weekStart = 1000,
            weekEnd = 2000,
        )

        assertTrue(entries.isEmpty())
    }

    @Test
    fun `parses highest density srcset poster and handles large uncapped schedules`() {
        val blocks = (1..600).joinToString("\n") { idx ->
            """
            <div class="lc-timetable-anime-block" data-anime-item-id="$idx" data-anime-item-english-title="Show $idx">
                <img class="lc-timetable-anime-block__poster"
                    src="https://u.livechart.me/anime/$idx/small.jpg"
                    srcset="https://u.livechart.me/anime/$idx/1x.jpg 1x,
                            https://u.livechart.me/anime/$idx/2x.jpg 2x,
                            https://u.livechart.me/anime/$idx/3x.jpg 3x">
                <a class="lc-timetable-anime-block__title" href="/anime/$idx">Show $idx</a>
                <a class="lc-timetable-anime-block__label" href="/anime/$idx/schedules/${10000 + idx}">EP1 · TV</a>
            </div>
            """.trimIndent()
        }
        val entries = LiveChartScheduleParser.parse(
            html = "<div class=\"lc-timetable-timeslot\" data-timestamp=\"1500\">$blocks</div>",
            weekStart = 1000,
            weekEnd = 2000,
        )
        assertEquals(600, entries.size)
        assertEquals("https://u.livechart.me/anime/1/3x.jpg", entries.first().coverImageUrl)
    }
}

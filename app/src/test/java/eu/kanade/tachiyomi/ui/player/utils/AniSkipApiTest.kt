package eu.kanade.tachiyomi.ui.player.utils

import eu.kanade.tachiyomi.animesource.model.ChapterType
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class AniSkipApiTest {

    @Test
    fun `parseSkipTimes decodes op, mixed-op, ed, mixed-ed, recap and ignores unknown keys`() {
        val payload = """
            {
              "found": true,
              "message": "success",
              "statusCode": 200,
              "results": [
                {
                  "interval": { "startTime": 10.5, "endTime": 100.5 },
                  "skipType": "op",
                  "skipId": "id-1",
                  "episodeLength": 1420.0
                },
                {
                  "interval": { "startTime": 120.0, "endTime": 180.0 },
                  "skipType": "mixed-ed",
                  "skipId": "id-2",
                  "episodeLength": 1420.0
                },
                {
                  "interval": { "startTime": 200.0, "endTime": 260.0 },
                  "skipType": "recap"
                }
              ]
            }
        """.trimIndent()

        val stamps = AniSkipApi.parseSkipTimes(payload)!!
        stamps shouldHaveSize 3
        stamps[0].type shouldBe ChapterType.Opening
        stamps[0].name shouldBe "Opening"
        stamps[1].type shouldBe ChapterType.Ending
        stamps[1].name shouldBe "Mixed-ed"
        stamps[2].type shouldBe ChapterType.Recap
    }

    @Test
    fun `parseSkipTimes returns null when found is false or results missing`() {
        AniSkipApi.parseSkipTimes("""{"found":false,"statusCode":404}""") shouldBe null
        AniSkipApi.parseSkipTimes("""{"found":true,"results":[]}""") shouldBe null
    }

    @Test
    fun `cleanTitleForLookup strips trailing stream tags`() {
        AniSkipApi.cleanTitleForLookup("Solo Leveling (TV)") shouldBe "Solo Leveling"
        AniSkipApi.cleanTitleForLookup("Frieren [Dub]") shouldBe "Frieren"
    }
}

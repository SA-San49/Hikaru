package mihon.feature.miniagent

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore

class MiniAgentTests {

    @Test
    fun `mood detector identifies key emotional cues`() {
        assertEquals(MiniAgentMood.PLAYFUL, MiniAgentMoodDetector.detect("haha you're so cheeky bro ;)"))
        assertEquals(MiniAgentMood.TIRED, MiniAgentMoodDetector.detect("I'm exhausted after a long day"))
        assertEquals(MiniAgentMood.FRUSTRATED, MiniAgentMoodDetector.detect("ugh this keeps crashing"))
        assertEquals(MiniAgentMood.STRESSED, MiniAgentMoodDetector.detect("feeling really stressed today"))
        assertEquals(MiniAgentMood.CURIOUS, MiniAgentMoodDetector.detect("Compare Frieren and Violet Evergarden?"))
        assertEquals(MiniAgentMood.FOCUSED, MiniAgentMoodDetector.detect("open schedule"))
    }

    @Test
    fun `memory store dedupes caps and deletes cleanly`() {
        val store = MiniAgentMemoryStore(InMemoryPreferenceStore())
        val first = store.remember("favorite_genre", "Thriller", MiniAgentMemoryCategory.TASTE)
        val updated = store.remember("Favorite_Genre", "Sci-Fi", MiniAgentMemoryCategory.TASTE)
        assertEquals(first.id, updated.id)
        assertEquals(1, store.getAll().size)
        assertEquals("Sci-Fi", store.getAll().first().value)

        for (i in 1..40) {
            store.remember("pref_$i", "val_$i")
        }
        assertEquals(32, store.getAll().size)

        assertTrue(store.forgetById(store.getAll().first().id))
        assertEquals(31, store.getAll().size)

        store.clearAll()
        assertTrue(store.getAll().isEmpty())
    }

    @Test
    fun `response parser extracts valid tool call and strips tags`() {
        val raw = """Let me check. <tool_call>{"name":"get_unfinished_anime","arguments":{"limit":5}}</tool_call>"""
        val call = MiniAgentResponseParser.extractToolCall(raw)
        assertNotNull(call)
        assertEquals("get_unfinished_anime", call?.name)
        assertEquals("5", call?.arguments?.get("limit")?.toString())
        assertEquals("Let me check.", MiniAgentResponseParser.stripToolTags(raw))

        val speech = MiniAgentResponseParser.sanitizeForSpeech(
            """**Nice pick!** Check [Frieren](https://example.com) <tool_call>{"name":"noop","arguments":{}}</tool_call>""",
        )
        assertEquals("Nice pick! Check Frieren", speech)
        assertNull(MiniAgentResponseParser.extractToolCall("Just chatting normally."))
    }

    @Test
    fun `prompt builder includes mood memory and only available tools`() {
        val prompt = MiniAgentPromptBuilder.buildSystemPrompt(
            mood = MiniAgentMood.PLAYFUL,
            moodAware = true,
            playfulLevel = 80,
            memoryEnabled = true,
            memoryBlock = "- [taste] genre: Cyberpunk",
            toolsDescription = "- get_unfinished_anime({}): list unfinished",
            voiceMode = true,
            displayName = "San",
        )
        assertTrue(prompt.contains("Playful"))
        assertTrue(prompt.contains("Cyberpunk"))
        assertTrue(prompt.contains("get_unfinished_anime"))
        assertTrue(prompt.contains("VOICE"))
        assertTrue(prompt.contains("San"))
    }

    @Test
    fun `tool registry respects availability and confirmation metadata`() = runBlocking {
        val registry = MiniAgentToolRegistry()
        var available = false
        registry.register(
            object : MiniAgentTool {
                override val name = "dynamic_tool"
                override val description = "test tool"
                override val parametersHint = "{}"
                override val requiresConfirmation = true
                override fun isAvailable() = available
                override suspend fun execute(arguments: JsonObject) =
                    MiniAgentToolResult(name, true, "done", "ok:${arguments["x"]}")
            },
        )
        assertFalse(registry.discoverAvailable().any { it.name == "dynamic_tool" })
        val missing = registry.execute("dynamic_tool", JsonObject(emptyMap()))
        assertFalse(missing.success)

        available = true
        val tool = registry.find("dynamic_tool")
        assertNotNull(tool)
        assertTrue(tool!!.requiresConfirmation)
        val ok = registry.execute("dynamic_tool", JsonObject(mapOf("x" to JsonPrimitive("1"))))
        assertTrue(ok.success)
        assertEquals("ok:\"1\"", ok.payload)
    }

    @Test
    fun `parser handles fenced json tool call and streaming prefix guard`() {
        val fenced = "<tool_call>\n```json\n{\"name\":\"update_setting\",\"arguments\":{\"key\":\"incognito_mode\",\"enabled\":\"true\"}}\n```\n</tool_call>"
        val call = MiniAgentResponseParser.extractToolCall(fenced)
        assertNotNull(call)
        assertEquals("update_setting", call?.name)
        assertTrue(MiniAgentResponseParser.isPotentialToolCallPrefix("<tool_c"))
        assertTrue(MiniAgentResponseParser.isPotentialToolCallPrefix("  <tool_call>{"))
        assertFalse(MiniAgentResponseParser.isPotentialToolCallPrefix("That episode was peak."))
    }

    @Test
    fun `memory store shared returns same instance`() {
        val store = InMemoryPreferenceStore()
        val a = MiniAgentMemoryStore.shared(store)
        val b = MiniAgentMemoryStore.shared(store)
        assertTrue(a === b)
    }
}

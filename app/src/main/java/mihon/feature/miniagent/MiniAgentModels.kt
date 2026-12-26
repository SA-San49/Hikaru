package mihon.feature.miniagent

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * High-level mood inferred locally on-device from the user's recent phrasing.
 * Never uploaded or persisted unless the user explicitly asks to remember something.
 */
enum class MiniAgentMood(val label: String, val toneHint: String) {
    CALM(
        label = "Calm",
        toneHint = "Keep your tone steady, clear, and relaxed.",
    ),
    PLAYFUL(
        label = "Playful",
        toneHint = "Match the light energy with subtle dry humor or a playful spark—never cringe or over the top.",
    ),
    HAPPY(
        label = "Upbeat",
        toneHint = "Acknowledge the good vibe warmly and concisely without sounding fake.",
    ),
    CURIOUS(
        label = "Curious",
        toneHint = "Be sharp, insightful, and engaging; connect related anime or details when helpful.",
    ),
    FOCUSED(
        label = "Focused",
        toneHint = "Stay crisp, direct, and efficient. Cut fluff and execute quickly.",
    ),
    TIRED(
        label = "Tired",
        toneHint = "Be gentle, brief, and low-effort to read. Suggest cozy or easy picks if relevant.",
    ),
    STRESSED(
        label = "Stressed",
        toneHint = "Be grounding, empathetic, and calm. Help simplify instead of piling on extra tasks.",
    ),
    FRUSTRATED(
        label = "Frustrated",
        toneHint = "Validate briefly without being patronizing, then focus straight on fixing the issue.",
    ),
}

/**
 * Visual state driving the 2D headphone orb's facial expression, glow, and motion.
 */
enum class MiniAgentOrbState {
    IDLE,
    LISTENING,
    THINKING,
    SPEAKING,
    PLAYFUL,
    EMPATHETIC,
    SLEEPY,
    ERROR,
}

enum class MiniAgentMode(val key: String, val label: String) {
    TEXT("text", "Text"),
    VOICE("voice", "Voice"),
    ;

    companion object {
        fun fromKey(raw: String): MiniAgentMode =
            entries.firstOrNull { it.key.equals(raw, ignoreCase = true) } ?: TEXT
    }
}

enum class MiniAgentOrbSize(val key: String, val label: String, val dpSize: Float) {
    SMALL("small", "Small", 54f),
    MEDIUM("medium", "Medium", 64f),
    LARGE("large", "Large", 76f),
    ;

    companion object {
        fun fromKey(raw: String): MiniAgentOrbSize =
            entries.firstOrNull { it.key.equals(raw, ignoreCase = true) } ?: MEDIUM
    }
}

enum class MiniAgentMemoryCategory(val key: String, val label: String) {
    PREFERENCE("preference", "Preference"),
    TASTE("taste", "Anime Taste"),
    CONTEXT("context", "Task Context"),
    ;

    companion object {
        fun fromKey(raw: String): MiniAgentMemoryCategory =
            entries.firstOrNull { it.key.equals(raw, ignoreCase = true) } ?: PREFERENCE
    }
}

@Serializable
data class MiniAgentMemoryItem(
    val id: String,
    val key: String,
    val value: String,
    val category: String = MiniAgentMemoryCategory.PREFERENCE.key,
    val updatedAt: Long = System.currentTimeMillis(),
)

data class MiniAgentToolCall(
    val name: String,
    val arguments: JsonObject,
)

data class MiniAgentToolResult(
    val toolName: String,
    val success: Boolean,
    val summary: String,
    val payload: String,
)

data class MiniAgentPendingAction(
    val id: String,
    val toolName: String,
    val title: String,
    val summary: String,
    val arguments: JsonObject,
)

data class MiniAgentMessage(
    val id: String,
    val isUser: Boolean,
    val text: String,
    val timestamp: Long = System.currentTimeMillis(),
    val mood: MiniAgentMood = MiniAgentMood.CALM,
    val toolBadges: List<String> = emptyList(),
    val isError: Boolean = false,
)

/**
 * Contract for dynamically discoverable capabilities inside Hikaru Mini Agent.
 * New app features can register an implementation without rewriting the system prompt.
 */
interface MiniAgentTool {
    val name: String
    val description: String
    val parametersHint: String
    val requiresConfirmation: Boolean get() = false

    fun isAvailable(): Boolean = true

    fun confirmationTitle(arguments: JsonObject): String = "Allow $name?"

    fun confirmationSummary(arguments: JsonObject): String = description

    suspend fun execute(arguments: JsonObject): MiniAgentToolResult
}

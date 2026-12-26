package mihon.feature.miniagent

/**
 * Lightweight on-device mood inference using phrasing cues.
 * Runs locally with zero network calls and zero extra API usage.
 */
object MiniAgentMoodDetector {

    private val frustratedWords = setOf(
        "broken", "crash", "crashed", "crashing", "bug", "error", "annoying", "hate",
        "stupid", "useless", "ugh", "wtf", "stuck", "failed", "failing", "not working",
        "doesn't work", "doesnt work", "frustrated", "angry", "mad", "sucks", "terrible",
    )

    private val stressedWords = setOf(
        "stressed", "overwhelmed", "anxious", "anxiety", "worried", "panic", "rough day",
        "bad day", "hard day", "sad", "depressed", "lonely", "heartbroken", "down",
        "upset", "crying", "hurt",
    )

    private val tiredWords = setOf(
        "tired", "sleepy", "exhausted", "drained", "bored", "burnt out", "burnout",
        "late night", "cant sleep", "can't sleep", "zzz", "exhausting", "long day",
    )

    private val playfulWords = setOf(
        "haha", "hehe", "lol", "lmao", "rofl", "bro", "bestie", "tease", "roast",
        "cheeky", "naughty", "funny", "meme", "jk", "kidding", "wink", "vibe",
        "spill", "drama", "waifu", "husbando", "ship",
    )

    private val happyWords = setOf(
        "awesome", "amazing", "great", "love", "loved", "excited", "hyped", "hype",
        "yay", "peak", "fire", "goated", "masterpiece", "so good", "happy", "glad",
        "nice", "sweet", "perfect", "thanks", "thank you",
    )

    private val curiousWords = setOf(
        "why", "how", "what", "who", "when", "explain", "compare", "recommend",
        "theory", "lore", "quiz", "meaning", "difference", "worth watching", "similar",
        "which", "best", "should i",
    )

    private val focusedWords = setOf(
        "open ", "go to ", "switch to ", "navigate", "enable ", "disable ", "turn on",
        "turn off", "find ", "search ", "list ", "check ", "stats", "schedule",
        "unfinished", "history", "forget ", "remember ", "set ",
    )

    fun detect(text: String, previousMood: MiniAgentMood = MiniAgentMood.CALM): MiniAgentMood {
        val cleaned = text.trim().lowercase()
        if (cleaned.isEmpty()) return previousMood

        return when {
            containsAny(cleaned, stressedWords) -> MiniAgentMood.STRESSED
            containsAny(cleaned, frustratedWords) -> MiniAgentMood.FRUSTRATED
            containsAny(cleaned, tiredWords) -> MiniAgentMood.TIRED
            containsAny(cleaned, playfulWords) || cleaned.contains(";)") || cleaned.contains(":p") ->
                MiniAgentMood.PLAYFUL
            containsAny(cleaned, happyWords) || cleaned.count { it == '!' } >= 2 ->
                MiniAgentMood.HAPPY
            containsAny(cleaned, focusedWords) && cleaned.length < 70 ->
                MiniAgentMood.FOCUSED
            cleaned.endsWith("?") || containsAny(cleaned, curiousWords) ->
                MiniAgentMood.CURIOUS
            else -> MiniAgentMood.CALM
        }
    }

    fun orbStateForMood(mood: MiniAgentMood, playfulLevel: Int): MiniAgentOrbState = when (mood) {
        MiniAgentMood.PLAYFUL -> MiniAgentOrbState.PLAYFUL
        MiniAgentMood.HAPPY -> if (playfulLevel >= 55) MiniAgentOrbState.PLAYFUL else MiniAgentOrbState.IDLE
        MiniAgentMood.STRESSED, MiniAgentMood.FRUSTRATED, MiniAgentMood.TIRED ->
            MiniAgentOrbState.EMPATHETIC
        MiniAgentMood.CURIOUS, MiniAgentMood.FOCUSED, MiniAgentMood.CALM ->
            MiniAgentOrbState.IDLE
    }

    private fun containsAny(text: String, phrases: Set<String>): Boolean =
        phrases.any { phrase ->
            if (phrase.contains(' ') || phrase.endsWith(" ")) {
                text.contains(phrase)
            } else {
                Regex("""\b${Regex.escape(phrase)}\b""").containsMatchIn(text)
            }
        }
}

package mihon.feature.miniagent

import android.content.Context
import eu.kanade.domain.ai.AiPreferences
import eu.kanade.domain.base.BasePreferences
import eu.kanade.tachiyomi.animesource.model.SAnime
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import mihon.feature.airingschedule.ScheduleDataRefreshWorker
import mihon.feature.airingschedule.SchedulePreferences
import mihon.feature.announcements.AnnouncementsPreferences
import mihon.feature.announcements.AnnouncementsRepository
import tachiyomi.domain.anime.interactor.GetLibraryAnime
import tachiyomi.domain.history.interactor.GetHistory
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class MiniAgentToolRegistry {
    private val tools = ConcurrentHashMap<String, MiniAgentTool>()

    fun register(tool: MiniAgentTool) {
        tools[tool.name] = tool
    }

    fun unregister(name: String) {
        tools.remove(name)
    }

    fun discoverAvailable(): List<MiniAgentTool> =
        tools.values.filter { it.isAvailable() }.sortedBy { it.name }

    fun find(name: String): MiniAgentTool? =
        tools[name]?.takeIf { it.isAvailable() }

    fun describeForPrompt(): String =
        discoverAvailable().joinToString("\n") { tool ->
            val confirm = if (tool.requiresConfirmation) " [requires user confirmation]" else ""
            "- ${tool.name}(${tool.parametersHint}): ${tool.description}$confirm"
        }

    suspend fun execute(name: String, arguments: JsonObject): MiniAgentToolResult {
        val tool = find(name) ?: return MiniAgentToolResult(
            toolName = name,
            success = false,
            summary = "Unavailable tool",
            payload = "Tool '$name' is not available or disabled in Settings → AI → Mini Agent.",
        )
        return runCatching { tool.execute(arguments) }.getOrElse { err ->
            MiniAgentToolResult(
                toolName = name,
                success = false,
                summary = "Tool error",
                payload = "Failed to run '$name': ${err.message ?: err.javaClass.simpleName}",
            )
        }
    }
}

private fun JsonObject.str(key: String): String =
    this[key]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()

private fun JsonObject.intVal(key: String, default: Int): Int {
    val prim = this[key]?.jsonPrimitive ?: return default
    return prim.intOrNull ?: prim.contentOrNull?.trim()?.toIntOrNull() ?: default
}

private fun JsonObject.boolVal(key: String): Boolean? {
    val prim = this[key]?.jsonPrimitive ?: return null
    prim.booleanOrNull?.let { return it }
    return when (prim.contentOrNull?.trim()?.lowercase()) {
        "true", "1", "yes", "on" -> true
        "false", "0", "no", "off" -> false
        else -> null
    }
}

fun registerDefaultMiniAgentTools(
    registry: MiniAgentToolRegistry,
    context: Context,
    aiPreferences: AiPreferences,
    basePreferences: BasePreferences,
    schedulePreferences: SchedulePreferences,
    announcementsPreferences: AnnouncementsPreferences,
    getLibraryAnime: GetLibraryAnime,
    getHistory: GetHistory,
    memoryStore: MiniAgentMemoryStore,
    onNavigate: suspend (route: String) -> Boolean,
) {
    registry.register(
        object : MiniAgentTool {
            override val name = "search_library"
            override val description = "Search the user's anime library by title or genre."
            override val parametersHint = """{"query": "text", "limit": 10}"""
            override fun isAvailable() = aiPreferences.aiAssistantLibrary().get() && aiPreferences.miniAgentAllowLibraryTools().get()
            override suspend fun execute(arguments: JsonObject): MiniAgentToolResult {
                val query = arguments.str("query").lowercase()
                val limit = arguments.intVal("limit", 10).coerceIn(1, 20)
                val matches = getLibraryAnime.await().filter { entry ->
                    query.isEmpty() ||
                        entry.anime.title.lowercase().contains(query) ||
                        entry.anime.genre.orEmpty().any { it.lowercase().contains(query) }
                }.take(limit)
                val payload = if (matches.isEmpty()) {
                    "No matching anime found in library."
                } else {
                    matches.joinToString("\n") { item ->
                        "- ${item.anime.title} | ${item.seenCount}/${item.totalEpisodes} ep | ${statusLabel(item.anime.status)}"
                    }
                }
                return MiniAgentToolResult(name, true, "Checked Library (${matches.size} found)", payload)
            }
        },
    )

    registry.register(
        object : MiniAgentTool {
            override val name = "get_unfinished_anime"
            override val description = "List started or unwatched anime in the user's library."
            override val parametersHint = """{"limit": 10}"""
            override fun isAvailable() = aiPreferences.aiAssistantLibrary().get() && aiPreferences.miniAgentAllowLibraryTools().get()
            override suspend fun execute(arguments: JsonObject): MiniAgentToolResult {
                val limit = arguments.intVal("limit", 10).coerceIn(1, 20)
                val unfinished = getLibraryAnime.await()
                    .filter { it.unseenCount > 0 || it.totalEpisodes == 0L }
                    .sortedByDescending { it.lastSeen }
                    .take(limit)
                val payload = if (unfinished.isEmpty()) {
                    "Every tracked library anime is caught up."
                } else {
                    unfinished.joinToString("\n") { item ->
                        "- ${item.anime.title} | watched ${item.seenCount}/${item.totalEpisodes} (${item.unseenCount} left)"
                    }
                }
                return MiniAgentToolResult(name, true, "Checked Unfinished (${unfinished.size})", payload)
            }
        },
    )

    registry.register(
        object : MiniAgentTool {
            override val name = "get_library_stats"
            override val description = "Return counts for total, started, completed, and unwatched anime."
            override val parametersHint = "{}"
            override fun isAvailable() = aiPreferences.aiAssistantLibrary().get() && aiPreferences.miniAgentAllowLibraryTools().get()
            override suspend fun execute(arguments: JsonObject): MiniAgentToolResult {
                val all = getLibraryAnime.await()
                val completed = all.count { it.totalEpisodes > 0 && it.seenCount >= it.totalEpisodes }
                val started = all.count { it.seenCount > 0 && it.unseenCount > 0 }
                val unwatched = all.count { it.seenCount == 0L }
                val payload = "Total: ${all.size}, In progress: $started, Caught up: $completed, Unwatched: $unwatched"
                return MiniAgentToolResult(name, true, "Library Stats", payload)
            }
        },
    )

    registry.register(
        object : MiniAgentTool {
            override val name = "get_watch_history"
            override val description = "List recently watched episodes from watch history."
            override val parametersHint = """{"limit": 10}"""
            override fun isAvailable() = aiPreferences.miniAgentAllowLibraryTools().get()
            override suspend fun execute(arguments: JsonObject): MiniAgentToolResult {
                val limit = arguments.intVal("limit", 10).coerceIn(1, 20)
                val history = getHistory.awaitRecent(limit)
                val payload = if (history.isEmpty()) {
                    "Watch history is empty."
                } else {
                    history.joinToString("\n") { h ->
                        val ep = if (h.episodeNumber % 1.0 == 0.0) h.episodeNumber.toInt().toString() else h.episodeNumber.toString()
                        "- ${h.title} | Ep $ep"
                    }
                }
                return MiniAgentToolResult(name, true, "Checked History (${history.size})", payload)
            }
        },
    )

    registry.register(
        object : MiniAgentTool {
            override val name = "get_airing_schedule"
            override val description = "Read upcoming airing episodes from the local schedule cache."
            override val parametersHint = """{"limit": 10}"""
            override fun isAvailable() = aiPreferences.miniAgentAllowScheduleTools().get()
            override suspend fun execute(arguments: JsonObject): MiniAgentToolResult {
                val limit = arguments.intVal("limit", 10).coerceIn(1, 20)
                val cache = ScheduleDataRefreshWorker.readCache(context)
                    ?: return MiniAgentToolResult(name, false, "Schedule empty", "No cached schedule yet. Open Schedule and refresh first.")
                val includeAdult = schedulePreferences.showAdultContent().get()
                val nowSec = System.currentTimeMillis() / 1000L
                val lang = runCatching {
                    SchedulePreferences.TitleLanguage.valueOf(cache.titleLanguage.orEmpty())
                }.getOrDefault(SchedulePreferences.TitleLanguage.USER_PREFERRED)
                val fmt = DateTimeFormatter.ofPattern("EEE HH:mm", Locale.getDefault())
                val items = cache.entries.asSequence()
                    .filter { it.airingAt >= nowSec }
                    .filter { includeAdult || !it.isAdult }
                    .sortedBy { it.airingAt }
                    .take(limit)
                    .toList()
                val payload = if (items.isEmpty()) {
                    "No upcoming cached episodes."
                } else {
                    items.joinToString("\n") { e ->
                        val time = fmt.format(Instant.ofEpochSecond(e.airingAt).atZone(ZoneId.systemDefault()))
                        "- ${e.displayTitle(lang)} | Ep ${e.episode} | $time"
                    }
                }
                return MiniAgentToolResult(name, true, "Checked Schedule (${items.size})", payload)
            }
        },
    )

    registry.register(
        object : MiniAgentTool {
            override val name = "get_announcements"
            override val description = "Read upcoming anime announcements from the local cache."
            override val parametersHint = """{"query": "optional", "limit": 8}"""
            override fun isAvailable() = aiPreferences.miniAgentAllowScheduleTools().get()
            override suspend fun execute(arguments: JsonObject): MiniAgentToolResult {
                val query = arguments.str("query").lowercase()
                val limit = arguments.intVal("limit", 8).coerceIn(1, 15)
                val includeAdult = announcementsPreferences.includeAdult().get()
                val repo = AnnouncementsRepository(context = context)
                val items = repo.getCached().orEmpty()
                    .filter { includeAdult || !it.isAdult }
                    .filter { query.isEmpty() || it.title.lowercase().contains(query) }
                    .take(limit)
                val payload = if (items.isEmpty()) {
                    "No matching cached announcements yet. Open Browse → Announcements to load them."
                } else {
                    items.joinToString("\n") { a ->
                        val meta = listOfNotNull(a.format, a.season, a.expectedYear?.toString()).joinToString(" ")
                        "- ${a.title}" + if (meta.isNotBlank()) " ($meta)" else ""
                    }
                }
                return MiniAgentToolResult(name, true, "Checked Announcements (${items.size})", payload)
            }
        },
    )

    registry.register(
        object : MiniAgentTool {
            override val name = "navigate_to"
            override val description = "Open a supported screen: library, history, schedule, browse, updates, more, settings, ai_settings, ai_assistant."
            override val parametersHint = """{"screen": "schedule"}"""
            override fun isAvailable() = aiPreferences.miniAgentAllowControlTools().get()
            override suspend fun execute(arguments: JsonObject): MiniAgentToolResult {
                val screen = arguments.str("screen").lowercase()
                val ok = onNavigate(screen)
                return if (ok) {
                    MiniAgentToolResult(name, true, "Opened $screen", "Navigated to $screen.")
                } else {
                    MiniAgentToolResult(name, false, "Unknown screen", "Supported screens: library, history, schedule, browse, updates, more, settings, ai_settings, ai_assistant.")
                }
            }
        },
    )

    registry.register(
        object : MiniAgentTool {
            override val name = "update_setting"
            override val description = "Toggle a safe setting: incognito_mode, downloaded_only, show_adult_schedule, show_adult_announcements, mini_agent_speak_replies, mini_agent_mood_aware."
            override val parametersHint = """{"key": "incognito_mode", "enabled": true}"""
            override val requiresConfirmation = true
            override fun isAvailable() = aiPreferences.miniAgentAllowControlTools().get()
            override fun confirmationTitle(arguments: JsonObject): String {
                val key = arguments.str("key").replace('_', ' ')
                return "Change \"$key\"?"
            }
            override fun confirmationSummary(arguments: JsonObject): String {
                val key = arguments.str("key")
                val enabled = arguments.boolVal("enabled")
                return "Set $key to ${if (enabled == true) "ON" else "OFF"}."
            }
            override suspend fun execute(arguments: JsonObject): MiniAgentToolResult {
                val key = arguments.str("key").lowercase()
                val enabled = arguments.boolVal("enabled")
                    ?: return MiniAgentToolResult(name, false, "Missing value", "Provide boolean 'enabled'.")
                val pref = when (key) {
                    "incognito_mode" -> basePreferences.incognitoMode()
                    "downloaded_only" -> basePreferences.downloadedOnly()
                    "show_adult_schedule" -> schedulePreferences.showAdultContent()
                    "show_adult_announcements" -> announcementsPreferences.includeAdult()
                    "mini_agent_speak_replies" -> aiPreferences.miniAgentSpeakReplies()
                    "mini_agent_mood_aware" -> aiPreferences.miniAgentMoodAware()
                    else -> return MiniAgentToolResult(name, false, "Unsupported setting", "Setting '$key' cannot be changed here.")
                }
                pref.set(enabled)
                return MiniAgentToolResult(name, true, "Updated $key", "Verified: $key is now ${if (enabled) "ON" else "OFF"}.")
            }
        },
    )

    registry.register(
        object : MiniAgentTool {
            override val name = "remember_preference"
            override val description = "Save a short personal preference or anime taste locally (never passwords or secrets)."
            override val parametersHint = """{"key": "favorite_genre", "value": "Psychological thriller", "category": "taste"}"""
            override fun isAvailable() = aiPreferences.miniAgentMemoryEnabled().get()
            override suspend fun execute(arguments: JsonObject): MiniAgentToolResult {
                val key = arguments.str("key")
                val value = arguments.str("value")
                if (key.isEmpty() || value.isEmpty()) {
                    return MiniAgentToolResult(name, false, "Missing fields", "Both key and value are required.")
                }
                val lower = (key + " " + value).lowercase()
                if (lower.contains("password") || lower.contains("api key") || lower.contains("token") || lower.contains("secret")) {
                    return MiniAgentToolResult(name, false, "Blocked for privacy", "Credentials and secrets are never stored in memory.")
                }
                val category = MiniAgentMemoryCategory.fromKey(arguments.str("category"))
                val item = memoryStore.remember(key, value, category)
                return MiniAgentToolResult(name, true, "Saved memory", "Saved locally: ${item.key} = ${item.value}")
            }
        },
    )

    registry.register(
        object : MiniAgentTool {
            override val name = "list_memories"
            override val description = "List saved local Mini Agent preferences."
            override val parametersHint = "{}"
            override fun isAvailable() = aiPreferences.miniAgentMemoryEnabled().get()
            override suspend fun execute(arguments: JsonObject): MiniAgentToolResult {
                val items = memoryStore.getAll()
                val payload = if (items.isEmpty()) {
                    "No saved local memories."
                } else {
                    items.joinToString("\n") { "- ${it.key}: ${it.value} (${it.category})" }
                }
                return MiniAgentToolResult(name, true, "Checked Memories (${items.size})", payload)
            }
        },
    )

    registry.register(
        object : MiniAgentTool {
            override val name = "forget_memory"
            override val description = "Delete a saved local memory by key or keyword."
            override val parametersHint = """{"query": "favorite_genre"}"""
            override val requiresConfirmation = true
            override fun isAvailable() = aiPreferences.miniAgentMemoryEnabled().get()
            override fun confirmationTitle(arguments: JsonObject) = "Forget saved memory?"
            override fun confirmationSummary(arguments: JsonObject) =
                "Remove local memory matching \"${arguments.str("query")}\"."
            override suspend fun execute(arguments: JsonObject): MiniAgentToolResult {
                val removed = memoryStore.forgetByKeyOrQuery(arguments.str("query"))
                return MiniAgentToolResult(name, true, "Deleted $removed memory item(s)", "Removed $removed matching item(s).")
            }
        },
    )
}

private fun statusLabel(status: Long): String = when (status.toInt()) {
    SAnime.ONGOING -> "Ongoing"
    SAnime.COMPLETED -> "Completed"
    SAnime.LICENSED -> "Licensed"
    SAnime.PUBLISHING_FINISHED -> "Finished"
    SAnime.CANCELLED -> "Cancelled"
    SAnime.ON_HIATUS -> "Hiatus"
    else -> "Unknown"
}

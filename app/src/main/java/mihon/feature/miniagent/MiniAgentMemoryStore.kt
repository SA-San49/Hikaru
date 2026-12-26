package mihon.feature.miniagent

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import tachiyomi.core.common.preference.PreferenceStore
import java.util.UUID

/**
 * Privacy-first local-only store for long-term Mini Agent preferences.
 * Temporary session conversation context is kept strictly in memory and never written here.
 */
class MiniAgentMemoryStore(
    private val preferenceStore: PreferenceStore,
    private val json: Json = Json { ignoreUnknownKeys = true },
) {
    private val rawPref = preferenceStore.getString(PREF_KEY, "[]")
    private val _memories = MutableStateFlow(loadFromPrefs())
    val memories: StateFlow<List<MiniAgentMemoryItem>> = _memories.asStateFlow()

    fun getAll(): List<MiniAgentMemoryItem> = _memories.value

    @Synchronized
    fun remember(
        key: String,
        value: String,
        category: MiniAgentMemoryCategory = MiniAgentMemoryCategory.PREFERENCE,
    ): MiniAgentMemoryItem {
        val cleanKey = key.trim().take(MAX_KEY_LENGTH)
        val cleanValue = value.trim().take(MAX_VALUE_LENGTH)
        require(cleanKey.isNotEmpty() && cleanValue.isNotEmpty()) {
            "Memory key and value cannot be empty"
        }

        val normalizedKey = cleanKey.lowercase()
        val current = _memories.value.toMutableList()
        val existingIdx = current.indexOfFirst { it.key.lowercase() == normalizedKey }
        val now = System.currentTimeMillis()
        val item = if (existingIdx >= 0) {
            current[existingIdx].copy(
                key = cleanKey,
                value = cleanValue,
                category = category.key,
                updatedAt = now,
            ).also { current.removeAt(existingIdx) }
        } else {
            MiniAgentMemoryItem(
                id = UUID.randomUUID().toString().take(8),
                key = cleanKey,
                value = cleanValue,
                category = category.key,
                updatedAt = now,
            )
        }
        current.add(0, item)
        val bounded = current.take(MAX_ITEMS)
        persist(bounded)
        return item
    }

    @Synchronized
    fun forgetById(id: String): Boolean {
        val current = _memories.value
        val updated = current.filterNot { it.id == id }
        if (updated.size == current.size) return false
        persist(updated)
        return true
    }

    @Synchronized
    fun forgetByKeyOrQuery(query: String): Int {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return 0
        val current = _memories.value
        val updated = current.filterNot {
            it.id.equals(q, ignoreCase = true) ||
                it.key.lowercase().contains(q) ||
                it.value.lowercase().contains(q)
        }
        val removed = current.size - updated.size
        if (removed > 0) persist(updated)
        return removed
    }

    @Synchronized
    fun clearAll() {
        persist(emptyList())
    }

    fun formatForPrompt(maxChars: Int = 1_200): String {
        val items = _memories.value
        if (items.isEmpty()) return ""
        return buildString {
            for (item in items) {
                val line = "- [${item.category}] ${item.key}: ${item.value}\n"
                if (length + line.length > maxChars) break
                append(line)
            }
        }.trim()
    }

    private fun loadFromPrefs(): List<MiniAgentMemoryItem> {
        val raw = rawPref.get()
        if (raw.isBlank() || raw == "[]") return emptyList()
        return runCatching {
            json.decodeFromString<List<MiniAgentMemoryItem>>(raw)
                .take(MAX_ITEMS)
        }.getOrDefault(emptyList())
    }

    private fun persist(items: List<MiniAgentMemoryItem>) {
        _memories.value = items
        rawPref.set(json.encodeToString(items))
    }

    companion object {
        private const val PREF_KEY = "mini_agent_memories_v1"
        private const val MAX_ITEMS = 32
        private const val MAX_KEY_LENGTH = 60
        private const val MAX_VALUE_LENGTH = 200

        @Volatile
        private var sharedInstance: MiniAgentMemoryStore? = null

        fun shared(preferenceStore: PreferenceStore): MiniAgentMemoryStore {
            return sharedInstance ?: synchronized(this) {
                sharedInstance ?: MiniAgentMemoryStore(preferenceStore).also {
                    sharedInstance = it
                }
            }
        }
    }
}

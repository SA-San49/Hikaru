package eu.kanade.presentation.more.settings.screen

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.Icons
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import mihon.feature.miniagent.MiniAgentMemoryStore
import tachiyomi.core.common.preference.PreferenceStore
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import androidx.compose.runtime.produceState
import eu.kanade.domain.ai.AiPreferences
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.presentation.more.settings.screen.ai.AiAssistantScreen
import eu.kanade.tachiyomi.data.ai.AiManager
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toPersistentMap
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

object SettingsAiScreen : SearchableSettings {

    @ReadOnlyComposable
    @Composable
    override fun getTitleRes() = MR.strings.pref_category_ai

    @Composable
    override fun getPreferences(): List<Preference> {
        val aiPreferences = remember { Injekt.get<AiPreferences>() }
        val navigator = LocalNavigator.currentOrThrow
        val enableAi by aiPreferences.enableAi().collectAsState()

        return if (enableAi) {
            listOf(
                getMainGroup(aiPreferences, navigator),
                getMiniAgentGroup(aiPreferences),
                getAssistantGroup(aiPreferences),
                getStatisticsGroup(aiPreferences),
            )
        } else {
            listOf(
                getMainGroup(aiPreferences, navigator),
            )
        }
    }

    @Composable
    private fun getMainGroup(aiPreferences: AiPreferences, navigator: cafe.adriel.voyager.navigator.Navigator): Preference.PreferenceGroup {
        val aiManager = remember { Injekt.get<AiManager>() }
        val enableAiPref = aiPreferences.enableAi()
        val enableAi by enableAiPref.collectAsState()
        val aiEngine by aiPreferences.aiEngine().collectAsState()

        val geminiKey by aiPreferences.geminiApiKey().collectAsState()
        val deepseekKey by aiPreferences.deepseekApiKey().collectAsState()
        val opencodeKey by aiPreferences.opencodeApiKey().collectAsState()
        val literouterKey by aiPreferences.literouterApiKey().collectAsState()
        val tokenreplyKey by aiPreferences.tokenreplyApiKey().collectAsState()
        val openaiKey by aiPreferences.openaiApiKey().collectAsState()
        val anthropicKey by aiPreferences.anthropicApiKey().collectAsState()
        val openrouterKey by aiPreferences.openrouterApiKey().collectAsState()
        val togetherKey by aiPreferences.togetherApiKey().collectAsState()
        val groqKey by aiPreferences.groqApiKey().collectAsState()

        val activeKey = when (aiEngine) {
            "gemini" -> geminiKey
            "deepseek" -> deepseekKey
            "opencode" -> opencodeKey
            "literouter" -> literouterKey
            "tokenreply" -> tokenreplyKey
            "openai" -> openaiKey
            "anthropic" -> anthropicKey
            "openrouter" -> openrouterKey
            "together" -> togetherKey
            else -> groqKey
        }

        val availableModels by produceState(
            initialValue = emptyList<String>(),
            key1 = aiEngine,
            key2 = activeKey,
        ) {
            value = aiManager.fetchAvailableModels(aiEngine)
        }

        val currentModelPref = when (aiEngine) {
            "gemini" -> aiPreferences.geminiModel()
            "deepseek" -> aiPreferences.deepseekModel()
            "opencode" -> aiPreferences.opencodeModel()
            "literouter" -> aiPreferences.literouterModel()
            "tokenreply" -> aiPreferences.tokenreplyModel()
            "openai" -> aiPreferences.openaiModel()
            "anthropic" -> aiPreferences.anthropicModel()
            "openrouter" -> aiPreferences.openrouterModel()
            "together" -> aiPreferences.togetherModel()
            else -> aiPreferences.groqModel()
        }

        val modelEntries = remember(availableModels) {
            if (availableModels.isNotEmpty()) {
                availableModels.associateWith { it }.toPersistentMap()
            } else {
                persistentMapOf("loading" to "Fetching accessible models...")
            }
        }

        val activeApiKeyPref = when (aiEngine) {
            "gemini" -> aiPreferences.geminiApiKey()
            "deepseek" -> aiPreferences.deepseekApiKey()
            "opencode" -> aiPreferences.opencodeApiKey()
            "literouter" -> aiPreferences.literouterApiKey()
            "tokenreply" -> aiPreferences.tokenreplyApiKey()
            "openai" -> aiPreferences.openaiApiKey()
            "anthropic" -> aiPreferences.anthropicApiKey()
            "openrouter" -> aiPreferences.openrouterApiKey()
            "together" -> aiPreferences.togetherApiKey()
            else -> aiPreferences.groqApiKey()
        }

        val activeApiKeyTitle = when (aiEngine) {
            "gemini" -> stringResource(MR.strings.pref_ai_gemini_api_key)
            "deepseek" -> "DeepSeek API Key"
            "opencode" -> "OpenCode Zen API Key"
            "literouter" -> "LiteRouter API Key"
            "tokenreply" -> "TokenReply API Key"
            "openai" -> "OpenAI API Key"
            "anthropic" -> "Anthropic API Key"
            "openrouter" -> "OpenRouter API Key"
            "together" -> "Together AI API Key"
            else -> "Groq API Key"
        }

        val activeApiKeySubtitle = when (aiEngine) {
            "gemini" -> "Supports multiple comma-separated keys for health rotation"
            "deepseek" -> "Used for official DeepSeek API"
            "opencode" -> "Used for OpenCode Zen endpoint"
            "literouter" -> "Used for LiteRouter endpoint"
            "tokenreply" -> "Used for TokenReply endpoint"
            "openai" -> "Used for GPT-4o / o-series models"
            "anthropic" -> "Used for Claude 3.5 Sonnet / Haiku models"
            "openrouter" -> "Unified access to open & closed models"
            "together" -> "High-performance inference for open-weights models"
            else -> "Used for high-speed inference"
        }

        return Preference.PreferenceGroup(
            title = "AI Configuration",
            preferenceItems = persistentListOf(
                Preference.PreferenceItem.SwitchPreference(
                    pref = enableAiPref,
                    title = "Enable AI Features",
                    subtitle = "Allows smart search, summaries, and diagnostic help",
                ),
                Preference.PreferenceItem.ListPreference(
                    pref = aiPreferences.aiEngine(),
                    title = "AI Model Provider",
                    subtitle = "Choose the active AI service provider",
                    entries = persistentMapOf(
                        "gemini" to "Google Gemini",
                        "deepseek" to "DeepSeek V4 (Official)",
                        "opencode" to "OpenCode Zen",
                        "literouter" to "LiteRouter",
                        "tokenreply" to "TokenReply",
                        "openai" to "OpenAI (ChatGPT)",
                        "anthropic" to "Anthropic (Claude)",
                        "openrouter" to "OpenRouter",
                        "together" to "Together AI",
                        "groq" to "Groq",
                    ),
                    enabled = enableAi,
                ),
                Preference.PreferenceItem.EditTextPreference(
                    pref = activeApiKeyPref,
                    title = activeApiKeyTitle,
                    subtitle = activeApiKeySubtitle,
                    enabled = enableAi,
                ),
                Preference.PreferenceItem.ListPreference(
                    pref = currentModelPref,
                    title = "Accessible Models",
                    subtitle = if (activeKey.isNotBlank()) "Dynamically fetched based on API key permissions" else "Enter API key above to load accessible models",
                    entries = modelEntries,
                    enabled = enableAi,
                ),
                Preference.PreferenceItem.EditTextPreference(
                    pref = currentModelPref,
                    title = "Custom Model Override",
                    subtitle = "Enter custom model tag if not listed in accessible models",
                    enabled = enableAi && aiEngine != "gemini",
                ),
            ),
        )
    }

    @Composable
    private fun getAssistantGroup(aiPreferences: AiPreferences): Preference.PreferenceGroup {
        val enableAi by aiPreferences.enableAi().collectAsState()

        return Preference.PreferenceGroup(
            title = "Diagnostic Assistant",
            enabled = enableAi,
            preferenceItems = persistentListOf(
                Preference.PreferenceItem.SwitchPreference(
                    pref = aiPreferences.enableAiAssistant(),
                    title = "Enable Assistant",
                    subtitle = "Enables conversational diagnostics",
                ),
                Preference.PreferenceItem.SwitchPreference(
                    pref = aiPreferences.aiAssistantLogs(),
                    title = "Ingest Error Logs",
                    subtitle = "Allows the assistant to analyze stack traces",
                ),
                Preference.PreferenceItem.SwitchPreference(
                    pref = aiPreferences.aiAssistantLibrary(),
                    title = "Share Library Context",
                    subtitle = "Send a small summary of your collection when relevant",
                ),
                Preference.PreferenceItem.SwitchPreference(
                    pref = aiPreferences.aiAssistantHistory(),
                    title = "Share Watch History",
                    subtitle = "Send up to 30 recent watched titles when relevant",
                ),
                Preference.PreferenceItem.SwitchPreference(
                    pref = aiPreferences.aiAssistantBrowse(),
                    title = "Share Browse Context",
                    subtitle = "Send visible sources and aggregate recent source activity",
                ),
                Preference.PreferenceItem.SwitchPreference(
                    pref = aiPreferences.aiAssistantSchedule(),
                    title = "Share Airing Schedule",
                    subtitle = "Send upcoming titles from the local schedule cache; it will not refresh online",
                ),
                Preference.PreferenceItem.SwitchPreference(
                    pref = aiPreferences.aiAssistantFeed(),
                    title = "Share Saved Feed Setup",
                    subtitle = "Send feed names and saved-search settings, not live feed results",
                ),
                Preference.PreferenceItem.SwitchPreference(
                    pref = aiPreferences.aiAssistantEverythingMoe(),
                    title = "Extension Community Intelligence",
                    subtitle = "Allows the assistant to use EverythingMoe for mirrors, features, and site health",
                ),
                Preference.PreferenceItem.MultiLineEditTextPreference(
                    pref = aiPreferences.aiSystemPrompt(),
                    title = "Custom System Prompt",
                    subtitle = "Override the default behavioral instructions",
                    canBeBlank = true,
                ),
            ),
        )
    }

    @Composable
    private fun getStatisticsGroup(aiPreferences: AiPreferences): Preference.PreferenceGroup {
        val enableAi by aiPreferences.enableAi().collectAsState()

        return Preference.PreferenceGroup(
            title = "Advanced Analytics",
            enabled = enableAi,
            preferenceItems = persistentListOf(
                Preference.PreferenceItem.SwitchPreference(
                    pref = aiPreferences.enableAiStatistics(),
                    title = "Data Summarization",
                    subtitle = "Generates technical summaries in the Statistics module",
                ),
            ),
        )
    }

    @Composable
    private fun getMiniAgentGroup(aiPreferences: AiPreferences): Preference.PreferenceGroup {
        val enableAi by aiPreferences.enableAi().collectAsState()
        val enableMini by aiPreferences.enableMiniAgent().collectAsState()
        val playfulness by aiPreferences.miniAgentPlayfulness().collectAsState()
        val memoryStore = remember { MiniAgentMemoryStore.shared(Injekt.get<PreferenceStore>()) }
        val memories by memoryStore.memories.collectAsState()
        var showMemoryDialog by androidx.compose.runtime.remember { mutableStateOf(false) }

        if (showMemoryDialog) {
            AlertDialog(
                onDismissRequest = { showMemoryDialog = false },
                title = { Text("Mini Agent Memory (${memories.size})") },
                text = {
                    if (memories.isEmpty()) {
                        Text(
                            text = "No personal preferences saved yet. Everything is stored locally on your device.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 280.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(memories, key = { it.id }) { item ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(item.key, style = MaterialTheme.typography.labelMedium)
                                        Text(
                                            item.value,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    IconButton(onClick = { memoryStore.forgetById(item.id) }) {
                                        Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete")
                                    }
                                }
                            }
                        }
                    }
                },
                dismissButton = {
                    if (memories.isNotEmpty()) {
                        TextButton(onClick = { memoryStore.clearAll() }) {
                            Text("Clear all")
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showMemoryDialog = false }) {
                        Text("Done")
                    }
                },
            )
        }

        val active = enableAi && enableMini
        return Preference.PreferenceGroup(
            title = "Mini Agent",
            enabled = enableAi,
            preferenceItems = persistentListOf(
                Preference.PreferenceItem.SwitchPreference(
                    pref = aiPreferences.enableMiniAgent(),
                    title = "Enable Mini Agent orb",
                    subtitle = "Draggable 2D headphone companion with text & voice modes",
                ),
                Preference.PreferenceItem.ListPreference(
                    pref = aiPreferences.miniAgentDefaultMode(),
                    title = "Default interaction mode",
                    subtitle = "%s",
                    entries = persistentMapOf(
                        "text" to "Text",
                        "voice" to "Voice (speak & listen)",
                    ),
                    enabled = active,
                ),
                Preference.PreferenceItem.SwitchPreference(
                    pref = aiPreferences.miniAgentSpeakReplies(),
                    title = "Speak replies aloud",
                    subtitle = "Use device text-to-speech in Voice mode",
                    enabled = active,
                ),
                Preference.PreferenceItem.SwitchPreference(
                    pref = aiPreferences.miniAgentMoodAware(),
                    title = "Mood awareness",
                    subtitle = "Adapt tone and orb expression locally based on your vibe",
                    enabled = active,
                ),
                Preference.PreferenceItem.SliderPreference(
                    value = playfulness,
                    min = 0,
                    max = 100,
                    title = "Playful & cheeky tone",
                    subtitle = "$playfulness / 100 — balance between calm and cheeky friend energy",
                    enabled = active,
                    onValueChanged = {
                        aiPreferences.miniAgentPlayfulness().set(it)
                        true
                    },
                ),
                Preference.PreferenceItem.ListPreference(
                    pref = aiPreferences.miniAgentOrbSize(),
                    title = "Orb size",
                    subtitle = "%s",
                    entries = persistentMapOf(
                        "small" to "Small",
                        "medium" to "Medium",
                        "large" to "Large",
                    ),
                    enabled = active,
                ),
                Preference.PreferenceItem.SwitchPreference(
                    pref = aiPreferences.miniAgentAllowLibraryTools(),
                    title = "Library & history access",
                    subtitle = "Let Mini Agent inspect your collection and watch history",
                    enabled = active,
                ),
                Preference.PreferenceItem.SwitchPreference(
                    pref = aiPreferences.miniAgentAllowScheduleTools(),
                    title = "Schedule & announcements access",
                    subtitle = "Read cached airing times and upcoming anime notices",
                    enabled = active,
                ),
                Preference.PreferenceItem.SwitchPreference(
                    pref = aiPreferences.miniAgentAllowControlTools(),
                    title = "Navigation & settings controls",
                    subtitle = "Navigate screens and toggle safe settings (always asks first)",
                    enabled = active,
                ),
                Preference.PreferenceItem.SwitchPreference(
                    pref = aiPreferences.miniAgentMemoryEnabled(),
                    title = "Local long-term memory",
                    subtitle = "Remember explicit preferences privately on this device only",
                    enabled = active,
                ),
                Preference.PreferenceItem.TextPreference(
                    title = "Manage saved memories",
                    subtitle = "${memories.size} item(s) saved locally — tap to inspect or delete",
                    enabled = active,
                    onClick = { showMemoryDialog = true },
                ),
                Preference.PreferenceItem.TextPreference(
                    title = "Reset orb position",
                    subtitle = "Snap Mini Agent back to the bottom-right edge",
                    enabled = active,
                    onClick = {
                        aiPreferences.miniAgentOrbSideRight().set(true)
                        aiPreferences.miniAgentOrbYFraction().set(0.68f)
                    },
                ),
            ),
        )
    }
}

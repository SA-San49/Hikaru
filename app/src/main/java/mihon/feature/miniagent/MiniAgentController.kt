package mihon.feature.miniagent

import android.content.Context
import eu.kanade.domain.ai.AiPreferences
import eu.kanade.domain.base.BasePreferences
import eu.kanade.tachiyomi.data.ai.AiManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mihon.feature.airingschedule.SchedulePreferences
import mihon.feature.announcements.AnnouncementsPreferences
import tachiyomi.domain.anime.interactor.GetLibraryAnime
import tachiyomi.domain.history.interactor.GetHistory
import java.util.UUID

/**
 * Coordinates the floating orb state, bounded agentic tool loop,
 * mood/memory context, and voice/text interaction.
 */
class MiniAgentController(
    context: Context,
    private val aiManager: AiManager,
    private val aiPreferences: AiPreferences,
    basePreferences: BasePreferences,
    schedulePreferences: SchedulePreferences,
    announcementsPreferences: AnnouncementsPreferences,
    getLibraryAnime: GetLibraryAnime,
    getHistory: GetHistory,
    val memoryStore: MiniAgentMemoryStore,
    onNavigate: suspend (route: String) -> Boolean,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val voiceController = MiniAgentVoiceController(context)
    val toolRegistry = MiniAgentToolRegistry()

    private val _isPanelOpen = MutableStateFlow(false)
    val isPanelOpen: StateFlow<Boolean> = _isPanelOpen.asStateFlow()

    private val _isHiddenTemporarily = MutableStateFlow(false)
    val isHiddenTemporarily: StateFlow<Boolean> = _isHiddenTemporarily.asStateFlow()

    private val _mode = MutableStateFlow(MiniAgentMode.fromKey(aiPreferences.miniAgentDefaultMode().get()))
    val mode: StateFlow<MiniAgentMode> = _mode.asStateFlow()

    private val _mood = MutableStateFlow(MiniAgentMood.CALM)
    val mood: StateFlow<MiniAgentMood> = _mood.asStateFlow()

    private val _orbState = MutableStateFlow(MiniAgentOrbState.IDLE)
    val orbState: StateFlow<MiniAgentOrbState> = _orbState.asStateFlow()

    private val _messages = MutableStateFlow<List<MiniAgentMessage>>(emptyList())
    val messages: StateFlow<List<MiniAgentMessage>> = _messages.asStateFlow()

    private val _isThinking = MutableStateFlow(false)
    val isThinking: StateFlow<Boolean> = _isThinking.asStateFlow()

    private val _streamingReply = MutableStateFlow("")
    val streamingReply: StateFlow<String> = _streamingReply.asStateFlow()

    private val _pendingAction = MutableStateFlow<MiniAgentPendingAction?>(null)
    val pendingAction: StateFlow<MiniAgentPendingAction?> = _pendingAction.asStateFlow()

    private val _statusHint = MutableStateFlow<String?>(null)
    val statusHint: StateFlow<String?> = _statusHint.asStateFlow()

    private var activeJob: Job? = null
    private var idleSleepJob: Job? = null
    private var pendingBadges: MutableList<String> = mutableListOf()

    init {
        registerDefaultMiniAgentTools(
            registry = toolRegistry,
            context = context,
            aiPreferences = aiPreferences,
            basePreferences = basePreferences,
            schedulePreferences = schedulePreferences,
            announcementsPreferences = announcementsPreferences,
            getLibraryAnime = getLibraryAnime,
            getHistory = getHistory,
            memoryStore = memoryStore,
            onNavigate = onNavigate,
        )

        scope.launch {
            voiceController.isSpeaking.collectLatest { speaking ->
                if (speaking) {
                    _orbState.value = MiniAgentOrbState.SPEAKING
                } else if (!_isThinking.value && !voiceController.isListening.value) {
                    _orbState.value = moodOrbFallback()
                    scheduleSleepTimer()
                }
            }
        }
        scope.launch {
            voiceController.isListening.collectLatest { listening ->
                if (listening) {
                    idleSleepJob?.cancel()
                    _orbState.value = MiniAgentOrbState.LISTENING
                } else if (!_isThinking.value && !voiceController.isSpeaking.value) {
                    _orbState.value = moodOrbFallback()
                    scheduleSleepTimer()
                }
            }
        }
        scheduleSleepTimer()
    }

    fun togglePanel() {
        wakeUp()
        val opening = !_isPanelOpen.value
        _isPanelOpen.value = opening
        if (!opening) {
            voiceController.stopListening()
            scheduleSleepTimer()
        }
    }

    fun closePanel() {
        _isPanelOpen.value = false
        voiceController.stopListening()
        scheduleSleepTimer()
    }

    fun hideTemporarily() {
        closePanel()
        stopAll()
        _isHiddenTemporarily.value = true
    }

    fun reveal() {
        _isHiddenTemporarily.value = false
        wakeUp()
    }

    fun setMode(newMode: MiniAgentMode) {
        wakeUp()
        _mode.value = newMode
        aiPreferences.miniAgentDefaultMode().set(newMode.key)
        if (newMode == MiniAgentMode.TEXT) {
            voiceController.stopListening()
        }
    }

    fun clearConversation() {
        stopAll()
        _messages.value = emptyList()
        _pendingAction.value = null
        _statusHint.value = null
        _mood.value = MiniAgentMood.CALM
        _orbState.value = MiniAgentOrbState.IDLE
    }

    fun stopAll() {
        activeJob?.cancel()
        activeJob = null
        _isThinking.value = false
        _streamingReply.value = ""
        voiceController.stopListening()
        voiceController.stopSpeaking()
        _orbState.value = moodOrbFallback()
        scheduleSleepTimer()
    }

    fun startVoiceCapture() {
        wakeUp()
        _statusHint.value = null
        _mode.value = MiniAgentMode.VOICE
        voiceController.startListening(
            onFinalResult = { spoken -> sendMessage(spoken, spokenInput = true) },
            onError = { err ->
                _statusHint.value = err
                _orbState.value = MiniAgentOrbState.ERROR
            },
        )
    }

    fun sendMessage(rawText: String, spokenInput: Boolean = false) {
        val text = rawText.trim()
        if (text.isEmpty() || _isThinking.value) return
        wakeUp()
        voiceController.stopSpeaking()
        _statusHint.value = null
        _pendingAction.value = null

        val moodAware = aiPreferences.miniAgentMoodAware().get()
        val detectedMood = if (moodAware) {
            MiniAgentMoodDetector.detect(text, _mood.value)
        } else {
            MiniAgentMood.CALM
        }
        _mood.value = detectedMood

        val userMsg = MiniAgentMessage(
            id = UUID.randomUUID().toString().take(8),
            isUser = true,
            text = text,
            mood = detectedMood,
        )
        _messages.value = (_messages.value + userMsg).takeLast(MAX_UI_MESSAGES)
        pendingBadges = mutableListOf()

        activeJob = scope.launch {
            runAgentLoop(initialQuery = text, spokenInput = spokenInput, detectedMood = detectedMood)
        }
    }

    fun confirmPendingAction() {
        if (_isThinking.value) return
        val pending = _pendingAction.value ?: return
        _pendingAction.value = null
        pendingBadges = mutableListOf()
        wakeUp()
        activeJob = scope.launch {
            _isThinking.value = true
            _orbState.value = MiniAgentOrbState.THINKING
            val result = withContext(Dispatchers.IO) { toolRegistry.execute(pending.toolName, pending.arguments) }
            pendingBadges.add(result.summary)
            val followUp = "TOOL_RESULT (${result.toolName}, success=${result.success}): ${result.payload}\nConfirm the verified outcome to the user concisely."
            runAgentLoop(initialQuery = followUp, spokenInput = _mode.value == MiniAgentMode.VOICE, detectedMood = _mood.value, skipAddUser = true)
        }
    }

    fun cancelPendingAction() {
        val pending = _pendingAction.value ?: return
        _pendingAction.value = null
        _messages.value = (_messages.value + MiniAgentMessage(
            id = UUID.randomUUID().toString().take(8),
            isUser = false,
            text = "Fair enough, I skipped \"${pending.title.removeSuffix("?")}\".",
            mood = _mood.value,
        )).takeLast(MAX_UI_MESSAGES)
        _orbState.value = moodOrbFallback()
    }

    private suspend fun runAgentLoop(
        initialQuery: String,
        spokenInput: Boolean,
        detectedMood: MiniAgentMood,
        skipAddUser: Boolean = false,
    ) {
        _isThinking.value = true
        _orbState.value = MiniAgentOrbState.THINKING
        var nextQuery = initialQuery
        val transientHistory = _messages.value
            .dropLast(if (skipAddUser) 0 else 1)
            .takeLast(14)
            .map { AiManager.ChatMessage(role = if (it.isUser) "user" else "assistant", content = it.text) }
            .toMutableList()

        try {
            var rounds = 0
            var finalReply = ""
            while (rounds < MAX_TOOL_ROUNDS) {
                rounds++
                val systemPrompt = MiniAgentPromptBuilder.buildSystemPrompt(
                    mood = detectedMood,
                    moodAware = aiPreferences.miniAgentMoodAware().get(),
                    playfulLevel = aiPreferences.miniAgentPlayfulness().get(),
                    memoryEnabled = aiPreferences.miniAgentMemoryEnabled().get(),
                    memoryBlock = if (aiPreferences.miniAgentMemoryEnabled().get()) memoryStore.formatForPrompt() else "",
                    toolsDescription = toolRegistry.describeForPrompt(),
                    voiceMode = spokenInput || _mode.value == MiniAgentMode.VOICE,
                    displayName = aiPreferences.displayName().get(),
                )

                val buffer = StringBuilder()
                _streamingReply.value = ""
                aiManager.chatStreamWithSystemPrompt(
                    query = nextQuery,
                    history = transientHistory,
                    systemInstruction = systemPrompt,
                    withTools = false,
                ).collect { chunk ->
                    buffer.append(chunk)
                    val snapshot = buffer.toString()
                    if (!MiniAgentResponseParser.isPotentialToolCallPrefix(snapshot)) {
                        _streamingReply.value = snapshot.trimStart()
                    } else {
                        _streamingReply.value = ""
                    }
                }
                _streamingReply.value = ""

                val rawOutput = buffer.toString().trim()
                val toolCall = MiniAgentResponseParser.extractToolCall(rawOutput)
                if (toolCall == null) {
                    finalReply = MiniAgentResponseParser.stripToolTags(rawOutput)
                    break
                }

                val tool = toolRegistry.find(toolCall.name)
                if (tool != null && tool.requiresConfirmation) {
                    _pendingAction.value = MiniAgentPendingAction(
                        id = UUID.randomUUID().toString().take(8),
                        toolName = tool.name,
                        title = tool.confirmationTitle(toolCall.arguments),
                        summary = tool.confirmationSummary(toolCall.arguments),
                        arguments = toolCall.arguments,
                    )
                    finalReply = "I need your okay before I do that—tap Confirm below."
                    break
                }

                val result = withContext(Dispatchers.IO) { toolRegistry.execute(toolCall.name, toolCall.arguments) }
                pendingBadges.add(result.summary)
                transientHistory.add(AiManager.ChatMessage(role = "user", content = nextQuery))
                transientHistory.add(AiManager.ChatMessage(role = "assistant", content = rawOutput))
                nextQuery = "TOOL_RESULT (${result.toolName}, success=${result.success}):\n${result.payload}\nRespond naturally using only verified details."
            }

            if (finalReply.isNotBlank()) {
                val replyMsg = MiniAgentMessage(
                    id = UUID.randomUUID().toString().take(8),
                    isUser = false,
                    text = finalReply,
                    mood = detectedMood,
                    toolBadges = pendingBadges.distinct(),
                )
                _messages.value = (_messages.value + replyMsg).takeLast(MAX_UI_MESSAGES)
                val shouldSpeak = aiPreferences.miniAgentSpeakReplies().get() &&
                    (spokenInput || _mode.value == MiniAgentMode.VOICE)
                if (shouldSpeak) {
                    voiceController.speak(finalReply)
                } else {
                    _orbState.value = moodOrbFallback()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _orbState.value = MiniAgentOrbState.ERROR
            val message = e.message?.take(220).orEmpty().ifBlank { "Something tripped me up—try again." }
            _messages.value = (_messages.value + MiniAgentMessage(
                id = UUID.randomUUID().toString().take(8),
                isUser = false,
                text = message,
                mood = MiniAgentMood.FRUSTRATED,
                isError = true,
            )).takeLast(MAX_UI_MESSAGES)
        } finally {
            _isThinking.value = false
            _streamingReply.value = ""
            pendingBadges = mutableListOf()
            if (!voiceController.isSpeaking.value && !voiceController.isListening.value && _orbState.value != MiniAgentOrbState.ERROR) {
                _orbState.value = moodOrbFallback()
            }
            scheduleSleepTimer()
        }
    }

    private fun wakeUp() {
        idleSleepJob?.cancel()
        if (_orbState.value == MiniAgentOrbState.SLEEPY) {
            _orbState.value = moodOrbFallback()
        }
    }

    private fun scheduleSleepTimer() {
        idleSleepJob?.cancel()
        idleSleepJob = scope.launch {
            delay(IDLE_SLEEP_MS)
            if (!_isPanelOpen.value && !_isThinking.value && !voiceController.isSpeaking.value && !voiceController.isListening.value) {
                _orbState.value = MiniAgentOrbState.SLEEPY
            }
        }
    }

    private fun moodOrbFallback(): MiniAgentOrbState =
        MiniAgentMoodDetector.orbStateForMood(
            mood = _mood.value,
            playfulLevel = aiPreferences.miniAgentPlayfulness().get(),
        )

    fun release() {
        activeJob?.cancel()
        idleSleepJob?.cancel()
        voiceController.release()
    }

    companion object {
        private const val MAX_TOOL_ROUNDS = 3
        private const val MAX_UI_MESSAGES = 40
        private const val IDLE_SLEEP_MS = 45_000L
    }
}

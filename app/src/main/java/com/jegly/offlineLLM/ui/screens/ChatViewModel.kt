package com.jegly.offlineLLM.ui.screens

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.jegly.offlineLLM.ai.InferenceEngine
import com.jegly.offlineLLM.ai.ModelManager
import com.jegly.offlineLLM.ai.SystemPrompts
import com.jegly.offlineLLM.data.local.entities.Conversation
import com.jegly.offlineLLM.data.local.entities.Message
import com.jegly.offlineLLM.data.repository.ChatRepository
import com.jegly.offlineLLM.data.repository.SettingsRepository
import com.jegly.offlineLLM.utils.SecurityUtils
import com.jegly.offlineLLM.utils.TtsHelper
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

data class ChatUiState(
    val conversations: List<Conversation> = emptyList(),
    val currentConversation: Conversation? = null,
    val messages: List<Message> = emptyList(),
    val partialResponse: String = "",
    val isGenerating: Boolean = false,
    val modelState: ModelManager.ModelState = ModelManager.ModelState.NotLoaded,
    val tokensPerSecond: Float? = null,
    val errorMessage: String? = null,
    val speakingMessageId: String? = null,
    val contextUsed: Int = 0,
    val contextMax: Int = 0,
)

@HiltViewModel
class ChatViewModel @Inject constructor(
    application: Application,
    private val chatRepository: ChatRepository,
    private val settingsRepository: SettingsRepository,
    private val modelManager: ModelManager,
    private val inferenceEngine: InferenceEngine,
) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(ChatUiState())
    val uiState: StateFlow<ChatUiState> = _uiState

    private val ttsHelper = TtsHelper(application)

    // Opening a conversation. Only the latest one matters.
    private var navigationJob: Job? = null

    // Cancelling this ends the reply early; the job still completes only once what was
    // generated is saved, so joining it afterwards is safe.
    private var generationJob: Job? = null

    init {
        viewModelScope.launch {
            chatRepository.getAllConversations().collect { conversations ->
                _uiState.update { it.copy(conversations = conversations) }
            }
        }
        viewModelScope.launch {
            modelManager.modelState.collect { state ->
                _uiState.update { it.copy(modelState = state, contextMax = modelManager.contextSize) }
            }
        }
        // Messages of the current conversation
        viewModelScope.launch {
            _uiState.map { it.currentConversation?.id }
                .distinctUntilChanged()
                .collectLatest { conversationId ->
                    if (conversationId != null) {
                        chatRepository.getMessagesForConversation(conversationId)
                            .collect { messages ->
                                _uiState.update { it.copy(messages = messages) }
                            }
                    } else {
                        _uiState.update { it.copy(messages = emptyList()) }
                    }
                }
        }
    }

    /**
     * Called whenever the chat screen appears, so also after a rotation or a visit to
     * Settings. Picks up changed settings; leaves a reply in progress alone.
     */
    fun initialize() = openConversation {
        // The current conversation is gone if all chats were cleared in Settings.
        _uiState.value.currentConversation?.let { chatRepository.getConversation(it.id) }
            ?: chatRepository.getMostRecentConversation()
            ?: chatRepository.createConversation()
    }

    fun newConversation() = openConversation {
        chatRepository.createConversation(title = "Chat ${chatRepository.getConversationCount() + 1}")
    }

    fun switchConversation(conversation: Conversation) = openConversation { conversation }

    private fun openConversation(choose: suspend () -> Conversation) {
        navigationJob?.cancel()
        navigationJob = viewModelScope.launch {
            val conversation = choose()
            val isSame = conversation.id == _uiState.value.currentConversation?.id
            if (isSame && generationJob?.isActive == true) return@launch

            stopAndSaveReply()
            _uiState.update {
                it.copy(
                    currentConversation = conversation,
                    tokensPerSecond = if (isSame) it.tokensPerSecond else null,
                    contextUsed = if (isSame) it.contextUsed else 0,
                )
            }
            // Without a model the empty screen already says what to do.
            if (settingsRepository.activeModelId != -1L) {
                prepareSession(conversation.id).onFailure { showError(it) }
            } else {
                prepareSession(conversation.id)
            }
        }
    }

    private suspend fun stopAndSaveReply() {
        stopGeneration()
        generationJob?.join()
    }

    private suspend fun prepareSession(
        conversationId: String,
        history: suspend () -> List<Message> = { chatRepository.getMessagesSync(conversationId) },
    ): Result<Unit> = modelManager.prepareSession(conversationId, currentSystemPrompt()) {
        history().map { it.role to it.content }
    }

    private fun currentSystemPrompt(): String {
        val prompt = SystemPrompts.getPrompt(
            settingsRepository.systemPromptKey,
            settingsRepository.customSystemPrompt,
            settingsRepository.translatorFrom,
            settingsRepository.translatorTo,
        )
        return if (settingsRepository.mathLatexHints) {
            "$prompt\nFor mathematical expressions, always use \$...\$ for inline math and \$\$...\$\$ for block math."
        } else prompt
    }

    fun sendMessage(text: String) {
        val sanitized = SecurityUtils.sanitizePrompt(text)
        if (sanitized.isBlank()) return
        val conversation = _uiState.value.currentConversation ?: return
        if (_uiState.value.isGenerating) return

        _uiState.update {
            it.copy(isGenerating = true, partialResponse = "", tokensPerSecond = null, errorMessage = null)
        }
        val opening = navigationJob
        generationJob = viewModelScope.launch {
            val request = coroutineContext.job
            try {
                // Cancellable, unlike the rest: opening another chat cancels this job and
                // then waits for it, so waiting here regardless would deadlock.
                opening?.join()
                // From here on, cancelling means "stop there", not "lose the reply".
                withContext(NonCancellable) {
                    try {
                        reply(conversation, sanitized, shouldStop = { !request.isActive })
                    } catch (e: Exception) {
                        Log.w("ChatViewModel", "reply failed", e)
                        // The native side may have stopped anywhere; rebuild it from the database.
                        modelManager.invalidateSession()
                        showError(e)
                    }
                }
            } finally {
                _uiState.update { it.copy(isGenerating = false, partialResponse = "") }
            }
        }
    }

    private suspend fun reply(conversation: Conversation, text: String, shouldStop: () -> Boolean) {
        val history = chatRepository.getMessagesSync(conversation.id)
        chatRepository.addMessage(conversation.id, "user", text)
        if (history.isEmpty() && AUTO_TITLE.matches(conversation.title)) {
            val title = text.lineSequence().first().take(40).trim()
                .let { if (it.length < text.length) "$it..." else it }
            chatRepository.renameConversation(conversation.id, title)
            updateCurrentTitle(conversation.id, title)
        }

        prepareSession(conversation.id) { history }.getOrThrow()

        // The chat template is applied natively, and only the new turn is fed to the model.
        val result = inferenceEngine.generate(
            query = text,
            maxTokens = settingsRepository.maxTokens,
            stripThinking = settingsRepository.disableThinking,
            shouldStop = shouldStop,
            onUpdate = { partial -> _uiState.update { it.copy(partialResponse = partial) } },
        )
        if (result.response.isNotBlank()) {
            chatRepository.addMessage(conversation.id, "assistant", result.response)
        } else {
            // Stopped before anything was written, maybe before the model saw the message.
            modelManager.invalidateSession()
        }
        _uiState.update {
            it.copy(
                tokensPerSecond = result.tokensPerSecond.takeIf { speed -> speed > 0f },
                contextUsed = result.contextLengthUsed,
            )
        }
    }

    fun stopGeneration() {
        generationJob?.cancel()
        inferenceEngine.requestStop()
    }

    fun deleteConversation(conversationId: String) {
        viewModelScope.launch {
            val isCurrent = _uiState.value.currentConversation?.id == conversationId
            // A reply can't be saved to a conversation that no longer exists.
            if (isCurrent) stopAndSaveReply()
            chatRepository.deleteConversation(conversationId)
            if (isCurrent) initialize()
        }
    }

    fun deleteMessage(messageId: String) {
        viewModelScope.launch {
            chatRepository.deleteMessage(messageId)
            // The model still has the message in its context until this is rebuilt.
            modelManager.invalidateSession()
        }
    }

    fun renameConversation(conversationId: String, newTitle: String) {
        val title = newTitle.trim()
        if (title.isEmpty()) return
        viewModelScope.launch {
            chatRepository.renameConversation(conversationId, title)
            updateCurrentTitle(conversationId, title)
        }
    }

    private fun updateCurrentTitle(conversationId: String, title: String) {
        _uiState.update { state ->
            val current = state.currentConversation
            if (current?.id == conversationId) state.copy(currentConversation = current.copy(title = title)) else state
        }
    }

    private fun showError(error: Throwable) {
        _uiState.update { it.copy(errorMessage = error.message ?: "Something went wrong") }
    }

    fun dismissError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    fun speakMessage(messageId: String, text: String) {
        _uiState.update { it.copy(speakingMessageId = messageId) }
        ttsHelper.speak(text) {
            _uiState.update { it.copy(speakingMessageId = null) }
        }
    }

    fun stopSpeaking() {
        ttsHelper.stop()
        _uiState.update { it.copy(speakingMessageId = null) }
    }

    override fun onCleared() {
        super.onCleared()
        inferenceEngine.requestStop()
        ttsHelper.shutdown()
    }

    private companion object {
        // Titles the app gives new chats, as opposed to ones typed by the user.
        val AUTO_TITLE = Regex("New Chat|Chat \\d+")
    }
}

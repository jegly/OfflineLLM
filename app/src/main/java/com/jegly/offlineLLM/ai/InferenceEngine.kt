package com.jegly.offlineLLM.ai

import android.util.Log
import com.jegly.offlineLLM.smollm.SmolLM
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Serialises access to the native model: loading, resetting and generating never overlap.
 * To interrupt a running [generate], call [requestStop]; it returns what it has so far.
 */
class InferenceEngine {

    private val instance = SmolLM()
    private val mutex = Mutex()

    data class GenerationResult(
        val response: String,
        val tokensPerSecond: Float,
        val contextLengthUsed: Int,
        val stopped: Boolean,
    )

    /** Loads ggml backend plugins (best CPU variant + Vulkan) from the app's lib dir. */
    fun initBackends(nativeLibDir: String) = instance.loadBackends(nativeLibDir)

    /** GPU device description from the ggml backend registry, or "" if none. */
    fun getGpuDeviceInfo(): String = instance.getGpuDeviceInfo()

    /** Registered backends and the CPU feature variant selected for this device. */
    fun getBackendInfo(): String = instance.getBackendInfo()

    /** Replaces the loaded model. Returns the context size it was given. */
    suspend fun loadModel(modelPath: String, params: SmolLM.InferenceParams): Int = mutex.withLock {
        withContext(Dispatchers.IO) {
            try {
                instance.load(modelPath, params)
            } catch (e: IllegalStateException) {
                // GPU offload can fail on flaky Vulkan drivers or when VRAM
                // allocation is refused — retry once fully on CPU before
                // giving up, so the app stays usable with GPU toggled on.
                if (params.nGpuLayers <= 0) throw e
                Log.w("InferenceEngine", "GPU-accelerated load failed (${e.message}); retrying on CPU")
                instance.load(modelPath, params.copy(nGpuLayers = 0))
            }
            instance.getContextLength()
        }
    }

    /** Starts a conversation on the loaded model, dropping the previous one. */
    suspend fun startSession(systemPrompt: String, history: List<Pair<String, String>>) = mutex.withLock {
        withContext(Dispatchers.Default) {
            instance.resetChat()
            if (systemPrompt.isNotBlank()) instance.addSystemPrompt(systemPrompt)
            for ((role, content) in history) instance.addChatMessage(role, content)
        }
    }

    suspend fun setSampling(params: SmolLM.InferenceParams) = mutex.withLock { instance.setSampling(params) }

    suspend fun unloadModel() {
        instance.requestStop()
        mutex.withLock { withContext(Dispatchers.IO) { instance.close() } }
    }

    /**
     * Generates a reply of at most [maxTokens] tokens.
     *
     * @param shouldStop polled between tokens; pair it with [requestStop], which also
     *   interrupts prompt processing
     * @param onUpdate receives the whole reply so far, on the inference thread
     */
    suspend fun generate(
        query: String,
        maxTokens: Int,
        stripThinking: Boolean,
        shouldStop: () -> Boolean,
        onUpdate: (String) -> Unit,
    ): GenerationResult = mutex.withLock {
        withContext(Dispatchers.Default) {
            val raw = StringBuilder()
            var tokens = 0
            var lastUpdate = 0L

            if (!shouldStop()) {
                try {
                    instance.generate(query) { piece ->
                        raw.append(piece)
                        tokens++
                        // Cleaning and drawing cover the whole reply, so doing it for every
                        // token would take time from inference as the reply grows.
                        val now = System.nanoTime()
                        if (now - lastUpdate >= UPDATE_INTERVAL_NS) {
                            lastUpdate = now
                            val text = OutputCleaner.clean(raw.toString(), isFinal = false, stripThinking)
                            if (text.isNotEmpty()) onUpdate(text)
                        }
                        tokens < maxTokens && !shouldStop()
                    }
                } catch (e: IllegalStateException) {
                    // Keep a reply that broke off halfway; there is nothing to keep otherwise.
                    if (raw.isBlank()) throw e
                    Log.w("InferenceEngine", "generation ended early: ${e.message}")
                }
            }

            val stopped = shouldStop()
            val text = OutputCleaner.clean(raw.toString(), isFinal = true, stripThinking)
            GenerationResult(
                response = when {
                    text.isNotEmpty() || stopped -> text
                    raw.isNotBlank() -> "(No visible content produced)"
                    else -> "(Empty response)"
                },
                tokensPerSecond = instance.getResponseGenerationSpeed(),
                contextLengthUsed = instance.getContextLengthUsed(),
                stopped = stopped,
            )
        }
    }

    /** Interrupts a running [generate]. Safe to call at any time, from any thread. */
    fun requestStop() = instance.requestStop()

    private companion object {
        const val UPDATE_INTERVAL_NS = 80_000_000L
    }
}

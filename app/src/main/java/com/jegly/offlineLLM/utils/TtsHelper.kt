package com.jegly.offlineLLM.utils

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.widget.Toast
import java.util.Locale

/**
 * Reads text aloud with the engine chosen in system settings. The engine is started on first
 * use and swapped when that choice changes. Main thread only.
 */
class TtsHelper(private val context: Context) {

    private val handler = Handler(Looper.getMainLooper())

    private var tts: TextToSpeech? = null
    private var engineName: String? = null
    private var isReady = false

    // Identifies the current speak() call; callbacks from earlier ones are ignored.
    private var session = 0
    private var onDone: (() -> Unit)? = null
    private var pendingText: String? = null

    fun speak(text: String, onDone: () -> Unit = {}) {
        session++
        this.onDone = onDone

        val current = tts
        if (current != null && current.defaultEngine != engineName) shutdownEngine()

        if (isReady) {
            startSpeaking(text)
        } else {
            pendingText = text
            if (tts == null) startEngine()
        }
    }

    fun stop() {
        session++
        onDone = null
        pendingText = null
        tts?.stop()
    }

    fun shutdown() {
        stop()
        handler.removeCallbacksAndMessages(null)
        shutdownEngine()
    }

    private fun startEngine() {
        var engine: TextToSpeech? = null
        engine = TextToSpeech(context) { status ->
            // Posted because a missing engine is reported from inside the constructor.
            handler.post { if (engine === tts) onEngineStarted(status) }
        }
        tts = engine
        engineName = engine.defaultEngine
    }

    private fun onEngineStarted(status: Int) {
        val engine = tts ?: return
        if (status != TextToSpeech.SUCCESS) {
            shutdownEngine()
            fail("Text-to-speech is unavailable. Choose an engine in Android Settings > Text-to-speech output.")
            return
        }

        // An engine that supports neither locale still has a voice of its own.
        if (engine.setLanguage(Locale.getDefault()) < TextToSpeech.LANG_AVAILABLE) {
            engine.setLanguage(Locale.ENGLISH)
        }
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) = finished(utteranceId, failed = false)
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = finished(utteranceId, failed = true)
            override fun onError(utteranceId: String?, errorCode: Int) = finished(utteranceId, failed = true)
        })
        isReady = true
        pendingText?.let { startSpeaking(it) }
    }

    private fun startSpeaking(text: String) {
        pendingText = null
        val engine = tts ?: return
        // Engines reject anything longer than this outright.
        val parts = splitForSpeech(markdownToSpeech(text), TextToSpeech.getMaxSpeechInputLength() - 1)
        if (parts.isEmpty()) {
            complete()
            return
        }
        engine.stop()
        parts.forEachIndexed { index, part ->
            val isLast = index == parts.lastIndex
            val id = "$session:${if (isLast) LAST else index.toString()}"
            if (engine.speak(part, TextToSpeech.QUEUE_ADD, null, id) != TextToSpeech.SUCCESS) {
                // Usually a dead service connection; the next tap starts a new one.
                shutdownEngine()
                fail("Text-to-speech failed to start.")
                return
            }
        }
    }

    /** Called on a binder thread. */
    private fun finished(utteranceId: String?, failed: Boolean) {
        handler.post {
            val (id, part) = utteranceId?.split(':')?.takeIf { it.size == 2 } ?: return@post
            if (id != session.toString()) return@post
            if (failed) tts?.stop()
            if (failed || part == LAST) complete()
        }
    }

    private fun complete() {
        val callback = onDone
        onDone = null
        callback?.invoke()
    }

    private fun fail(message: String) {
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        pendingText = null
        complete()
    }

    private fun shutdownEngine() {
        isReady = false
        tts?.shutdown()
        tts = null
        engineName = null
    }

    private companion object {
        const val LAST = "last"
    }
}

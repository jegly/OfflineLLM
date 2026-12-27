package com.jegly.offlineLLM.smollm

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Reads GGUF metadata. Close it when done: the native side holds the whole vocabulary. */
class GGUFReader : AutoCloseable {
    companion object {
        init {
            System.loadLibrary("ggufreader")
        }
    }

    private var nativeHandle: Long = 0L

    suspend fun load(modelPath: String) =
        withContext(Dispatchers.IO) {
            close()
            nativeHandle = getGGUFContextNativeHandle(modelPath)
        }

    fun getContextSize(): Long? {
        checkLoaded()
        val contextSize = getContextSize(nativeHandle)
        return if (contextSize <= 0L) null else contextSize
    }

    fun getChatTemplate(): String? {
        checkLoaded()
        val chatTemplate = getChatTemplate(nativeHandle)
        return chatTemplate.ifEmpty { null }
    }

    override fun close() {
        val handle = nativeHandle
        nativeHandle = 0L
        if (handle != 0L) closeNative(handle)
    }

    private fun checkLoaded() =
        check(nativeHandle != 0L) { "Not a readable GGUF file" }

    private external fun getGGUFContextNativeHandle(modelPath: String): Long
    private external fun getContextSize(nativeHandle: Long): Long
    private external fun getChatTemplate(nativeHandle: Long): String
    private external fun closeNative(nativeHandle: Long)
}

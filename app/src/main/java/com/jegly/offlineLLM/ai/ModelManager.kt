package com.jegly.offlineLLM.ai

import android.content.Context
import android.net.Uri
import com.jegly.offlineLLM.data.local.entities.ModelInfo
import com.jegly.offlineLLM.data.repository.ChatRepository
import com.jegly.offlineLLM.data.repository.SettingsRepository
import com.jegly.offlineLLM.smollm.GGUFReader
import com.jegly.offlineLLM.smollm.SmolLM
import com.jegly.offlineLLM.utils.FileUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

class ModelManager(
    private val context: Context,
    private val chatRepository: ChatRepository,
    private val settingsRepository: SettingsRepository,
    private val inferenceEngine: InferenceEngine,
) {
    private val modelsDir = File(context.filesDir, "models").apply { mkdirs() }

    private val _copyProgress = MutableStateFlow(0f)
    val copyProgress: StateFlow<Float> = _copyProgress

    sealed class ModelState {
        data object NotLoaded : ModelState()
        data object Loading : ModelState()
        data object Ready : ModelState()
        data class Error(val message: String) : ModelState()
    }

    private val _modelState = MutableStateFlow<ModelState>(ModelState.NotLoaded)
    val modelState: StateFlow<ModelState> = _modelState

    /** Context size of the loaded model, which may be below the setting. */
    var contextSize: Int = 0
        private set

    // Everything that takes a reload to change. Sampling is applied separately.
    private data class LoadKey(val path: String, val size: Long, val modified: Long, val params: SmolLM.InferenceParams)
    private data class SessionKey(val conversationId: String, val systemPrompt: String)

    // Guards the two keys below, which describe what the native side currently holds.
    private val stateMutex = Mutex()
    private var loaded: LoadKey? = null
    private var sampling: SmolLM.InferenceParams? = null
    private var session: SessionKey? = null

    suspend fun copyBundledModelIfNeeded(): Result<File> = withContext(Dispatchers.IO) {
        try {
            val assetModels = try {
                context.assets.list("model")?.filter { it.endsWith(".gguf") } ?: emptyList()
            } catch (_: Exception) {
                emptyList()
            }

            if (assetModels.isEmpty()) {
                return@withContext Result.failure(Exception("No bundled model found in assets/model/"))
            }

            val assetFileName = assetModels.first()
            val modelFile = File(modelsDir, assetFileName)

            if (modelFile.exists()) {
                registerModelIfNeeded(modelFile, isBundled = true)
                return@withContext Result.success(modelFile)
            }

            // Same .part dance as importModel(): an interrupted copy must not look finished.
            val tempFile = File(modelsDir, "$assetFileName.part")
            context.assets.open("model/$assetFileName").use { input ->
                val totalSize = input.available().toLong()
                tempFile.outputStream().use { output ->
                    val buffer = ByteArray(COPY_BUFFER_SIZE)
                    var copied = 0L
                    var bytesRead: Int
                    while (input.read(buffer).also { bytesRead = it } != -1) {
                        output.write(buffer, 0, bytesRead)
                        copied += bytesRead
                        if (totalSize > 0) {
                            _copyProgress.value = copied.toFloat() / totalSize.toFloat()
                        }
                    }
                }
            }

            if (!tempFile.renameTo(modelFile)) {
                tempFile.delete()
                return@withContext Result.failure(Exception("Could not finalise bundled model"))
            }

            _copyProgress.value = 1f
            registerModelIfNeeded(modelFile, isBundled = true)
            Result.success(modelFile)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun importModel(uri: Uri): Result<ModelInfo> = withContext(Dispatchers.IO) {
        // Copy to a .part temp file and rename only after the copy is verified —
        // otherwise an interrupted import leaves a truncated .gguf with a valid
        // header that passes the magic check but fails at load with
        // "tensor data is not within the file bounds".
        // The name comes from another app, so keep only its last path segment.
        val fileName = getFileNameFromUri(uri)?.let { File(it).name }
            ?: "imported_${System.currentTimeMillis()}.gguf"
        val tempFile = File(modelsDir, "$fileName.part")
        try {
            if (!fileName.endsWith(".gguf", ignoreCase = true)) {
                return@withContext Result.failure(Exception("Only GGUF format models are supported"))
            }

            // Left behind if the app was killed during an earlier import. A recent one may
            // belong to an import that is still running.
            val staleBefore = System.currentTimeMillis() - STALE_PART_AGE_MS
            modelsDir.listFiles { file -> file.name.endsWith(".part") && file.lastModified() < staleBefore }
                ?.forEach { it.delete() }

            val expectedSize = getSizeFromUri(uri)
            if (expectedSize != null && expectedSize > modelsDir.usableSpace) {
                return@withContext Result.failure(
                    Exception(
                        "Not enough free storage: the model needs ${FileUtils.formatFileSize(expectedSize)}, " +
                        "${FileUtils.formatFileSize(modelsDir.usableSpace)} is free."
                    )
                )
            }

            val copiedBytes = context.contentResolver.openInputStream(uri)?.use { input ->
                tempFile.outputStream().use { output ->
                    input.copyTo(output, bufferSize = COPY_BUFFER_SIZE)
                }
            } ?: return@withContext Result.failure(Exception("Could not read selected file"))

            if (expectedSize != null && copiedBytes != expectedSize) {
                tempFile.delete()
                return@withContext Result.failure(
                    Exception(
                        "Import incomplete: copied $copiedBytes of $expectedSize bytes. " +
                        "Check free storage and try again."
                    )
                )
            }

            if (!validateGGUF(tempFile)) {
                tempFile.delete()
                return@withContext Result.failure(Exception("Invalid GGUF file format"))
            }

            val destFile = File(modelsDir, fileName)
            if (destFile.exists()) {
                destFile.delete()
            }
            if (!tempFile.renameTo(destFile)) {
                tempFile.delete()
                return@withContext Result.failure(Exception("Could not finalise imported file"))
            }

            val modelInfo = registerModelIfNeeded(destFile, isBundled = false)
            Result.success(modelInfo)
        } catch (e: Exception) {
            tempFile.delete()
            Result.failure(e)
        }
    }

    /** Size in bytes the source content provider declares for [uri], or null if unknown. */
    private fun getSizeFromUri(uri: Uri): Long? {
        return try {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val sizeIndex = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE)
                if (sizeIndex >= 0 && cursor.moveToFirst() && !cursor.isNull(sizeIndex)) {
                    cursor.getLong(sizeIndex).takeIf { it > 0 }
                } else null
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Gets the active model ready to continue [conversationId], doing as little as possible:
     * nothing if it already is, a reset if only the conversation or system prompt changed,
     * and a reload only for a different model or load setting. Must not be called while a
     * reply is being generated.
     *
     * @param history messages so far, oldest first; only called when they are needed
     */
    suspend fun prepareSession(
        conversationId: String,
        systemPrompt: String,
        history: suspend () -> List<Pair<String, String>>,
    ): Result<Unit> = withContext(NonCancellable) {
        stateMutex.withLock {
            try {
                val modelId = settingsRepository.activeModelId
                if (modelId == -1L) {
                    unloadLocked()
                    return@withLock Result.failure(Exception("No model selected"))
                }
                val model = chatRepository.getModel(modelId) ?: throw Exception("Model not found")
                val file = File(model.path)
                if (!file.exists()) throw Exception("Model file missing at ${model.path}")

                val params = currentParams()
                val key = LoadKey(model.path, file.length(), file.lastModified(), params.withoutSampling())
                if (loaded != key) {
                    _modelState.value = ModelState.Loading
                    loaded = null
                    session = null
                    withContext(Dispatchers.IO) { ensureBackendsLoaded() }
                    contextSize = inferenceEngine.loadModel(model.path, params)
                    loaded = key
                    sampling = params
                } else if (sampling != params) {
                    inferenceEngine.setSampling(params)
                    sampling = params
                }

                val wanted = SessionKey(conversationId, systemPrompt)
                if (session != wanted) {
                    session = null
                    inferenceEngine.startSession(systemPrompt, history())
                    session = wanted
                }
                _modelState.value = ModelState.Ready
                Result.success(Unit)
            } catch (e: Exception) {
                _modelState.value = ModelState.Error(e.message ?: "Unknown error")
                Result.failure(e)
            }
        }
    }

    /** Makes the next [prepareSession] rebuild the conversation from the stored messages. */
    suspend fun invalidateSession() = stateMutex.withLock { session = null }

    private suspend fun unloadLocked() {
        loaded = null
        session = null
        inferenceEngine.unloadModel()
        _modelState.value = ModelState.NotLoaded
    }

    private fun currentParams() = SmolLM.InferenceParams(
        temperature = settingsRepository.temperature,
        topP = settingsRepository.topP,
        topK = settingsRepository.topK,
        minP = settingsRepository.minP,
        repeatPenalty = settingsRepository.repeatPenalty,
        contextSize = settingsRepository.contextSize.toLong(),
        numThreads = settingsRepository.numThreads,
        numThreadsBatch = Runtime.getRuntime().availableProcessors(),
        nGpuLayers = if (settingsRepository.useGpu) settingsRepository.gpuLayers else 0,
        useMmap = settingsRepository.useMmap,
        useMlock = settingsRepository.useMlock,
        kvCacheQ8 = settingsRepository.kvCacheQ8,
    )

    private fun SmolLM.InferenceParams.withoutSampling() =
        copy(minP = 0f, temperature = 0f, topP = 0f, topK = 0, repeatPenalty = 0f)

    private fun ensureBackendsLoaded() {
        inferenceEngine.initBackends(context.applicationInfo.nativeLibraryDir ?: "")
    }

    /** GPU device description (e.g. "Adreno (TM) 640"), or "" if no usable GPU backend. */
    fun getGpuDeviceInfo(): String {
        ensureBackendsLoaded()
        return inferenceEngine.getGpuDeviceInfo()
    }

    /**
     * Registered ggml backends and the CPU feature variant picked for this device.
     * Intended for the settings/about screen so slow-inference reports can name the
     * variant that was actually selected.
     */
    fun getBackendInfo(): String {
        ensureBackendsLoaded()
        return inferenceEngine.getBackendInfo()
    }

    suspend fun deleteModel(modelId: Long) {
        val model = chatRepository.getModel(modelId) ?: return
        // Before the row goes: the model list is redrawn from this as soon as it does.
        if (settingsRepository.activeModelId == modelId) {
            settingsRepository.activeModelId = -1
        }
        stateMutex.withLock {
            if (loaded?.path == model.path) unloadLocked()
        }
        withContext(Dispatchers.IO) { File(model.path).delete() }
        chatRepository.deleteModel(modelId)
    }

    private suspend fun registerModelIfNeeded(file: File, isBundled: Boolean): ModelInfo {
        val existing = chatRepository.getModelByPath(file.absolutePath)
        // Importing a file under a name already in use replaces that model.
        if (existing != null && existing.sizeBytes == file.length()) return existing

        var contextSize = 2048
        var chatTemplate = ""
        try {
            GGUFReader().use { reader ->
                reader.load(file.absolutePath)
                contextSize = reader.getContextSize()?.toInt() ?: 2048
                chatTemplate = reader.getChatTemplate() ?: ""
            }
        } catch (_: Exception) {}

        val modelInfo = ModelInfo(
            id = existing?.id ?: 0,
            name = file.nameWithoutExtension.replace("_", " ").replace("-", " "),
            path = file.absolutePath,
            sizeBytes = file.length(),
            contextSize = contextSize,
            chatTemplate = chatTemplate,
            isBundled = isBundled
        )
        val id = chatRepository.addModel(modelInfo)
        val savedModel = modelInfo.copy(id = id)

        if (settingsRepository.activeModelId == -1L) {
            settingsRepository.activeModelId = id
        }

        return savedModel
    }

    private fun validateGGUF(file: File): Boolean {
        return try {
            file.inputStream().use { input ->
                val magic = ByteArray(4)
                if (input.read(magic) != 4) return false
                magic[0] == 'G'.code.toByte() &&
                    magic[1] == 'G'.code.toByte() &&
                    magic[2] == 'U'.code.toByte() &&
                    magic[3] == 'F'.code.toByte()
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun getFileNameFromUri(uri: Uri): String? {
        return context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (nameIndex >= 0 && cursor.moveToFirst()) {
                cursor.getString(nameIndex)
            } else null
        }
    }

    private companion object {
        const val COPY_BUFFER_SIZE = 1 shl 20
        const val STALE_PART_AGE_MS = 10 * 60 * 1000L
    }
}

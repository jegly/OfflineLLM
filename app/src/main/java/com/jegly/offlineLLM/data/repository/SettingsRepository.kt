package com.jegly.offlineLLM.data.repository

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.jegly.offlineLLM.utils.CpuInfo
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SettingsRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    // Prefer a StrongBox-backed master key when available. Fall back gracefully when not.
    private val masterKeyAndBackend: Pair<MasterKey, String> by lazy { createMasterKeyAndBackend() }
    val secureStorageBackend: String
        get() = masterKeyAndBackend.second

    private val prefs: SharedPreferences by lazy {
        EncryptedSharedPreferences.create(
            "offlinellm_secure_prefs",
            MASTER_KEY_ALIAS,
            context,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    private val _revision = MutableStateFlow(0)

    /** Changes whenever a setting does. Reading a setting decrypts it, so don't poll them. */
    val revision: StateFlow<Int> = _revision

    private inline fun edit(change: SharedPreferences.Editor.() -> Unit) {
        prefs.edit().apply(change).apply()
        _revision.update { it + 1 }
    }

    companion object {
        private const val MASTER_KEY_ALIAS = "offlinellm_secure_prefs_master_key"

        const val KEY_TEMPERATURE = "temperature"
        const val KEY_MAX_TOKENS = "max_tokens"
        const val KEY_CONTEXT_SIZE = "context_size"
        const val KEY_TOP_P = "top_p"
        const val KEY_TOP_K = "top_k"
        const val KEY_MIN_P = "min_p"
        const val KEY_REPEAT_PENALTY = "repeat_penalty"
        const val KEY_BIOMETRIC_LOCK = "biometric_lock"
        const val KEY_SCREENSHOT_PROTECTION = "screenshot_protection"
        const val KEY_TAPJACKING_PROTECTION = "tapjacking_protection"
        const val KEY_SENSITIVE_DATA_ACCESSIBILITY = "sensitive_data_accessibility"
        const val KEY_AUTO_LOCK_ON_BACKGROUND = "auto_lock_on_background"
        const val KEY_ACTIVE_MODEL_ID = "active_model_id"
        const val KEY_SYSTEM_PROMPT_KEY = "system_prompt_key"
        const val KEY_CUSTOM_SYSTEM_PROMPT = "custom_system_prompt"
        const val KEY_ONBOARDING_COMPLETE = "onboarding_complete"
        const val KEY_NUM_THREADS = "num_threads"
        const val KEY_THEME_MODE = "theme_mode"
        const val KEY_ACCENT_COLOR = "accent_color"
        const val KEY_DISABLE_THINKING = "disable_thinking"
        const val KEY_MATH_LATEX_HINTS = "math_latex_hints"
        const val KEY_TRANSLATOR_FROM = "translator_from"
        const val KEY_TRANSLATOR_TO = "translator_to"
        const val KEY_CATPPUCCIN_ACCENT = "catppuccin_accent"
        const val KEY_DRACULA_ACCENT = "dracula_accent"
        const val KEY_CATPPUCCIN_FLAVOR = "catppuccin_flavor"
        const val KEY_PTYXIS_PALETTE = "ptyxis_palette"
        const val KEY_MONOCHROME_ACCENTS = "monochrome_accents"
        const val KEY_APP_FONT = "app_font"
        const val KEY_FONT_SCALE = "font_scale"
        const val KEY_GPU_LAYERS = "gpu_layers"
        const val KEY_USE_GPU = "use_gpu"
        const val KEY_USE_MMAP = "use_mmap"
        const val KEY_USE_MLOCK = "use_mlock"
        const val KEY_KV_CACHE_Q8 = "kv_cache_q8"
        const val DEFAULT_TEMPERATURE = 0.7f
        const val DEFAULT_MAX_TOKENS = 2048
        const val DEFAULT_CONTEXT_SIZE = 4096
        const val DEFAULT_TOP_P = 0.9f
        const val DEFAULT_TOP_K = 40
        const val DEFAULT_MIN_P = 0.1f
        const val DEFAULT_REPEAT_PENALTY = 1.1f

        const val DEFAULT_SCREENSHOT_PROTECTION = false
        const val DEFAULT_TAPJACKING_PROTECTION = true
        const val DEFAULT_SENSITIVE_DATA_ACCESSIBILITY = true
        const val DEFAULT_AUTO_LOCK_ON_BACKGROUND = false
    }

    private fun createMasterKeyAndBackend(): Pair<MasterKey, String> {
        val strongBoxAvailable = try {
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)
        } catch (_: Exception) {
            false
        }

        return try {
            val requestedKey = MasterKey.Builder(context, MASTER_KEY_ALIAS)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .setRequestStrongBoxBacked(true)
                .build()

            // Jetpack Security doesn't consistently expose StrongBox state across versions.
            // Use best-effort reflection; fall back to feature detection.
            val reflectStrongBox = runCatching {
                val m = requestedKey.javaClass.getMethod("isStrongBoxBacked")
                (m.invoke(requestedKey) as? Boolean) ?: false
            }.getOrDefault(false)

            val backend = when {
                strongBoxAvailable -> "StrongBox"  // Prioritize system feature detection
                reflectStrongBox -> "StrongBox"    // Fallback to reflection
                else -> "TEE"
            }
            requestedKey to backend
        } catch (_: Exception) {
            val fallbackKey = MasterKey.Builder(context, MASTER_KEY_ALIAS)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            fallbackKey to "TEE"
        }
    }

    var temperature: Float
        get() = prefs.getFloat(KEY_TEMPERATURE, DEFAULT_TEMPERATURE)
        set(value) = edit { putFloat(KEY_TEMPERATURE, value) }

    var maxTokens: Int
        get() = prefs.getInt(KEY_MAX_TOKENS, DEFAULT_MAX_TOKENS)
        set(value) = edit { putInt(KEY_MAX_TOKENS, value) }

    var contextSize: Int
        get() = prefs.getInt(KEY_CONTEXT_SIZE, DEFAULT_CONTEXT_SIZE)
        set(value) = edit { putInt(KEY_CONTEXT_SIZE, value) }

    var topP: Float
        get() = prefs.getFloat(KEY_TOP_P, DEFAULT_TOP_P)
        set(value) = edit { putFloat(KEY_TOP_P, value) }

    var topK: Int
        get() = prefs.getInt(KEY_TOP_K, DEFAULT_TOP_K)
        set(value) = edit { putInt(KEY_TOP_K, value) }

    var minP: Float
        get() = prefs.getFloat(KEY_MIN_P, DEFAULT_MIN_P)
        set(value) = edit { putFloat(KEY_MIN_P, value) }

    var repeatPenalty: Float
        get() = prefs.getFloat(KEY_REPEAT_PENALTY, DEFAULT_REPEAT_PENALTY)
        set(value) = edit { putFloat(KEY_REPEAT_PENALTY, value) }

    var biometricLock: Boolean
        get() = prefs.getBoolean(KEY_BIOMETRIC_LOCK, false)
        set(value) = edit { putBoolean(KEY_BIOMETRIC_LOCK, value) }

    var screenshotProtectionEnabled: Boolean
        get() = prefs.getBoolean(KEY_SCREENSHOT_PROTECTION, DEFAULT_SCREENSHOT_PROTECTION)
        set(value) = edit { putBoolean(KEY_SCREENSHOT_PROTECTION, value) }

    var tapjackingProtectionEnabled: Boolean
        get() = prefs.getBoolean(KEY_TAPJACKING_PROTECTION, DEFAULT_TAPJACKING_PROTECTION)
        set(value) = edit { putBoolean(KEY_TAPJACKING_PROTECTION, value) }

    var sensitiveDataAccessibilityEnabled: Boolean
        get() = prefs.getBoolean(KEY_SENSITIVE_DATA_ACCESSIBILITY, DEFAULT_SENSITIVE_DATA_ACCESSIBILITY)
        set(value) = edit { putBoolean(KEY_SENSITIVE_DATA_ACCESSIBILITY, value) }

    var autoLockOnBackgroundEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_LOCK_ON_BACKGROUND, DEFAULT_AUTO_LOCK_ON_BACKGROUND)
        set(value) = edit { putBoolean(KEY_AUTO_LOCK_ON_BACKGROUND, value) }

    var activeModelId: Long
        get() = prefs.getLong(KEY_ACTIVE_MODEL_ID, -1L)
        set(value) = edit { putLong(KEY_ACTIVE_MODEL_ID, value) }

    var systemPromptKey: String
        get() = prefs.getString(KEY_SYSTEM_PROMPT_KEY, "default") ?: "default"
        set(value) = edit { putString(KEY_SYSTEM_PROMPT_KEY, value) }

    var customSystemPrompt: String
        get() = prefs.getString(KEY_CUSTOM_SYSTEM_PROMPT, "") ?: ""
        set(value) = edit { putString(KEY_CUSTOM_SYSTEM_PROMPT, value) }

    var onboardingComplete: Boolean
        get() = prefs.getBoolean(KEY_ONBOARDING_COMPLETE, false)
        set(value) = edit { putBoolean(KEY_ONBOARDING_COMPLETE, value) }

    var numThreads: Int
        get() = prefs.getInt(KEY_NUM_THREADS, CpuInfo.defaultThreads)
        set(value) = edit { putInt(KEY_NUM_THREADS, value) }

    var themeMode: String
        get() = prefs.getString(KEY_THEME_MODE, "PTYXIS") ?: "PTYXIS"
        set(value) = edit { putString(KEY_THEME_MODE, value) }

    var accentColor: String
        get() = prefs.getString(KEY_ACCENT_COLOR, "dynamic") ?: "dynamic"
        set(value) = edit { putString(KEY_ACCENT_COLOR, value) }

    var disableThinking: Boolean
        get() = prefs.getBoolean(KEY_DISABLE_THINKING, true)
        set(value) = edit { putBoolean(KEY_DISABLE_THINKING, value) }

    var mathLatexHints: Boolean
        get() = prefs.getBoolean(KEY_MATH_LATEX_HINTS, false)
        set(value) = edit { putBoolean(KEY_MATH_LATEX_HINTS, value) }

    var translatorFrom: String
        get() = prefs.getString(KEY_TRANSLATOR_FROM, "en") ?: "en"
        set(value) = edit { putString(KEY_TRANSLATOR_FROM, value) }

    var translatorTo: String
        get() = prefs.getString(KEY_TRANSLATOR_TO, "es") ?: "es"
        set(value) = edit { putString(KEY_TRANSLATOR_TO, value) }

    var catppuccinAccent: String
        get() = prefs.getString(KEY_CATPPUCCIN_ACCENT, "mauve") ?: "mauve"
        set(value) = edit { putString(KEY_CATPPUCCIN_ACCENT, value) }

    var draculaAccent: String
        get() = prefs.getString(KEY_DRACULA_ACCENT, "purple") ?: "purple"
        set(value) = edit { putString(KEY_DRACULA_ACCENT, value) }

    var catppuccinFlavor: String
        get() = prefs.getString(KEY_CATPPUCCIN_FLAVOR, "mocha") ?: "mocha"
        set(value) = edit { putString(KEY_CATPPUCCIN_FLAVOR, value) }

    var ptyxisPalette: String
        get() = prefs.getString(KEY_PTYXIS_PALETTE, "cobalt_neon") ?: "cobalt_neon"
        set(value) = edit { putString(KEY_PTYXIS_PALETTE, value) }

    var monochromeAccents: Boolean
        get() = prefs.getBoolean(KEY_MONOCHROME_ACCENTS, false)
        set(value) = edit { putBoolean(KEY_MONOCHROME_ACCENTS, value) }

    var appFont: String
        get() = prefs.getString(KEY_APP_FONT, "turret_road") ?: "turret_road"
        set(value) = edit { putString(KEY_APP_FONT, value) }

    var fontScale: Float
        get() = prefs.getFloat(KEY_FONT_SCALE, 1.0f)
        set(value) = edit { putFloat(KEY_FONT_SCALE, value) }

    // 99 = "offload all layers"; only takes effect when useGpu is on.
    var gpuLayers: Int
        get() = prefs.getInt(KEY_GPU_LAYERS, 99)
        set(value) = edit { putInt(KEY_GPU_LAYERS, value) }

    var useGpu: Boolean
        get() = prefs.getBoolean(KEY_USE_GPU, false)
        set(value) = edit { putBoolean(KEY_USE_GPU, value) }

    // Defaults off: mapping the weights leaves them as file-backed pages the kernel
    // can evict under pressure, so the first reply stalls re-faulting them back in.
    // Reading the model into anonymous memory once is measurably quicker to first
    // token on phones. Users who are tight on RAM can turn it back on.
    var useMmap: Boolean
        get() = prefs.getBoolean(KEY_USE_MMAP, false)
        set(value) = edit { putBoolean(KEY_USE_MMAP, value) }

    var useMlock: Boolean
        get() = prefs.getBoolean(KEY_USE_MLOCK, false)
        set(value) = edit { putBoolean(KEY_USE_MLOCK, value) }

    var kvCacheQ8: Boolean
        get() = prefs.getBoolean(KEY_KV_CACHE_Q8, false)
        set(value) = edit { putBoolean(KEY_KV_CACHE_Q8, value) }
}

package com.jegly.offlineLLM.utils

import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity

class BiometricHelper(private val activity: FragmentActivity) {

    fun canAuthenticate(): BiometricStatus {
        return when (canAuthenticateWith(BiometricManager.Authenticators.BIOMETRIC_STRONG)) {
            BiometricManager.BIOMETRIC_SUCCESS -> BiometricStatus.AVAILABLE
            BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE -> BiometricStatus.NO_HARDWARE
            BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE -> BiometricStatus.UNAVAILABLE
            BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> BiometricStatus.NOT_ENROLLED
            else -> BiometricStatus.UNAVAILABLE
        }
    }

    /** Whether the device has a PIN, pattern or password to fall back on. */
    fun hasDeviceCredential(): Boolean =
        canAuthenticateWith(BiometricManager.Authenticators.DEVICE_CREDENTIAL) == BiometricManager.BIOMETRIC_SUCCESS

    private fun canAuthenticateWith(authenticators: Int): Int =
        BiometricManager.from(activity).canAuthenticate(authenticators)

    /** Asks for a biometric, or for the screen lock when [useDeviceCredential] is set. */
    fun authenticate(useDeviceCredential: Boolean, onSuccess: () -> Unit) {
        val executor = ContextCompat.getMainExecutor(activity)

        val callback = object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                super.onAuthenticationSucceeded(result)
                onSuccess()
            }
        }

        val promptInfo = BiometricPrompt.PromptInfo.Builder()
            .setTitle("offlineLLM")
            .setSubtitle("Authenticate to access your chats")
            .apply {
                if (useDeviceCredential) {
                    setAllowedAuthenticators(BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                } else {
                    setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
                    setNegativeButtonText("Cancel")
                }
            }
            .build()

        BiometricPrompt(activity, executor, callback).authenticate(promptInfo)
    }

    enum class BiometricStatus {
        AVAILABLE,
        NO_HARDWARE,
        UNAVAILABLE,
        NOT_ENROLLED
    }
}

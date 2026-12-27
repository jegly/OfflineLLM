package com.jegly.offlineLLM

import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.navigation.compose.rememberNavController
import com.jegly.offlineLLM.BuildConfig
import com.jegly.offlineLLM.data.repository.SettingsRepository
import com.jegly.offlineLLM.ui.navigation.NavGraph
import com.jegly.offlineLLM.ui.navigation.Routes
import com.jegly.offlineLLM.ui.theme.OfflineLLMTheme
import com.jegly.offlineLLM.ui.theme.ThemeMode
import com.jegly.offlineLLM.utils.BiometricHelper
import com.jegly.offlineLLM.utils.SignatureVerifier
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : FragmentActivity() {

    @Inject
    lateinit var settingsRepository: SettingsRepository

    private var isAuthenticated by mutableStateOf(false)
    private var authRequired by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        if (!BuildConfig.DEBUG && !SignatureVerifier(this).isSignedByTrustedCert()) {
            android.app.AlertDialog.Builder(this)
                .setTitle("Unverified App")
                .setMessage("This app has been modified or re-signed and cannot run to protect your data.")
                .setCancelable(false)
                .setPositiveButton("Exit") { _, _ -> finish() }
                .show()
            return
        }

        authRequired = settingsRepository.biometricLock
        applyWindowSecurityToggles()

        // onResume() follows and shows the prompt.
        if (!authRequired) isAuthenticated = true

        val themeModeState = mutableStateOf(
            try { ThemeMode.valueOf(settingsRepository.themeMode) }
            catch (_: Exception) { ThemeMode.PTYXIS }
        )
        val accentColorState = mutableStateOf(settingsRepository.accentColor)
        val catppuccinAccentState = mutableStateOf(settingsRepository.catppuccinAccent)
        val draculaAccentState = mutableStateOf(settingsRepository.draculaAccent)
        val catppuccinFlavorState = mutableStateOf(settingsRepository.catppuccinFlavor)
        val ptyxisPaletteState = mutableStateOf(settingsRepository.ptyxisPalette)
        val monochromeAccentsState = mutableStateOf(settingsRepository.monochromeAccents)
        val appFontState = mutableStateOf(settingsRepository.appFont)
        val fontScaleState = mutableStateOf(settingsRepository.fontScale)

        setContent {
            val themeMode by themeModeState

            // Apply changes made in Settings as they happen.
            LaunchedEffect(Unit) {
                settingsRepository.revision.collect {
                    try {
                        val mode = ThemeMode.valueOf(settingsRepository.themeMode)
                        if (mode != themeModeState.value) {
                            themeModeState.value = mode
                        }
                        val newAccent = settingsRepository.accentColor
                        if (newAccent != accentColorState.value) {
                            accentColorState.value = newAccent
                        }
                        val newCatppuccin = settingsRepository.catppuccinAccent
                        if (newCatppuccin != catppuccinAccentState.value) {
                            catppuccinAccentState.value = newCatppuccin
                        }
                        val newDracula = settingsRepository.draculaAccent
                        if (newDracula != draculaAccentState.value) {
                            draculaAccentState.value = newDracula
                        }
                        val newCatppuccinFlavor = settingsRepository.catppuccinFlavor
                        if (newCatppuccinFlavor != catppuccinFlavorState.value) {
                            catppuccinFlavorState.value = newCatppuccinFlavor
                        }
                        val newPtyxisPalette = settingsRepository.ptyxisPalette
                        if (newPtyxisPalette != ptyxisPaletteState.value) {
                            ptyxisPaletteState.value = newPtyxisPalette
                        }
                        val newMonochromeAccents = settingsRepository.monochromeAccents
                        if (newMonochromeAccents != monochromeAccentsState.value) {
                            monochromeAccentsState.value = newMonochromeAccents
                        }
                        val newAppFont = settingsRepository.appFont
                        if (newAppFont != appFontState.value) {
                            appFontState.value = newAppFont
                        }
                        val newFontScale = settingsRepository.fontScale
                        if (newFontScale != fontScaleState.value) {
                            fontScaleState.value = newFontScale
                        }

                        // Keep security flags in sync with settings toggles.
                        applyWindowSecurityToggles()

                        authRequired = settingsRepository.biometricLock
                        if (!authRequired) {
                            isAuthenticated = true
                        }
                    } catch (_: Exception) {}
                }
            }


            OfflineLLMTheme(
                themeMode = themeMode,
                accentColorKey = accentColorState.value,
                catppuccinFlavorKey = catppuccinFlavorState.value,
                catppuccinAccentKey = catppuccinAccentState.value,
                draculaAccentKey = draculaAccentState.value,
                ptyxisPaletteKey = ptyxisPaletteState.value,
                monochromeAccents = monochromeAccentsState.value,
                appFontKey = appFontState.value,
                fontScale = fontScaleState.value,
            ) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    if (isAuthenticated) {
                        Box(modifier = Modifier.safeDrawingPadding()) {
                            val navController = rememberNavController()
                            val startDest = if (settingsRepository.onboardingComplete) {
                                Routes.Chat.route
                            } else {
                                Routes.Onboarding.route
                            }
                            NavGraph(
                                navController = navController,
                                startDestination = startDest,
                            )
                        }
                    } else if (authRequired) {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(
                                    text = "Authentication required",
                                    style = MaterialTheme.typography.bodyLarge,
                                )
                                Button(
                                    onClick = { authenticate() },
                                    modifier = Modifier.padding(top = 16.dp),
                                ) {
                                    Text("Unlock")
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        authRequired = settingsRepository.biometricLock
        applyWindowSecurityToggles()

        if (authRequired && !isAuthenticated) {
            authenticate()
        } else if (!authRequired) {
            isAuthenticated = true
        }
    }

    override fun onPause() {
        super.onPause()
        val shouldAutoLock =
            settingsRepository.biometricLock && settingsRepository.autoLockOnBackgroundEnabled
        if (shouldAutoLock) {
            isAuthenticated = false
        }
    }

    /**
     * Only a successful prompt unlocks. Errors, including the lockout after too many failed
     * attempts, leave the app locked with a button to try again.
     */
    private fun authenticate() {
        val helper = BiometricHelper(this)
        when {
            helper.canAuthenticate() == BiometricHelper.BiometricStatus.AVAILABLE ->
                helper.authenticate(useDeviceCredential = false) { isAuthenticated = true }
            helper.hasDeviceCredential() ->
                helper.authenticate(useDeviceCredential = true) { isAuthenticated = true }
            // No biometrics and no screen lock: nothing on the device can verify anyone,
            // and refusing would lock the owner out of their chats for good.
            else -> isAuthenticated = true
        }
    }

    private fun applyWindowSecurityToggles() {
        if (settingsRepository.screenshotProtectionEnabled) {
            window.setFlags(
                WindowManager.LayoutParams.FLAG_SECURE,
                WindowManager.LayoutParams.FLAG_SECURE
            )
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }

        val content = window.decorView
        // Drops touches that arrive while another app's window covers this one.
        content.filterTouchesWhenObscured = settingsRepository.tapjackingProtectionEnabled
        if (Build.VERSION.SDK_INT >= 34) {
            // Always explicit: left on auto, the touch filter above would turn this on too.
            // Assistive tools such as TalkBack are exempt from it.
            val sensitive = Build.VERSION.SDK_INT >= 36 && settingsRepository.sensitiveDataAccessibilityEnabled
            content.setAccessibilityDataSensitive(
                if (sensitive) View.ACCESSIBILITY_DATA_SENSITIVE_YES else View.ACCESSIBILITY_DATA_SENSITIVE_NO
            )
        }
    }
}

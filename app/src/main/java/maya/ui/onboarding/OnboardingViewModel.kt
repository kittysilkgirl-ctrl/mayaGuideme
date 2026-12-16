package maya.ui.onboarding

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.io.IOException
import java.security.GeneralSecurityException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import maya.core.storage.SecurePreferencesStore

/**
 * Value bundle for optional Personal Gemini and Personal what3words BYOK keys.
 */
data class ByokFormValues(
    val geminiApiKey: String? = null,
    val what3wordsApiKey: String? = null
)

/**
 * Immutable UI state representing the first-run telemetry consent gate and
 * optional Bring-Your-Own-Key (BYOK) personal API keys.
 */
data class OnboardingUiState(
    val isLoading: Boolean = true,
    val consentGranted: Boolean = false,
    val showConsentDialog: Boolean = false,
    val showByokSetup: Boolean = false,
    val geminiApiKey: String? = null,
    val what3wordsApiKey: String? = null,
    val shouldExitApp: Boolean = false,
    val storageError: String? = null
)

/**
 * ViewModel orchestrating the mandatory first-run consent gate and optional personal BYOK key setup.
 *
 * Depends strictly on [SecurePreferencesStore] so it remains completely decoupled from
 * Android Keystore / DataStore in tests and previews.
 */
class OnboardingViewModel(
    private val preferencesStore: SecurePreferencesStore,
    externalScope: CoroutineScope? = null
) : ViewModel() {

    private val scope: CoroutineScope = externalScope ?: viewModelScope

    private val _uiState = MutableStateFlow(OnboardingUiState())
    val uiState: StateFlow<OnboardingUiState> = _uiState.asStateFlow()

    init {
        observePreferences()
    }

    private fun observePreferences() {
        scope.launch {
            combine(
                preferencesStore.consentGrantedFlow,
                preferencesStore.geminiApiKeyFlow,
                preferencesStore.what3wordsApiKeyFlow
            ) { consentGranted, geminiKey, what3wordsKey ->
                Triple(consentGranted, geminiKey, what3wordsKey)
            }.collect { (consentGranted, geminiKey, what3wordsKey) ->
                _uiState.update { current ->
                    current.copy(
                        isLoading = false,
                        consentGranted = consentGranted,
                        showConsentDialog = !consentGranted && !current.shouldExitApp,
                        geminiApiKey = geminiKey,
                        what3wordsApiKey = what3wordsKey
                    )
                }
            }
        }
    }

    /**
     * Persists `consentGranted = true`, initializes the encrypted anonymous `installId`,
     * and advances to optional BYOK setup.
     */
    fun acceptConsent() {
        scope.launch {
            runStorageWrite(STORAGE_CONSENT_ERROR) {
                preferencesStore.setConsentGranted(true)
                preferencesStore.getOrCreateInstallId()
                _uiState.update { current ->
                    current.copy(
                        consentGranted = true,
                        showConsentDialog = false,
                        showByokSetup = true,
                        shouldExitApp = false,
                        storageError = null
                    )
                }
            }
        }
    }

    /**
     * Records declined telemetry consent and signals the host Activity to exit cleanly.
     */
    fun declineConsent() {
        scope.launch {
            try {
                preferencesStore.setConsentGranted(false)
            } catch (_: IOException) {
                // Consent remains false and app exits cleanly below.
            } catch (_: GeneralSecurityException) {
                // Consent remains false and app exits cleanly below.
            }
            _uiState.update { current ->
                current.copy(
                    consentGranted = false,
                    showConsentDialog = false,
                    showByokSetup = false,
                    shouldExitApp = true
                )
            }
        }
    }

    /**
     * Surgically updates or clears changed personal BYOK keys (resetting only the modified
     * channel's 24-hour quota latch) and closes the dialog.
     */
    fun saveByokKeys(
        geminiApiKey: String?,
        what3wordsApiKey: String?
    ) {
        scope.launch {
            runStorageWrite(STORAGE_BYOK_ERROR) {
                val normalizedGemini = geminiApiKey?.trim()?.takeIf { it.isNotEmpty() }
                val normalizedWhat3words = what3wordsApiKey?.trim()?.takeIf { it.isNotEmpty() }
                val previous = _uiState.value

                if (normalizedGemini != previous.geminiApiKey || normalizedGemini != null) {
                    preferencesStore.setGeminiApiKey(normalizedGemini)
                }
                if (normalizedWhat3words != previous.what3wordsApiKey || normalizedWhat3words != null) {
                    preferencesStore.setWhat3wordsApiKey(normalizedWhat3words)
                }

                _uiState.update { current ->
                    current.copy(
                        geminiApiKey = normalizedGemini,
                        what3wordsApiKey = normalizedWhat3words,
                        showByokSetup = false,
                        storageError = null
                    )
                }
            }
        }
    }

    /**
     * Dismisses the optional BYOK setup dialog without altering existing saved keys.
     */
    fun skipByokSetup() {
        _uiState.update { current ->
            current.copy(showByokSetup = false)
        }
    }

    /**
     * Reopens the optional BYOK dialog from post-consent settings.
     */
    fun openByokSettings() {
        _uiState.update { current ->
            if (current.consentGranted) {
                current.copy(showByokSetup = true)
            } else {
                current
            }
        }
    }

    /**
     * Clears any transient [OnboardingUiState.storageError] after user acknowledgement.
     */
    fun dismissStorageError() {
        _uiState.update { current ->
            current.copy(storageError = null)
        }
    }

    private suspend fun runStorageWrite(
        fallbackMessage: String,
        action: suspend () -> Unit
    ) {
        try {
            action()
        } catch (_: IOException) {
            _uiState.update { it.copy(storageError = fallbackMessage) }
        } catch (_: GeneralSecurityException) {
            _uiState.update { it.copy(storageError = fallbackMessage) }
        }
    }

    private companion object {
        const val STORAGE_CONSENT_ERROR = "Unable to save consent securely. Please try again."
        const val STORAGE_BYOK_ERROR = "Unable to save API keys securely. Please try again."
    }
}

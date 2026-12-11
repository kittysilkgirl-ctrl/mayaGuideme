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
 * Value bundle for optional BYOK and hosted `maya-spatial-edge` endpoint overrides.
 */
data class ByokFormValues(
    val geminiApiKey: String? = null,
    val what3wordsApiKey: String? = null,
    val edgeBaseUrl: String? = null,
    val edgeApiKey: String? = null
)

/**
 * Immutable UI state representing the first-run telemetry consent gate,
 * optional Bring-Your-Own-Key (BYOK) API keys, and optional `maya-spatial-edge` overrides.
 */
data class OnboardingUiState(
    val isLoading: Boolean = true,
    val consentGranted: Boolean = false,
    val showConsentDialog: Boolean = false,
    val showByokSetup: Boolean = false,
    val geminiApiKey: String? = null,
    val what3wordsApiKey: String? = null,
    val edgeBaseUrl: String? = null,
    val edgeApiKey: String? = null,
    val shouldExitApp: Boolean = false,
    val storageError: String? = null
)

/**
 * ViewModel orchestrating the mandatory first-run consent gate, optional BYOK key setup,
 * and optional runtime overrides for the hosted `maya-spatial-edge` service.
 *
 * Depends strictly on the [SecurePreferencesStore] interface so it remains completely
 * decoupled from Android Keystore / DataStore in tests and previews.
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

    /**
     * Collects consent, BYOK keys, and spatial-edge override streams from [preferencesStore] into [uiState].
     * Re-surfaces the mandatory consent dialog whenever persisted consent is false and exit was not chosen.
     *
     * Verified by:
     * - OnboardingViewModelTest.`first run without consent displays mandatory consent dialog and blocks main screen`
     * - OnboardingViewModelTest.`returning user with persisted consent skips consent and BYOK dialogs`
     */
    private fun observePreferences() {
        scope.launch {
            val byokFlow = combine(
                preferencesStore.consentGrantedFlow,
                preferencesStore.geminiApiKeyFlow,
                preferencesStore.what3wordsApiKeyFlow
            ) { consentGranted, geminiKey, what3wordsKey ->
                Triple(consentGranted, geminiKey, what3wordsKey)
            }
            val edgeFlow = combine(
                preferencesStore.edgeBaseUrlFlow,
                preferencesStore.edgeApiKeyFlow
            ) { edgeBaseUrl, edgeApiKey ->
                edgeBaseUrl to edgeApiKey
            }
            combine(byokFlow, edgeFlow) { byok, edge ->
                PersistedCredentials(
                    consentGranted = byok.first,
                    geminiKey = byok.second,
                    what3wordsKey = byok.third,
                    edgeBaseUrl = edge.first,
                    edgeApiKey = edge.second
                )
            }.collect { creds ->
                _uiState.update { current ->
                    current.copy(
                        isLoading = false,
                        consentGranted = creds.consentGranted,
                        showConsentDialog = !creds.consentGranted && !current.shouldExitApp,
                        geminiApiKey = creds.geminiKey,
                        what3wordsApiKey = creds.what3wordsKey,
                        edgeBaseUrl = creds.edgeBaseUrl,
                        edgeApiKey = creds.edgeApiKey
                    )
                }
            }
        }
    }

    /**
     * Persists consentGranted = true and advances to optional BYOK setup.
     * Traps [IOException] and [GeneralSecurityException] into [OnboardingUiState.storageError]
     * while keeping the consent gate closed.
     *
     * Verified by:
     * - OnboardingViewModelTest.`accepting consent persists consentGranted true and opens optional BYOK setup`
     * - OnboardingViewModelTest.`storage failure during consent persistence surfaces error and keeps consent blocked`
     */
    fun acceptConsent() {
        scope.launch {
            runStorageWrite(STORAGE_CONSENT_ERROR) {
                preferencesStore.setConsentGranted(true)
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
     * Still exits even if storage write fails so consent can never be bypassed.
     *
     * Verified by:
     * - OnboardingViewModelTest.`declining consent keeps consent false and signals application exit`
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
     * Trims and persists optional BYOK keys and `maya-spatial-edge` endpoint overrides,
     * clearing blank entries, then closes the dialog. Traps storage failures into [OnboardingUiState.storageError].
     *
     * Verified by:
     * - OnboardingViewModelTest.`saving optional BYOK keys trims and persists keys then closes BYOK dialog`
     * - OnboardingViewModelTest.`saving blank BYOK keys clears previously configured keys`
     */
    fun saveByokKeys(
        geminiApiKey: String?,
        what3wordsApiKey: String?,
        edgeBaseUrl: String? = null,
        edgeApiKey: String? = null
    ) {
        scope.launch {
            runStorageWrite(STORAGE_BYOK_ERROR) {
                val normalizedGemini = geminiApiKey?.trim()?.takeIf { it.isNotEmpty() }
                val normalizedWhat3words = what3wordsApiKey?.trim()?.takeIf { it.isNotEmpty() }
                val normalizedEdgeUrl = edgeBaseUrl?.trim()?.takeIf { it.isNotEmpty() }
                val normalizedEdgeKey = edgeApiKey?.trim()?.takeIf { it.isNotEmpty() }

                preferencesStore.setGeminiApiKey(normalizedGemini)
                preferencesStore.setWhat3wordsApiKey(normalizedWhat3words)
                preferencesStore.setEdgeBaseUrl(normalizedEdgeUrl)
                preferencesStore.setEdgeApiKey(normalizedEdgeKey)

                _uiState.update { current ->
                    current.copy(
                        geminiApiKey = normalizedGemini,
                        what3wordsApiKey = normalizedWhat3words,
                        edgeBaseUrl = normalizedEdgeUrl,
                        edgeApiKey = normalizedEdgeKey,
                        showByokSetup = false,
                        storageError = null
                    )
                }
            }
        }
    }

    /**
     * Dismisses the optional BYOK setup dialog without altering existing saved keys.
     *
     * Verified by:
     * - OnboardingViewModelTest.`skipping optional BYOK keys closes setup and leaves keys null for defaults`
     */
    fun skipByokSetup() {
        _uiState.update { current ->
            current.copy(showByokSetup = false)
        }
    }

    /**
     * Reopens the optional BYOK dialog from post-consent settings.
     * Ignored when mandatory telemetry consent has not yet been granted.
     *
     * Verified by:
     * - OnboardingViewModelTest.`openByokSettings only opens dialog when consent is already granted`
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
     *
     * Verified by:
     * - OnboardingViewModelTest.`storage failure during consent persistence surfaces error and keeps consent blocked`
     */
    fun dismissStorageError() {
        _uiState.update { current ->
            current.copy(storageError = null)
        }
    }

    /**
     * Executes a secure preference write and traps I/O or Keystore failures into [OnboardingUiState.storageError].
     *
     * Verified by:
     * - OnboardingViewModelTest.`storage failure during consent persistence surfaces error and keeps consent blocked`
     */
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

    private data class PersistedCredentials(
        val consentGranted: Boolean,
        val geminiKey: String?,
        val what3wordsKey: String?,
        val edgeBaseUrl: String?,
        val edgeApiKey: String?
    )

    private companion object {
        const val STORAGE_CONSENT_ERROR = "Unable to save consent securely. Please try again."
        const val STORAGE_BYOK_ERROR = "Unable to save API keys securely. Please try again."
    }
}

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
 * Deterministic sequential first-run onboarding state machine (`0.1.0-rc2` Gold-review hardening).
 *
 * Prevents modal dialog stacking and keeps optional BYOK configuration strictly out of first-run
 * onboarding (`ConsentRequired -> PermissionRequest -> Ready`).
 */
sealed interface OnboardingStep {
    data object Loading : OnboardingStep
    data object ConsentRequired : OnboardingStep
    data object PermissionRequest : OnboardingStep
    data object Ready : OnboardingStep
}

/**
 * Value bundle for optional Personal Gemini and Personal what3words BYOK keys.
 */
data class ByokFormValues(
    val geminiApiKey: String? = null,
    val what3wordsApiKey: String? = null
)

/**
 * Explicit user edit intent for a masked personal BYOK channel so leaving a masked field blank
 * preserves an already-saved key rather than accidentally wiping it (`rc4-gold-honesty-and-opsec-hardening`
 * Scenario 4).
 */
sealed interface ByokKeyEditIntent {
    data object KeepExisting : ByokKeyEditIntent
    data class Replace(val newKey: String) : ByokKeyEditIntent
    data object ClearSaved : ByokKeyEditIntent
}

/**
 * Immutable UI state representing the deterministic [OnboardingStep] sequence and
 * Settings-invoked Bring-Your-Own-Key (BYOK) personal API keys.
 */
data class OnboardingUiState(
    val step: OnboardingStep = OnboardingStep.Loading,
    val consentGranted: Boolean = false,
    val showByokSetup: Boolean = false,
    val geminiApiKey: String? = null,
    val what3wordsApiKey: String? = null,
    val shouldExitApp: Boolean = false,
    val storageError: String? = null
) {
    val isLoading: Boolean
        get() = step == OnboardingStep.Loading

    val showConsentDialog: Boolean
        get() = step == OnboardingStep.ConsentRequired && !shouldExitApp

    val hasSavedGeminiKey: Boolean
        get() = !geminiApiKey.isNullOrBlank()

    val hasSavedWhat3wordsKey: Boolean
        get() = !what3wordsApiKey.isNullOrBlank()
}

/**
 * ViewModel orchestrating the calm sequential first-run consent/permission state machine
 * and post-consent Settings BYOK key management.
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

    private var permissionsEvaluatedForSession: Boolean = false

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
                if (!consentGranted) {
                    permissionsEvaluatedForSession = false
                }
                _uiState.update { current ->
                    val nextStep = when {
                        !consentGranted -> OnboardingStep.ConsentRequired
                        permissionsEvaluatedForSession -> OnboardingStep.Ready
                        else -> OnboardingStep.PermissionRequest
                    }
                    current.copy(
                        step = nextStep,
                        consentGranted = consentGranted,
                        showByokSetup = if (consentGranted) current.showByokSetup else false,
                        geminiApiKey = geminiKey,
                        what3wordsApiKey = what3wordsKey
                    )
                }
            }
        }
    }

    /**
     * Persists `consentGranted = true`, initializes the encrypted anonymous `installId`,
     * closes the consent dialog cleanly, and advances strictly to [OnboardingStep.PermissionRequest]
     * without opening the optional BYOK dialog during first-run onboarding.
     */
    fun acceptConsent() {
        scope.launch {
            runStorageWrite(STORAGE_CONSENT_ERROR) {
                preferencesStore.setConsentGranted(true)
                preferencesStore.getOrCreateInstallId()
                _uiState.update { current ->
                    val nextStep = if (permissionsEvaluatedForSession) {
                        OnboardingStep.Ready
                    } else {
                        OnboardingStep.PermissionRequest
                    }
                    current.copy(
                        step = nextStep,
                        consentGranted = true,
                        showByokSetup = false,
                        shouldExitApp = false,
                        storageError = null
                    )
                }
            }
        }
    }

    /**
     * Marks the initial runtime permission evaluation/request step complete and transitions
     * from [OnboardingStep.PermissionRequest] to [OnboardingStep.Ready].
     */
    fun onRuntimePermissionsResolved() {
        permissionsEvaluatedForSession = true
        _uiState.update { current ->
            if (current.consentGranted) {
                current.copy(step = OnboardingStep.Ready)
            } else {
                current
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
            permissionsEvaluatedForSession = false
            _uiState.update { current ->
                current.copy(
                    step = OnboardingStep.ConsentRequired,
                    consentGranted = false,
                    showByokSetup = false,
                    shouldExitApp = true
                )
            }
        }
    }

    /**
     * Applies explicit masked BYOK channel intents ([ByokKeyEditIntent.KeepExisting],
     * [ByokKeyEditIntent.Replace], or [ByokKeyEditIntent.ClearSaved]) so only modified channels
     * write to [SecurePreferencesStore] or reset their 24-hour quota latch.
     */
    fun applyByokEdits(
        geminiIntent: ByokKeyEditIntent,
        what3wordsIntent: ByokKeyEditIntent
    ) {
        scope.launch {
            runStorageWrite(STORAGE_BYOK_ERROR) {
                val previous = _uiState.value
                val nextGemini = applyChannelIntent(
                    intent = geminiIntent,
                    existing = previous.geminiApiKey,
                    persist = preferencesStore::setGeminiApiKey
                )
                val nextW3w = applyChannelIntent(
                    intent = what3wordsIntent,
                    existing = previous.what3wordsApiKey,
                    persist = preferencesStore::setWhat3wordsApiKey
                )
                _uiState.update { current ->
                    current.copy(
                        geminiApiKey = nextGemini,
                        what3wordsApiKey = nextW3w,
                        showByokSetup = false,
                        storageError = null
                    )
                }
            }
        }
    }

    /**
     * Surgically updates or clears changed personal BYOK keys (resetting only the modified
     * channel's 24-hour quota latch) and closes the Settings modal.
     */
    fun saveByokKeys(
        geminiApiKey: String?,
        what3wordsApiKey: String?
    ) {
        val geminiTrimmed = geminiApiKey?.trim()?.takeIf { it.isNotEmpty() }
        val w3wTrimmed = what3wordsApiKey?.trim()?.takeIf { it.isNotEmpty() }
        applyByokEdits(
            geminiIntent = geminiTrimmed?.let(ByokKeyEditIntent::Replace) ?: ByokKeyEditIntent.ClearSaved,
            what3wordsIntent = w3wTrimmed?.let(ByokKeyEditIntent::Replace) ?: ByokKeyEditIntent.ClearSaved
        )
    }

    /**
     * Dismisses the optional BYOK Settings modal without altering existing saved keys.
     */
    fun skipByokSetup() {
        _uiState.update { current ->
            current.copy(showByokSetup = false)
        }
    }

    /**
     * Opens the optional Personal API Keys modal from post-consent Settings (or HTTP 429 action).
     */
    fun openByokSettings() {
        _uiState.update { current ->
            if (current.consentGranted && current.step != OnboardingStep.ConsentRequired) {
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

private suspend fun applyChannelIntent(
    intent: ByokKeyEditIntent,
    existing: String?,
    persist: suspend (String?) -> Unit
): String? = when (intent) {
    ByokKeyEditIntent.KeepExisting -> existing
    ByokKeyEditIntent.ClearSaved -> {
        if (existing != null) {
            persist(null)
        }
        null
    }
    is ByokKeyEditIntent.Replace -> {
        val normalized = intent.newKey.trim().takeIf { it.isNotEmpty() }
        if (normalized == null) {
            existing
        } else {
            persist(normalized)
            normalized
        }
    }
}

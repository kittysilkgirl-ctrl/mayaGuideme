package maya.core.storage

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import maya.domain.quota.QuotaChannel
import maya.domain.quota.QuotaWarningLatch

/**
 * Contract for securely persisting user consent, anonymous install identifier, privacy-first
 * coordinate visibility default, per-channel 24-hour quota warning latches, and optional user-entered
 * Bring-Your-Own-Key (BYOK) credentials.
 *
 * Zero developer or server API keys are compiled into or pre-populated in the Android client.
 */
interface SecurePreferencesStore {

    val consentGrantedFlow: Flow<Boolean>

    val geminiApiKeyFlow: Flow<String?>

    val what3wordsApiKeyFlow: Flow<String?>

    /**
     * Exact location text visibility flag (`show_exact_coordinates`). Defaults to `true` per
     * `DEC-007` / `DEC-008` (`maya-send-me.yaml` Scenario 3) so coordinates remain visible until
     * the user manually hides them.
     */
    val showExactCoordinatesFlow: Flow<Boolean>
        get() = flowOf(true)

    suspend fun setConsentGranted(granted: Boolean)

    suspend fun setGeminiApiKey(apiKey: String?)

    suspend fun setWhat3wordsApiKey(apiKey: String?)

    suspend fun setShowExactCoordinates(visible: Boolean) = Unit

    suspend fun getOrCreateInstallId(): String

    suspend fun getQuotaWarningLatch(channel: QuotaChannel): QuotaWarningLatch

    suspend fun setQuotaWarningLatch(latch: QuotaWarningLatch)

    suspend fun resetQuotaWarningLatch(channel: QuotaChannel)

    suspend fun clear()
}

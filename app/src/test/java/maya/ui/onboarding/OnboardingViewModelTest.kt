package maya.ui.onboarding

import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import maya.core.storage.InMemorySecurePreferencesStore
import maya.core.storage.SecurePreferencesStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * BDD and TDD tests for [OnboardingViewModel] mapped 1:1 to
 * `okf/.okf/requirements/first-run-consent-and-api-keys.yaml`.
 */
class OnboardingViewModelTest {

    private lateinit var testScope: CoroutineScope

    @Before
    fun setUp() {
        testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        testScope.cancel()
    }

    /**
     * Requirement: first-run-consent-and-api-keys / Scenario 1 (shows-mandatory-telemetry-consent-dialog).
     */
    @Test
    fun `first run without consent displays mandatory consent dialog and blocks main screen`() {
        // Given
        val store = InMemorySecurePreferencesStore(initialConsentGranted = false)

        // When
        val viewModel = OnboardingViewModel(store, testScope)
        val state = viewModel.uiState.value

        // Then
        assertFalse(state.isLoading)
        assertFalse(state.consentGranted)
        assertTrue(state.showConsentDialog)
        assertFalse(state.showByokSetup)
        assertFalse(state.shouldExitApp)
    }

    /**
     * Requirement: first-run-consent-and-api-keys / Scenario 2 (accept-consent-and-proceed-to-api-key-setup).
     */
    @Test
    fun `accepting consent persists consentGranted true and opens optional BYOK setup`() = runBlocking {
        // Given
        val store = InMemorySecurePreferencesStore(initialConsentGranted = false)
        val viewModel = OnboardingViewModel(store, testScope)

        // When
        viewModel.acceptConsent()
        val state = viewModel.uiState.value

        // Then
        assertTrue(store.consentGrantedFlow.first())
        assertTrue(state.consentGranted)
        assertFalse(state.showConsentDialog)
        assertTrue(state.showByokSetup)
        assertFalse(state.shouldExitApp)
    }

    /**
     * Requirement: first-run-consent-and-api-keys / Scenario 3 (decline-consent-blocks-application).
     */
    @Test
    fun `declining consent keeps consent false and signals application exit`() = runBlocking {
        // Given
        val store = InMemorySecurePreferencesStore(initialConsentGranted = false)
        val viewModel = OnboardingViewModel(store, testScope)

        // When
        viewModel.declineConsent()
        val state = viewModel.uiState.value

        // Then
        assertFalse(store.consentGrantedFlow.first())
        assertFalse(state.consentGranted)
        assertFalse(state.showConsentDialog)
        assertFalse(state.showByokSetup)
        assertTrue(state.shouldExitApp)
    }

    /**
     * Requirement: first-run-consent-and-api-keys / Scenario 4 (skip-optional-api-keys-uses-defaults).
     */
    @Test
    fun `skipping optional BYOK keys closes setup and leaves keys null for defaults`() = runBlocking {
        // Given
        val store = InMemorySecurePreferencesStore(initialConsentGranted = false)
        val viewModel = OnboardingViewModel(store, testScope)
        viewModel.acceptConsent()

        // When
        viewModel.skipByokSetup()
        val state = viewModel.uiState.value

        // Then
        assertTrue(state.consentGranted)
        assertFalse(state.showByokSetup)
        assertNull(state.geminiApiKey)
        assertNull(state.what3wordsApiKey)
        assertNull(store.geminiApiKeyFlow.first())
        assertNull(store.what3wordsApiKeyFlow.first())
    }

    /**
     * Requirement: first-run-consent-and-api-keys / Scenario 5 (configure-optional-api-keys).
     */
    @Test
    fun `saving optional BYOK keys trims and persists keys then closes BYOK dialog`() = runBlocking {
        // Given
        val store = InMemorySecurePreferencesStore(initialConsentGranted = false)
        val viewModel = OnboardingViewModel(store, testScope)
        viewModel.acceptConsent()

        // When
        viewModel.saveByokKeys("  my-gemini-key  ", "  my-w3w-key  ")
        val state = viewModel.uiState.value

        // Then
        assertEquals("my-gemini-key", state.geminiApiKey)
        assertEquals("my-w3w-key", state.what3wordsApiKey)
        assertEquals("my-gemini-key", store.geminiApiKeyFlow.first())
        assertEquals("my-w3w-key", store.what3wordsApiKeyFlow.first())
        assertFalse(state.showByokSetup)
    }

    @Test
    fun `saving blank BYOK keys clears previously configured keys`() = runBlocking {
        // Given
        val store = InMemorySecurePreferencesStore(
            initialConsentGranted = true,
            initialGeminiApiKey = "old-gemini",
            initialWhat3wordsApiKey = "old-w3w"
        )
        val viewModel = OnboardingViewModel(store, testScope)
        viewModel.openByokSettings()

        // When
        viewModel.saveByokKeys("   ", "")
        val state = viewModel.uiState.value

        // Then
        assertNull(state.geminiApiKey)
        assertNull(state.what3wordsApiKey)
        assertNull(store.geminiApiKeyFlow.first())
        assertNull(store.what3wordsApiKeyFlow.first())
        assertFalse(state.showByokSetup)
    }

    @Test
    fun `returning user with persisted consent skips consent and BYOK dialogs`() {
        // Given
        val store = InMemorySecurePreferencesStore(
            initialConsentGranted = true,
            initialGeminiApiKey = "saved-gemini",
            initialWhat3wordsApiKey = null
        )

        // When
        val viewModel = OnboardingViewModel(store, testScope)
        val state = viewModel.uiState.value

        // Then
        assertFalse(state.isLoading)
        assertTrue(state.consentGranted)
        assertFalse(state.showConsentDialog)
        assertFalse(state.showByokSetup)
        assertEquals("saved-gemini", state.geminiApiKey)
        assertNull(state.what3wordsApiKey)
    }

    @Test
    fun `openByokSettings only opens dialog when consent is already granted`() {
        // Given
        val unconsentedStore = InMemorySecurePreferencesStore(initialConsentGranted = false)
        val unconsentedVm = OnboardingViewModel(unconsentedStore, testScope)
        val consentedStore = InMemorySecurePreferencesStore(initialConsentGranted = true)
        val consentedVm = OnboardingViewModel(consentedStore, testScope)

        // When
        unconsentedVm.openByokSettings()
        consentedVm.openByokSettings()

        // Then
        assertFalse(unconsentedVm.uiState.value.showByokSetup)
        assertTrue(consentedVm.uiState.value.showByokSetup)
    }

    @Test
    fun `storage failure during consent persistence surfaces error and keeps consent blocked`() {
        // Given
        val failingStore = FailingSecurePreferencesStore()
        val viewModel = OnboardingViewModel(failingStore, testScope)

        // When
        viewModel.acceptConsent()
        val stateAfterError = viewModel.uiState.value

        // Then
        assertFalse(stateAfterError.consentGranted)
        assertNotNull(stateAfterError.storageError)
        assertTrue(stateAfterError.showConsentDialog)

        // When dismissed
        viewModel.dismissStorageError()
        assertNull(viewModel.uiState.value.storageError)
    }

    private class FailingSecurePreferencesStore : SecurePreferencesStore {
        override val consentGrantedFlow: Flow<Boolean> = flowOf(false)
        override val geminiApiKeyFlow: Flow<String?> = flowOf(null)
        override val what3wordsApiKeyFlow: Flow<String?> = flowOf(null)

        override suspend fun setConsentGranted(granted: Boolean) {
            throw IOException("Disk full")
        }

        override suspend fun setGeminiApiKey(apiKey: String?) {
            throw IOException("Disk full")
        }

        override suspend fun setWhat3wordsApiKey(apiKey: String?) {
            throw IOException("Disk full")
        }

        override suspend fun getOrCreateInstallId(): String {
            throw IOException("Disk full")
        }

        override suspend fun getQuotaWarningLatch(
            channel: maya.domain.quota.QuotaChannel
        ): maya.domain.quota.QuotaWarningLatch {
            throw IOException("Disk full")
        }

        override suspend fun setQuotaWarningLatch(latch: maya.domain.quota.QuotaWarningLatch) {
            throw IOException("Disk full")
        }

        override suspend fun resetQuotaWarningLatch(channel: maya.domain.quota.QuotaChannel) {
            throw IOException("Disk full")
        }

        override suspend fun clear() {
            throw IOException("Disk full")
        }
    }
}

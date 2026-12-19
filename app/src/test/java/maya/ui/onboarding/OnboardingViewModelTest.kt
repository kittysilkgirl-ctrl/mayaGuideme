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
 * `okf/.okf/requirements/rc2-gold-review-hardening.yaml` (Scenarios 1 & 2) and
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
     * Requirement: rc2-gold-review-hardening / Scenario 1 (ConsentRequired initial state).
     */
    @Test
    fun `first run without consent enters ConsentRequired step and blocks main screen`() {
        // Given
        val store = InMemorySecurePreferencesStore(initialConsentGranted = false)

        // When
        val viewModel = OnboardingViewModel(store, testScope)
        val state = viewModel.uiState.value

        // Then
        assertEquals(OnboardingStep.ConsentRequired, state.step)
        assertFalse(state.isLoading)
        assertFalse(state.consentGranted)
        assertTrue(state.showConsentDialog)
        assertFalse(state.showByokSetup)
        assertFalse(state.shouldExitApp)
    }

    /**
     * Requirement: rc2-gold-review-hardening / Scenario 1
     * (calm-sequential-first-run-without-byok-interruption: ConsentRequired -> PermissionRequest -> Ready).
     */
    @Test
    fun `Scenario 1 accepting consent closes dialog without BYOK and advances sequentially to Ready`() =
        runBlocking {
            // Given
            val store = InMemorySecurePreferencesStore(initialConsentGranted = false)
            val viewModel = OnboardingViewModel(store, testScope)
            assertEquals(OnboardingStep.ConsentRequired, viewModel.uiState.value.step)

            // When: user reads and agrees to the mandatory telemetry consent dialog
            viewModel.acceptConsent()
            val afterConsent = viewModel.uiState.value

            // Then: consent persisted, consent dialog closed, step is PermissionRequest, NO BYOK dialog!
            assertTrue(store.consentGrantedFlow.first())
            assertTrue(afterConsent.consentGranted)
            assertFalse(afterConsent.showConsentDialog)
            assertFalse(afterConsent.showByokSetup)
            assertEquals(OnboardingStep.PermissionRequest, afterConsent.step)
            assertFalse(afterConsent.shouldExitApp)

            // When: runtime permission check/prompt finishes on host Activity
            viewModel.onRuntimePermissionsResolved()
            val readyState = viewModel.uiState.value

            // Then: advances to Ready with zero BYOK interruption
            assertEquals(OnboardingStep.Ready, readyState.step)
            assertFalse(readyState.showByokSetup)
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
     * Requirement: rc2-gold-review-hardening / Scenario 2 (Settings BYOK cancel/skip leaves defaults).
     */
    @Test
    fun `cancelling Settings BYOK modal closes setup and leaves keys null for managed edge defaults`() =
        runBlocking {
            // Given
            val store = InMemorySecurePreferencesStore(initialConsentGranted = true)
            val viewModel = OnboardingViewModel(store, testScope)
            viewModel.onRuntimePermissionsResolved()
            viewModel.openByokSettings()
            assertTrue(viewModel.uiState.value.showByokSetup)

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
     * Requirement: rc2-gold-review-hardening / Scenario 2 (byok-api-keys-configured-exclusively-in-settings).
     */
    @Test
    fun `Scenario 2 saving optional BYOK keys from Settings trims persists and closes modal cleanly`() =
        runBlocking {
            // Given
            val store = InMemorySecurePreferencesStore(initialConsentGranted = true)
            val viewModel = OnboardingViewModel(store, testScope)
            viewModel.onRuntimePermissionsResolved()
            viewModel.openByokSettings()
            assertTrue(viewModel.uiState.value.showByokSetup)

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

    /**
     * Requirement: rc4-gold-honesty-and-opsec-hardening / Scenario 4
     * (release-grade-masked-byok-dialog-with-flag-secure-and-explicit-clear).
     */
    @Test
    fun `RC4 Scenario 4 applyByokEdits preserves masked-unchanged key and clears only explicit channel`() =
        runBlocking {
            // Given: both personal keys are already saved in encrypted preferences
            val store = InMemorySecurePreferencesStore(
                initialConsentGranted = true,
                initialGeminiApiKey = "saved-gemini-secret",
                initialWhat3wordsApiKey = "saved-w3w-secret"
            )
            val viewModel = OnboardingViewModel(store, testScope)
            viewModel.onRuntimePermissionsResolved()
            assertTrue(viewModel.uiState.value.hasSavedGeminiKey)
            assertTrue(viewModel.uiState.value.hasSavedWhat3wordsKey)

            // When (1): user opens masked BYOK modal, leaves both inputs blank without tapping Clear, and saves
            viewModel.openByokSettings()
            val unchangedGemini = resolveByokEditIntent(
                typedInput = "",
                hasSavedKey = viewModel.uiState.value.hasSavedGeminiKey,
                markedForClear = false
            )
            val unchangedW3w = resolveByokEditIntent(
                typedInput = "   ",
                hasSavedKey = viewModel.uiState.value.hasSavedWhat3wordsKey,
                markedForClear = false
            )
            assertEquals(ByokKeyEditIntent.KeepExisting, unchangedGemini)
            assertEquals(ByokKeyEditIntent.KeepExisting, unchangedW3w)
            viewModel.applyByokEdits(unchangedGemini, unchangedW3w)

            // Then (1): both saved keys remain intact and modal closes cleanly
            assertEquals("saved-gemini-secret", store.geminiApiKeyFlow.first())
            assertEquals("saved-w3w-secret", store.what3wordsApiKeyFlow.first())
            assertFalse(viewModel.uiState.value.showByokSetup)

            // When (2): user explicitly taps Clear on Gemini only while leaving what3words unchanged
            viewModel.openByokSettings()
            val clearGemini = resolveByokEditIntent(
                typedInput = "",
                hasSavedKey = true,
                markedForClear = true
            )
            val keepW3w = resolveByokEditIntent(
                typedInput = "",
                hasSavedKey = true,
                markedForClear = false
            )
            assertEquals(ByokKeyEditIntent.ClearSaved, clearGemini)
            viewModel.applyByokEdits(clearGemini, keepW3w)

            // Then (2): Gemini key is cleared while what3words key remains untouched
            assertNull(store.geminiApiKeyFlow.first())
            assertFalse(viewModel.uiState.value.hasSavedGeminiKey)
            assertEquals("saved-w3w-secret", store.what3wordsApiKeyFlow.first())
            assertTrue(viewModel.uiState.value.hasSavedWhat3wordsKey)

            // When (3): user types a replacement key even after toggling Clear -> Replace wins
            val replaceIntent = resolveByokEditIntent(
                typedInput = "  AIzaReplacementKey999  ",
                hasSavedKey = false,
                markedForClear = true
            )
            assertEquals(ByokKeyEditIntent.Replace("AIzaReplacementKey999"), replaceIntent)
            viewModel.applyByokEdits(replaceIntent, ByokKeyEditIntent.KeepExisting)
            assertEquals("AIzaReplacementKey999", store.geminiApiKeyFlow.first())
            assertEquals("saved-w3w-secret", store.what3wordsApiKeyFlow.first())
        }

    @Test
    fun `returning user with persisted consent skips consent and BYOK dialogs and enters Ready`() {
        // Given
        val store = InMemorySecurePreferencesStore(
            initialConsentGranted = true,
            initialGeminiApiKey = "saved-gemini",
            initialWhat3wordsApiKey = null
        )

        // When
        val viewModel = OnboardingViewModel(store, testScope)
        assertEquals(OnboardingStep.PermissionRequest, viewModel.uiState.value.step)
        viewModel.onRuntimePermissionsResolved()
        val state = viewModel.uiState.value

        // Then
        assertEquals(OnboardingStep.Ready, state.step)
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
    fun `storage failure during consent persistence surfaces error and keeps ConsentRequired`() {
        // Given
        val failingStore = FailingSecurePreferencesStore()
        val viewModel = OnboardingViewModel(failingStore, testScope)

        // When
        viewModel.acceptConsent()
        val stateAfterError = viewModel.uiState.value

        // Then
        assertEquals(OnboardingStep.ConsentRequired, stateAfterError.step)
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

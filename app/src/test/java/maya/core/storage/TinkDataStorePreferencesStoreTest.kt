package maya.core.storage

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import java.security.GeneralSecurityException
import java.util.Base64
import java.util.UUID
import javax.crypto.AEADBadTagException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import maya.domain.quota.QuotaChannel
import maya.domain.quota.QuotaLatchStatus
import maya.domain.quota.QuotaScope
import maya.domain.quota.QuotaWarningLatch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * JVM unit tests verifying [TinkDataStorePreferencesStore] and [InMemorySecurePreferencesStore]
 * round-trip encryption, installId & per-channel [QuotaWarningLatch] persistence, and surgical
 * per-key recovery/reset.
 *
 * Mapped 1:1 to `pre-launch-free-keys-byok-and-release-branch.yaml` Scenarios 1, 2, and 3.
 */
class TinkDataStorePreferencesStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var testScope: CoroutineScope
    private lateinit var storeFile: File

    @Before
    fun setUp() {
        testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        storeFile = File(tempFolder.root, "maya_secure_prefs_test.preferences_pb")
    }

    @After
    fun tearDown() {
        testScope.cancel()
    }

    /**
     * Requirement: pre-launch-free-keys-byok-and-release-branch / Scenario 1
     * (out-of-the-box-free-tier-reconcile-zero-apk-secrets).
     */
    @Test
    fun `getOrCreateInstallId generates UUIDv4 once encrypts at rest and defaults latches to AVAILABLE`() =
        runBlocking {
            // Given
            val dataStore = createDataStore()
            val cipher = FakeValueCipher()
            val store = TinkDataStorePreferencesStore(dataStore, cipher, Dispatchers.Unconfined)

            // When
            val firstInstallId = store.getOrCreateInstallId()
            val secondInstallId = store.getOrCreateInstallId()
            val geminiLatch = store.getQuotaWarningLatch(QuotaChannel.GEMINI_SPATIAL)
            val w3wLatch = store.getQuotaWarningLatch(QuotaChannel.WHAT3WORDS)

            // Then
            assertEquals(firstInstallId, secondInstallId)
            assertEquals(4, UUID.fromString(firstInstallId).version())
            assertEquals(QuotaLatchStatus.AVAILABLE, geminiLatch.status)
            assertEquals(QuotaLatchStatus.AVAILABLE, w3wLatch.status)
            assertNull(geminiLatch.exhaustedAtEpochMs)
            assertNull(w3wLatch.exhaustedAtEpochMs)

            val rawInstallId = dataStore.data.first()[stringPreferencesKey("install_id_enc")]
            assertNotNull(rawInstallId)
            assertNotEquals(firstInstallId, rawInstallId)
        }

    /**
     * Requirement: pre-launch-free-keys-byok-and-release-branch / Scenario 2
     * (user-saves-personal-byok-keys-and-resets-channel-latch).
     */
    @Test
    fun `saving personal BYOK keys encrypts trimmed ciphertexts and resets exhausted channel latch to AVAILABLE`() =
        runBlocking {
            // Given: consentGranted == true and GEMINI_SPATIAL was previously EXHAUSTED_NOTIFIED
            val dataStore = createDataStore()
            val cipher = FakeValueCipher()
            val store = TinkDataStorePreferencesStore(dataStore, cipher, Dispatchers.Unconfined)
            store.setConsentGranted(true)
            store.setQuotaWarningLatch(
                QuotaWarningLatch(
                    channel = QuotaChannel.GEMINI_SPATIAL,
                    scope = QuotaScope.SHARED_FREE_TIER,
                    status = QuotaLatchStatus.EXHAUSTED_NOTIFIED,
                    exhaustedAtEpochMs = 1_797_373_200_000L
                )
            )
            store.setQuotaWarningLatch(
                QuotaWarningLatch(
                    channel = QuotaChannel.WHAT3WORDS,
                    scope = QuotaScope.SHARED_FREE_TIER,
                    status = QuotaLatchStatus.EXHAUSTED_NOTIFIED,
                    exhaustedAtEpochMs = 1_797_373_200_000L
                )
            )

            // When: user saves personal Gemini key 'AIzaUserKey123' and what3words key 'w3wUserKey456'
            store.setGeminiApiKey("  AIzaUserKey123  ")
            assertEquals(
                QuotaLatchStatus.AVAILABLE,
                store.getQuotaWarningLatch(QuotaChannel.GEMINI_SPATIAL).status
            )
            // Saving Gemini key must NOT reset WHAT3WORDS latch prematurely
            assertEquals(
                QuotaLatchStatus.EXHAUSTED_NOTIFIED,
                store.getQuotaWarningLatch(QuotaChannel.WHAT3WORDS).status
            )

            store.setWhat3wordsApiKey("  w3wUserKey456  ")

            // Then: both keys are trimmed and encrypted at rest, and both channel latches are AVAILABLE
            assertEquals("AIzaUserKey123", store.geminiApiKeyFlow.first())
            assertEquals("w3wUserKey456", store.what3wordsApiKeyFlow.first())

            val rawPrefs = dataStore.data.first()
            assertNotEquals("AIzaUserKey123", rawPrefs[stringPreferencesKey("gemini_api_key_enc")])
            assertNotEquals("w3wUserKey456", rawPrefs[stringPreferencesKey("what3words_api_key_enc")])

            val resetGemini = store.getQuotaWarningLatch(QuotaChannel.GEMINI_SPATIAL)
            val resetW3w = store.getQuotaWarningLatch(QuotaChannel.WHAT3WORDS)
            assertEquals(QuotaLatchStatus.AVAILABLE, resetGemini.status)
            assertNull(resetGemini.exhaustedAtEpochMs)
            assertEquals(QuotaLatchStatus.AVAILABLE, resetW3w.status)
            assertNull(resetW3w.exhaustedAtEpochMs)
        }

    /**
     * Requirement: pre-launch-free-keys-byok-and-release-branch / Scenario 3
     * (user-clears-personal-byok-key-surgical-delete-and-latch-reset).
     */
    @Test
    fun `surgical clear of single BYOK key deletes only that key and resets only that channel latch`() =
        runBlocking {
            // Given: consentGranted == true, installId == '11111111-2222-4333-8444-555555555555',
            // emergency contact is saved, and personal Gemini + what3words keys & latches are stored
            val dataStore = createDataStore()
            val cipher = FakeValueCipher()
            val store = TinkDataStorePreferencesStore(dataStore, cipher, Dispatchers.Unconfined)
            val fixedInstallId = "11111111-2222-4333-8444-555555555555"
            val emergencyKey = stringPreferencesKey("emergency_contact_enc")
            val encryptedEmergency = cipher.encrypt("Alice|+447700900123", emergencyKey.name)
            dataStore.edit { prefs ->
                prefs[stringPreferencesKey("install_id_enc")] =
                    cipher.encrypt(fixedInstallId, "install_id_enc")
                prefs[emergencyKey] = encryptedEmergency
            }
            store.setConsentGranted(true)
            store.setGeminiApiKey("AIzaUserKey123")
            store.setWhat3wordsApiKey("w3wUserKey456")
            store.setQuotaWarningLatch(
                QuotaWarningLatch(
                    channel = QuotaChannel.GEMINI_SPATIAL,
                    scope = QuotaScope.USER_BYOK,
                    status = QuotaLatchStatus.EXHAUSTED_NOTIFIED,
                    exhaustedAtEpochMs = 1_797_373_200_000L
                )
            )
            store.setQuotaWarningLatch(
                QuotaWarningLatch(
                    channel = QuotaChannel.WHAT3WORDS,
                    scope = QuotaScope.USER_BYOK,
                    status = QuotaLatchStatus.EXHAUSTED_NOTIFIED,
                    exhaustedAtEpochMs = 1_797_373_200_000L
                )
            )

            // When: user clears ONLY the Gemini API key field (blank string)
            store.setGeminiApiKey("   ")

            // Then: geminiApiKeyFlow emits null while what3wordsApiKeyFlow, consentGrantedFlow,
            // emergency contact, installId, and WHAT3WORDS latch remain completely untouched
            assertNull(store.geminiApiKeyFlow.first())
            assertEquals("w3wUserKey456", store.what3wordsApiKeyFlow.first())
            assertTrue(store.consentGrantedFlow.first())
            assertEquals(fixedInstallId, store.getOrCreateInstallId())
            assertEquals(
                "Alice|+447700900123",
                cipher.decrypt(requireNotNull(dataStore.data.first()[emergencyKey]), emergencyKey.name)
            )
            val geminiLatch = store.getQuotaWarningLatch(QuotaChannel.GEMINI_SPATIAL)
            val w3wLatch = store.getQuotaWarningLatch(QuotaChannel.WHAT3WORDS)
            assertEquals(QuotaLatchStatus.AVAILABLE, geminiLatch.status)
            assertNull(geminiLatch.exhaustedAtEpochMs)
            assertEquals(QuotaLatchStatus.EXHAUSTED_NOTIFIED, w3wLatch.status)
            assertEquals(QuotaScope.USER_BYOK, w3wLatch.scope)
        }

    @Test
    fun `InMemorySecurePreferencesStore mirrors installId and surgical per-channel latch reset identically`() =
        runBlocking {
            // Given
            val inMemory = InMemorySecurePreferencesStore(
                initialConsentGranted = true,
                initialGeminiApiKey = "AIzaUserKey123",
                initialWhat3wordsApiKey = "w3wUserKey456",
                initialInstallId = "11111111-2222-4333-8444-555555555555"
            )
            inMemory.setQuotaWarningLatch(
                QuotaWarningLatch(
                    channel = QuotaChannel.GEMINI_SPATIAL,
                    scope = QuotaScope.USER_BYOK,
                    status = QuotaLatchStatus.EXHAUSTED_NOTIFIED,
                    exhaustedAtEpochMs = 1_797_373_200_000L
                )
            )
            inMemory.setQuotaWarningLatch(
                QuotaWarningLatch(
                    channel = QuotaChannel.WHAT3WORDS,
                    scope = QuotaScope.SHARED_FREE_TIER,
                    status = QuotaLatchStatus.EXHAUSTED_NOTIFIED,
                    exhaustedAtEpochMs = 1_797_373_200_000L
                )
            )

            // When
            inMemory.setGeminiApiKey("")

            // Then
            assertNull(inMemory.geminiApiKeyFlow.first())
            assertEquals("w3wUserKey456", inMemory.what3wordsApiKeyFlow.first())
            assertEquals("11111111-2222-4333-8444-555555555555", inMemory.getOrCreateInstallId())
            assertEquals(
                QuotaLatchStatus.AVAILABLE,
                inMemory.getQuotaWarningLatch(QuotaChannel.GEMINI_SPATIAL).status
            )
            assertEquals(
                QuotaLatchStatus.EXHAUSTED_NOTIFIED,
                inMemory.getQuotaWarningLatch(QuotaChannel.WHAT3WORDS).status
            )
        }

    @Test
    fun `AEADBadTagException on gemini key removes only gemini key`() = runBlocking {
        // Given
        val dataStore = createDataStore()
        val cipher = FakeValueCipher()
        val store = TinkDataStorePreferencesStore(dataStore, cipher, Dispatchers.Unconfined)
        store.setConsentGranted(true)
        store.setGeminiApiKey("gemini-key")
        store.setWhat3wordsApiKey("w3w-key")
        cipher.failDecryptWith["gemini_api_key_enc"] = AEADBadTagException("Simulated Keystore drift")

        // When
        val geminiKey = store.geminiApiKeyFlow.first()

        // Then
        assertNull(geminiKey)
        assertTrue(store.consentGrantedFlow.first())
        assertEquals("w3w-key", store.what3wordsApiKeyFlow.first())
        assertNull(dataStore.data.first()[stringPreferencesKey("gemini_api_key_enc")])
    }

    @Test
    fun `GeneralSecurityException on w3w key removes only w3w key`() = runBlocking {
        // Given
        val dataStore = createDataStore()
        val cipher = FakeValueCipher()
        val store = TinkDataStorePreferencesStore(dataStore, cipher, Dispatchers.Unconfined)
        store.setConsentGranted(true)
        store.setGeminiApiKey("gemini-key")
        store.setWhat3wordsApiKey("w3w-key")
        cipher.failDecryptWith["what3words_api_key_enc"] = GeneralSecurityException("Corrupted keyset")

        // When
        val what3wordsKey = store.what3wordsApiKeyFlow.first()

        // Then
        assertNull(what3wordsKey)
        assertTrue(store.consentGrantedFlow.first())
        assertEquals("gemini-key", store.geminiApiKeyFlow.first())
        assertNull(dataStore.data.first()[stringPreferencesKey("what3words_api_key_enc")])
    }

    @Test
    fun `malformed ciphertext on one key surgically removes only that key`() = runBlocking {
        // Given
        val dataStore = createDataStore()
        val cipher = FakeValueCipher()
        val store = TinkDataStorePreferencesStore(dataStore, cipher, Dispatchers.Unconfined)
        store.setConsentGranted(true)
        store.setWhat3wordsApiKey("w3w-key")
        dataStore.edit { prefs ->
            prefs[stringPreferencesKey("gemini_api_key_enc")] = "%%%NOT_VALID_BASE64%%%"
        }

        // When
        val geminiKey = store.geminiApiKeyFlow.first()

        // Then
        assertNull(geminiKey)
        assertTrue(store.consentGrantedFlow.first())
        assertEquals("w3w-key", store.what3wordsApiKeyFlow.first())
    }

    @Test
    fun `AEADBadTagException on consent key resets consent without crashing`() = runBlocking {
        // Given
        val dataStore = createDataStore()
        val cipher = FakeValueCipher()
        val store = TinkDataStorePreferencesStore(dataStore, cipher, Dispatchers.Unconfined)
        store.setConsentGranted(true)
        store.setGeminiApiKey("gemini-key")
        cipher.failDecryptWith["consent_granted_enc"] = AEADBadTagException("Consent tag mismatch")

        // When
        val consent = store.consentGrantedFlow.first()

        // Then
        assertFalse(consent)
        assertEquals("gemini-key", store.geminiApiKeyFlow.first())
        assertNull(dataStore.data.first()[stringPreferencesKey("consent_granted_enc")])
    }

    @Test
    fun `clear wipes consent installId latches and all optional BYOK keys`() = runBlocking {
        // Given
        val dataStore = createDataStore()
        val store = TinkDataStorePreferencesStore(dataStore, FakeValueCipher(), Dispatchers.Unconfined)
        store.setConsentGranted(true)
        val firstInstallId = store.getOrCreateInstallId()
        store.setGeminiApiKey("gemini-key")
        store.setWhat3wordsApiKey("w3w-key")
        store.setQuotaWarningLatch(
            QuotaWarningLatch(
                channel = QuotaChannel.WHAT3WORDS,
                scope = QuotaScope.SHARED_FREE_TIER,
                status = QuotaLatchStatus.EXHAUSTED_NOTIFIED,
                exhaustedAtEpochMs = 1_797_373_200_000L
            )
        )

        // When
        store.clear()

        // Then
        assertFalse(store.consentGrantedFlow.first())
        assertNull(store.geminiApiKeyFlow.first())
        assertNull(store.what3wordsApiKeyFlow.first())
        assertEquals(
            QuotaLatchStatus.AVAILABLE,
            store.getQuotaWarningLatch(QuotaChannel.WHAT3WORDS).status
        )
        assertNotEquals(firstInstallId, store.getOrCreateInstallId())
    }

    @Test
    fun `maya-send-me Scenario 3 showExactCoordinatesFlow defaults to true and persists encrypted toggle`() =
        runBlocking {
            // Given
            val dataStore = createDataStore()
            val cipher = FakeValueCipher()
            val store = TinkDataStorePreferencesStore(dataStore, cipher, Dispatchers.Unconfined)
            val inMemory = InMemorySecurePreferencesStore()

            // Then: default is true in both encrypted DataStore and in-memory store (DEC-008)
            assertTrue(store.showExactCoordinatesFlow.first())
            assertTrue(inMemory.showExactCoordinatesFlow.first())

            // When: manually hidden, persisted encrypted, then toggled back on
            store.setShowExactCoordinates(false)
            inMemory.setShowExactCoordinates(false)
            assertFalse(store.showExactCoordinatesFlow.first())
            assertFalse(inMemory.showExactCoordinatesFlow.first())

            val rawPrefs = dataStore.data.first()
            val rawEncrypted = requireNotNull(rawPrefs[stringPreferencesKey("show_exact_coordinates_enc")])
            assertEquals("false", cipher.decrypt(rawEncrypted, "show_exact_coordinates_enc"))

            store.setShowExactCoordinates(true)
            inMemory.setShowExactCoordinates(true)

            // Then: returns immediately to true
            assertTrue(store.showExactCoordinatesFlow.first())
            assertTrue(inMemory.showExactCoordinatesFlow.first())
        }

    private fun createDataStore() = PreferenceDataStoreFactory.create(
        scope = testScope,
        produceFile = { storeFile }
    )

    private class FakeValueCipher : ValueCipher {
        val failDecryptWith: MutableMap<String, Throwable> = mutableMapOf()

        override fun encrypt(plaintext: String, associatedData: String): String {
            val payload = "$associatedData::$plaintext".toByteArray(Charsets.UTF_8)
            return Base64.getEncoder().encodeToString(payload)
        }

        override fun decrypt(encodedCiphertext: String, associatedData: String): String {
            failDecryptWith[associatedData]?.let { throw it }
            val decoded = String(Base64.getDecoder().decode(encodedCiphertext), Charsets.UTF_8)
            val prefix = "$associatedData::"
            if (!decoded.startsWith(prefix)) {
                throw AEADBadTagException("Associated data mismatch")
            }
            return decoded.removePrefix(prefix)
        }
    }
}

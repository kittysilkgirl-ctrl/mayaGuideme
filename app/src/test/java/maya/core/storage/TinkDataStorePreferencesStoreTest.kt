package maya.core.storage

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import java.security.GeneralSecurityException
import java.util.Base64
import javax.crypto.AEADBadTagException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * JVM unit tests verifying [TinkDataStorePreferencesStore] round-trip encryption
 * and surgical per-key recovery on Tink / Keystore decryption failures.
 *
 * Maps to `non-functional-requirements.yaml` (`security_and_privacy.secret_storage`)
 * and `first-run-consent-and-api-keys.yaml` (`security_and_storage`).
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

    @Test
    fun `round trip persists consent and optional BYOK keys encrypted at rest`() = runBlocking {
        // Given
        val dataStore = createDataStore()
        val cipher = FakeValueCipher()
        val store = TinkDataStorePreferencesStore(dataStore, cipher, Dispatchers.Unconfined)

        // When
        store.setConsentGranted(true)
        store.setGeminiApiKey("  gemini-secret-key  ")
        store.setWhat3wordsApiKey("  w3w-secret-key  ")
        store.setEdgeBaseUrl("  https://maya-spatial-edge.example.run.app  ")
        store.setEdgeApiKey("  edge-bearer-secret  ")

        // Then
        assertTrue(store.consentGrantedFlow.first())
        assertEquals("gemini-secret-key", store.geminiApiKeyFlow.first())
        assertEquals("w3w-secret-key", store.what3wordsApiKeyFlow.first())
        assertEquals("https://maya-spatial-edge.example.run.app", store.edgeBaseUrlFlow.first())
        assertEquals("edge-bearer-secret", store.edgeApiKeyFlow.first())

        // Verify stored DataStore values are ciphertexts rather than plaintext secrets
        val rawPrefs = dataStore.data.first()
        val rawGemini = rawPrefs[stringPreferencesKey("gemini_api_key_enc")]
        val rawEdgeKey = rawPrefs[stringPreferencesKey("edge_api_key_enc")]
        assertFalse(rawGemini == "gemini-secret-key")
        assertFalse(rawEdgeKey == "edge-bearer-secret")
    }

    @Test
    fun `blank optional BYOK keys remove existing encrypted entries`() = runBlocking {
        // Given
        val dataStore = createDataStore()
        val store = TinkDataStorePreferencesStore(dataStore, FakeValueCipher(), Dispatchers.Unconfined)
        store.setGeminiApiKey("gemini-key")
        store.setWhat3wordsApiKey("w3w-key")

        // When
        store.setGeminiApiKey("   ")
        store.setWhat3wordsApiKey(null)

        // Then
        assertNull(store.geminiApiKeyFlow.first())
        assertNull(store.what3wordsApiKeyFlow.first())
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
    fun `clear wipes consent and all optional BYOK keys`() = runBlocking {
        // Given
        val dataStore = createDataStore()
        val store = TinkDataStorePreferencesStore(dataStore, FakeValueCipher(), Dispatchers.Unconfined)
        store.setConsentGranted(true)
        store.setGeminiApiKey("gemini-key")
        store.setWhat3wordsApiKey("w3w-key")

        // When
        store.clear()

        // Then
        assertFalse(store.consentGrantedFlow.first())
        assertNull(store.geminiApiKeyFlow.first())
        assertNull(store.what3wordsApiKeyFlow.first())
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

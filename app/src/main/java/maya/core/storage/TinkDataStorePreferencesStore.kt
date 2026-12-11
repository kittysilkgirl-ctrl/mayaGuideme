package maya.core.storage

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.io.IOException
import java.security.GeneralSecurityException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

private const val DATASTORE_NAME = "maya_secure_prefs"

private val Context.mayaSecureDataStore by preferencesDataStore(
    name = DATASTORE_NAME,
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() }
)

/**
 * Concrete [SecurePreferencesStore] backed by Jetpack Preferences DataStore
 * and Google Tink AEAD (AES256-GCM) wrapped by an Android Keystore master key.
 *
 * File names match `res/xml/backup_rules.xml` and `res/xml/data_extraction_rules.xml`
 * so encrypted state is never restored onto a device with a different Keystore key.
 * Decryption failures are recovered surgically per key without wiping unrelated secrets or consent.
 */
class TinkDataStorePreferencesStore internal constructor(
    private val dataStore: DataStore<Preferences>,
    private val cipher: ValueCipher,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : SecurePreferencesStore {

    constructor(context: Context) : this(
        dataStore = context.applicationContext.mayaSecureDataStore,
        cipher = TinkKeystoreCipher(context.applicationContext),
        ioDispatcher = Dispatchers.IO
    )

    override val consentGrantedFlow: Flow<Boolean> = observeEncryptedKey(KEY_CONSENT_GRANTED)
        .map { it == "true" }

    override val geminiApiKeyFlow: Flow<String?> = observeEncryptedKey(KEY_GEMINI_API_KEY)

    override val what3wordsApiKeyFlow: Flow<String?> = observeEncryptedKey(KEY_WHAT3WORDS_API_KEY)

    override val edgeBaseUrlFlow: Flow<String?> = observeEncryptedKey(KEY_EDGE_BASE_URL)

    override val edgeApiKeyFlow: Flow<String?> = observeEncryptedKey(KEY_EDGE_API_KEY)

    /**
     * Encrypts and persists the mandatory telemetry consent flag on [ioDispatcher].
     *
     * Verified by:
     * - TinkDataStorePreferencesStoreTest.`round trip persists consent and optional BYOK keys encrypted at rest`
     * - TinkDataStorePreferencesStoreTest.`clear wipes consent and all optional BYOK keys`
     */
    override suspend fun setConsentGranted(granted: Boolean) {
        withContext(ioDispatcher) {
            val encrypted = cipher.encrypt(granted.toString(), KEY_CONSENT_GRANTED.name)
            dataStore.edit { prefs ->
                prefs[KEY_CONSENT_GRANTED] = encrypted
            }
        }
    }

    /**
     * Encrypts and persists the optional Gemini API key, or removes the entry when blank/null.
     *
     * Verified by:
     * - TinkDataStorePreferencesStoreTest.`round trip persists consent and optional BYOK keys encrypted at rest`
     */
    override suspend fun setGeminiApiKey(apiKey: String?) {
        writeOptionalSecret(KEY_GEMINI_API_KEY, apiKey)
    }

    /**
     * Encrypts and persists the optional what3words API key, or removes the entry when blank/null.
     *
     * Verified by:
     * - TinkDataStorePreferencesStoreTest.`round trip persists consent and optional BYOK keys encrypted at rest`
     */
    override suspend fun setWhat3wordsApiKey(apiKey: String?) {
        writeOptionalSecret(KEY_WHAT3WORDS_API_KEY, apiKey)
    }

    /**
     * Encrypts and persists an optional runtime override for the `maya-spatial-edge` base URL.
     *
     * Verified by:
     * - TinkDataStorePreferencesStoreTest.`round trip persists consent and optional BYOK keys encrypted at rest`
     */
    override suspend fun setEdgeBaseUrl(baseUrl: String?) {
        writeOptionalSecret(KEY_EDGE_BASE_URL, baseUrl)
    }

    /**
     * Encrypts and persists an optional runtime override for the `maya-spatial-edge` Bearer API key.
     *
     * Verified by:
     * - TinkDataStorePreferencesStoreTest.`round trip persists consent and optional BYOK keys encrypted at rest`
     */
    override suspend fun setEdgeApiKey(apiKey: String?) {
        writeOptionalSecret(KEY_EDGE_API_KEY, apiKey)
    }

    /**
     * Clears all stored consent and encrypted secret entries from DataStore on [ioDispatcher].
     *
     * Verified by:
     * - TinkDataStorePreferencesStoreTest.`clear wipes consent and all optional BYOK keys`
     */
    override suspend fun clear() {
        withContext(ioDispatcher) {
            dataStore.edit { it.clear() }
        }
    }

    private fun observeEncryptedKey(key: Preferences.Key<String>): Flow<String?> = dataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { prefs ->
            decryptOrRemoveKey(key, prefs[key])
        }
        .flowOn(ioDispatcher)

    private suspend fun writeOptionalSecret(
        key: Preferences.Key<String>,
        value: String?
    ) {
        withContext(ioDispatcher) {
            val normalized = value?.trim()?.takeIf { it.isNotEmpty() }
            if (normalized == null) {
                dataStore.edit { prefs -> prefs.remove(key) }
            } else {
                val encrypted = cipher.encrypt(normalized, key.name)
                dataStore.edit { prefs -> prefs[key] = encrypted }
            }
        }
    }

    private suspend fun decryptOrRemoveKey(
        key: Preferences.Key<String>,
        encodedCiphertext: String?
    ): String? {
        if (encodedCiphertext.isNullOrEmpty()) return null
        return try {
            cipher.decrypt(encodedCiphertext, key.name)
        } catch (_: GeneralSecurityException) {
            dataStore.edit { prefs -> prefs.remove(key) }
            null
        } catch (_: IllegalArgumentException) {
            dataStore.edit { prefs -> prefs.remove(key) }
            null
        }
    }

    private companion object {
        val KEY_CONSENT_GRANTED = stringPreferencesKey("consent_granted_enc")
        val KEY_GEMINI_API_KEY = stringPreferencesKey("gemini_api_key_enc")
        val KEY_WHAT3WORDS_API_KEY = stringPreferencesKey("what3words_api_key_enc")
        val KEY_EDGE_BASE_URL = stringPreferencesKey("edge_base_url_enc")
        val KEY_EDGE_API_KEY = stringPreferencesKey("edge_api_key_enc")
    }
}

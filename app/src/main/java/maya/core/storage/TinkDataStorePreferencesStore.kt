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
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import maya.domain.quota.QuotaChannel
import maya.domain.quota.QuotaWarningLatch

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

    private val installIdMutex = Mutex()

    override val consentGrantedFlow: Flow<Boolean> =
        dataStore.observeEncryptedKey(cipher, KEY_CONSENT_GRANTED, ioDispatcher)
            .map { it == "true" }

    override val geminiApiKeyFlow: Flow<String?> =
        dataStore.observeEncryptedKey(cipher, KEY_GEMINI_API_KEY, ioDispatcher)

    override val what3wordsApiKeyFlow: Flow<String?> =
        dataStore.observeEncryptedKey(cipher, KEY_WHAT3WORDS_API_KEY, ioDispatcher)

    override val showExactCoordinatesFlow: Flow<Boolean> =
        dataStore.observeEncryptedKey(cipher, KEY_SHOW_EXACT_COORDINATES, ioDispatcher)
            .map { it != "false" }

    override suspend fun setConsentGranted(granted: Boolean) {
        withContext(ioDispatcher) {
            val encrypted = cipher.encrypt(granted.toString(), KEY_CONSENT_GRANTED.name)
            dataStore.edit { prefs ->
                prefs[KEY_CONSENT_GRANTED] = encrypted
            }
        }
    }

    override suspend fun setGeminiApiKey(apiKey: String?) {
        dataStore.writeByokKeyAndResetLatch(
            cipher = cipher,
            secretKey = KEY_GEMINI_API_KEY,
            rawValue = apiKey,
            channel = QuotaChannel.GEMINI_SPATIAL,
            ioDispatcher = ioDispatcher
        )
    }

    override suspend fun setWhat3wordsApiKey(apiKey: String?) {
        dataStore.writeByokKeyAndResetLatch(
            cipher = cipher,
            secretKey = KEY_WHAT3WORDS_API_KEY,
            rawValue = apiKey,
            channel = QuotaChannel.WHAT3WORDS,
            ioDispatcher = ioDispatcher
        )
    }

    override suspend fun setShowExactCoordinates(visible: Boolean) {
        withContext(ioDispatcher) {
            val encrypted = cipher.encrypt(visible.toString(), KEY_SHOW_EXACT_COORDINATES.name)
            dataStore.edit { prefs ->
                prefs[KEY_SHOW_EXACT_COORDINATES] = encrypted
            }
        }
    }

    override suspend fun getOrCreateInstallId(): String = withContext(ioDispatcher) {
        installIdMutex.withLock {
            val prefs = dataStore.data
                .catch { if (it is IOException) emit(emptyPreferences()) else throw it }
                .first()
            val decrypted = dataStore.decryptOrRemoveKey(cipher, KEY_INSTALL_ID, prefs[KEY_INSTALL_ID])
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            if (decrypted != null) {
                decrypted
            } else {
                val generated = UUID.randomUUID().toString()
                val encrypted = cipher.encrypt(generated, KEY_INSTALL_ID.name)
                dataStore.edit { mutablePrefs ->
                    mutablePrefs[KEY_INSTALL_ID] = encrypted
                }
                generated
            }
        }
    }

    override suspend fun getQuotaWarningLatch(channel: QuotaChannel): QuotaWarningLatch =
        withContext(ioDispatcher) {
            val key = QuotaLatchCodec.preferenceKeyFor(channel)
            val prefs = dataStore.data
                .catch { if (it is IOException) emit(emptyPreferences()) else throw it }
                .first()
            val decrypted = dataStore.decryptOrRemoveKey(cipher, key, prefs[key])
            QuotaLatchCodec.decode(channel, decrypted)
        }

    override suspend fun setQuotaWarningLatch(latch: QuotaWarningLatch) {
        withContext(ioDispatcher) {
            val key = QuotaLatchCodec.preferenceKeyFor(latch.channel)
            val encrypted = cipher.encrypt(QuotaLatchCodec.encode(latch), key.name)
            dataStore.edit { prefs ->
                prefs[key] = encrypted
            }
        }
    }

    override suspend fun resetQuotaWarningLatch(channel: QuotaChannel) {
        setQuotaWarningLatch(QuotaWarningLatch(channel = channel))
    }

    override suspend fun clear() {
        withContext(ioDispatcher) {
            dataStore.edit { it.clear() }
        }
    }

    private companion object {
        val KEY_CONSENT_GRANTED = stringPreferencesKey("consent_granted_enc")
        val KEY_GEMINI_API_KEY = stringPreferencesKey("gemini_api_key_enc")
        val KEY_WHAT3WORDS_API_KEY = stringPreferencesKey("what3words_api_key_enc")
        val KEY_INSTALL_ID = stringPreferencesKey("install_id_enc")
        val KEY_SHOW_EXACT_COORDINATES = stringPreferencesKey("show_exact_coordinates_enc")
    }
}

private fun DataStore<Preferences>.observeEncryptedKey(
    cipher: ValueCipher,
    key: Preferences.Key<String>,
    ioDispatcher: CoroutineDispatcher
): Flow<String?> = data
    .catch { exception ->
        if (exception is IOException) emit(emptyPreferences()) else throw exception
    }
    .map { prefs ->
        decryptOrRemoveKey(cipher, key, prefs[key])
    }
    .flowOn(ioDispatcher)

private suspend fun DataStore<Preferences>.writeByokKeyAndResetLatch(
    cipher: ValueCipher,
    secretKey: Preferences.Key<String>,
    rawValue: String?,
    channel: QuotaChannel,
    ioDispatcher: CoroutineDispatcher
) {
    withContext(ioDispatcher) {
        val normalized = rawValue?.trim()?.takeIf { it.isNotEmpty() }
        val latchKey = QuotaLatchCodec.preferenceKeyFor(channel)
        val defaultLatch = QuotaWarningLatch(channel = channel)
        val encryptedLatch = cipher.encrypt(QuotaLatchCodec.encode(defaultLatch), latchKey.name)
        val encryptedSecret = normalized?.let { cipher.encrypt(it, secretKey.name) }
        edit { prefs ->
            if (encryptedSecret == null) {
                prefs.remove(secretKey)
            } else {
                prefs[secretKey] = encryptedSecret
            }
            prefs[latchKey] = encryptedLatch
        }
    }
}

private suspend fun DataStore<Preferences>.decryptOrRemoveKey(
    cipher: ValueCipher,
    key: Preferences.Key<String>,
    encodedCiphertext: String?
): String? {
    if (encodedCiphertext.isNullOrEmpty()) return null
    return try {
        cipher.decrypt(encodedCiphertext, key.name)
    } catch (_: GeneralSecurityException) {
        edit { prefs -> prefs.remove(key) }
        null
    } catch (_: IllegalArgumentException) {
        edit { prefs -> prefs.remove(key) }
        null
    }
}

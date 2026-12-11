package maya.core.storage

import android.content.Context
import android.util.Base64
import androidx.core.content.edit
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import java.io.IOException
import java.security.GeneralSecurityException

internal const val TINK_KEYSET_NAME = "maya_aead_keyset"
internal const val TINK_PREF_FILE = "maya_tink_keyset_prefs"
private const val MASTER_KEY_URI = "android-keystore://maya_master_key"

/**
 * Abstraction for authenticated encryption/decryption of preference values.
 * Enables pure JVM testing of [TinkDataStorePreferencesStore] without Android Keystore.
 */
interface ValueCipher {
    /**
     * Encrypts [plaintext] bound to [associatedData] and returns an encoded ciphertext string.
     *
     * Verified by:
     * - TinkDataStorePreferencesStoreTest.`round trip persists consent and optional BYOK keys encrypted at rest`
     */
    fun encrypt(plaintext: String, associatedData: String): String

    /**
     * Decrypts [encodedCiphertext] using [associatedData], throwing [GeneralSecurityException]
     * or [IllegalArgumentException] when authentication or decoding fails.
     *
     * Verified by:
     * - TinkDataStorePreferencesStoreTest.`round trip persists consent and optional BYOK keys encrypted at rest`
     * - TinkDataStorePreferencesStoreTest.`AEADBadTagException on gemini key removes only gemini key`
     */
    fun decrypt(encodedCiphertext: String, associatedData: String): String
}

/**
 * Google Tink AEAD (AES256-GCM) cipher backed by Android Keystore.
 *
 * Recovers from corrupted Tink keyset files by resetting only the Tink keyset preference file
 * and regenerating a fresh master-wrapped keyset.
 */
internal class TinkKeystoreCipher(
    context: Context
) : ValueCipher {

    private val appContext = context.applicationContext

    // Lazy (synchronized by default) so Keystore binder IPC never runs on the UI thread.
    private val aead: Aead by lazy { buildOrRecoverAead() }

    /**
     * Encrypts [plaintext] with AES256-GCM and encodes the ciphertext as Base64 without line wraps.
     * Throws [GeneralSecurityException] if the Keystore-backed primitive cannot encrypt.
     *
     * Hardware/UI-verified on Pixel 8 Pro (Android Keystore binder IPC).
     */
    override fun encrypt(plaintext: String, associatedData: String): String {
        val ciphertext = aead.encrypt(
            plaintext.toByteArray(Charsets.UTF_8),
            associatedData.toByteArray(Charsets.UTF_8)
        )
        return Base64.encodeToString(ciphertext, Base64.NO_WRAP)
    }

    /**
     * Decodes Base64 [encodedCiphertext] and decrypts it with [associatedData].
     * Throws [GeneralSecurityException] on tag mismatch or [IllegalArgumentException] on invalid Base64.
     *
     * Hardware/UI-verified on Pixel 8 Pro (Android Keystore binder IPC).
     */
    override fun decrypt(encodedCiphertext: String, associatedData: String): String {
        val ciphertext = Base64.decode(encodedCiphertext, Base64.NO_WRAP)
        val plaintextBytes = aead.decrypt(
            ciphertext,
            associatedData.toByteArray(Charsets.UTF_8)
        )
        return String(plaintextBytes, Charsets.UTF_8)
    }

    /**
     * Initializes the Tink AEAD primitive, resetting and rebuilding the local keyset preferences
     * if the stored keyset was corrupted after OS reset or backup drift.
     *
     * Hardware/UI-verified on Pixel 8 Pro.
     */
    private fun buildOrRecoverAead(): Aead {
        AeadConfig.register()
        return try {
            createKeysetHandle().getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        } catch (_: GeneralSecurityException) {
            resetCorruptedKeyset()
            createKeysetHandle().getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        } catch (_: IOException) {
            resetCorruptedKeyset()
            createKeysetHandle().getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        }
    }

    /**
     * Builds the Android Keystore-wrapped Tink keyset handle for AES256-GCM.
     *
     * Hardware/UI-verified on Pixel 8 Pro.
     */
    private fun createKeysetHandle() = AndroidKeysetManager.Builder()
        .withSharedPref(appContext, TINK_KEYSET_NAME, TINK_PREF_FILE)
        .withKeyTemplate(KeyTemplates.get("AES256_GCM"))
        .withMasterKeyUri(MASTER_KEY_URI)
        .build()
        .keysetHandle

    /**
     * Clears only the Tink keyset SharedPreferences file during keyset corruption recovery.
     *
     * Hardware/UI-verified on Pixel 8 Pro.
     */
    private fun resetCorruptedKeyset() {
        appContext
            .getSharedPreferences(TINK_PREF_FILE, Context.MODE_PRIVATE)
            .edit { clear() }
    }
}

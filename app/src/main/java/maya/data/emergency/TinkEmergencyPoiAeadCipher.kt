package maya.data.emergency

import android.content.Context
import androidx.core.content.edit
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import java.io.IOException
import java.security.GeneralSecurityException

/**
 * Isolated Tink AES-256-GCM AEAD provider for emergency POI caching, stored in
 * `maya_emergency_tink_keyset_prefs` (excluded from Android Auto Backup) so keyset recovery
 * never affects user consent/BYOK preferences or encrypted notes.
 */
internal class TinkEmergencyPoiAeadCipher(
    context: Context
) {
    private val appContext = context.applicationContext
    private val aead: Aead by lazy { buildOrRecoverAead() }

    fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray =
        aead.encrypt(plaintext, associatedData)

    fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray =
        aead.decrypt(ciphertext, associatedData)

    private fun buildOrRecoverAead(): Aead {
        AeadConfig.register()
        return try {
            createKeysetHandle().getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        } catch (_: GeneralSecurityException) {
            resetKeysetOnly()
            createKeysetHandle().getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        } catch (_: IOException) {
            resetKeysetOnly()
            createKeysetHandle().getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        }
    }

    private fun createKeysetHandle() = AndroidKeysetManager.Builder()
        .withSharedPref(appContext, KEYSET_NAME, PREF_FILE_NAME)
        .withKeyTemplate(KeyTemplates.get(AEAD_TEMPLATE))
        .withMasterKeyUri(MASTER_KEY_URI)
        .build()
        .keysetHandle

    private fun resetKeysetOnly() {
        appContext.getSharedPreferences(PREF_FILE_NAME, Context.MODE_PRIVATE).edit { clear() }
    }

    internal companion object {
        const val PREF_FILE_NAME = "maya_emergency_tink_keyset_prefs"
        private const val KEYSET_NAME = "maya_emergency_poi_aead_keyset"
        private const val MASTER_KEY_URI = "android-keystore://maya_emergency_master_key"
        private const val AEAD_TEMPLATE = "AES256_GCM"
    }
}

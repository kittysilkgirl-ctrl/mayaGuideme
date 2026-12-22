package maya.data.notes

import android.content.Context
import androidx.core.content.edit
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.StreamingAead
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import com.google.crypto.tink.streamingaead.StreamingAeadConfig
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.GeneralSecurityException

/**
 * Google Tink cryptographic provider for local notes (`AES256_GCM`) and streaming media blobs
 * (`AES256_GCM_HKDF_4KB`), strictly isolated in `maya_notes_tink_keyset_prefs` so keyset corruption
 * or recovery never affects [maya.core.storage.TinkDataStorePreferencesStore].
 */
internal class TinkNotesCryptoProvider(
    context: Context
) {
    private val appContext = context.applicationContext

    private val aead: Aead by lazy { buildOrRecoverAead() }
    private val streamingAead: StreamingAead by lazy { buildOrRecoverStreamingAead() }

    val aeadCipher: NotesAeadCipher = object : NotesAeadCipher {
        override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray =
            aead.encrypt(plaintext, associatedData)

        override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray =
            aead.decrypt(ciphertext, associatedData)
    }

    val streamingCipher: MediaStreamingCipher = object : MediaStreamingCipher {
        override fun newEncryptingStream(
            destination: OutputStream,
            associatedData: ByteArray
        ): OutputStream = streamingAead.newEncryptingStream(destination, associatedData)

        override fun newDecryptingStream(
            source: InputStream,
            associatedData: ByteArray
        ): InputStream = streamingAead.newDecryptingStream(source, associatedData)
    }

    private fun buildOrRecoverAead(): Aead {
        AeadConfig.register()
        return buildPrimitiveWithRecovery(
            keysetName = NOTES_AEAD_KEYSET_NAME,
            templateName = NOTES_AEAD_TEMPLATE,
            primitiveClass = Aead::class.java
        )
    }

    private fun buildOrRecoverStreamingAead(): StreamingAead {
        StreamingAeadConfig.register()
        return buildPrimitiveWithRecovery(
            keysetName = MEDIA_STREAMING_KEYSET_NAME,
            templateName = MEDIA_STREAMING_TEMPLATE,
            primitiveClass = StreamingAead::class.java
        )
    }

    private fun <P> buildPrimitiveWithRecovery(
        keysetName: String,
        templateName: String,
        primitiveClass: Class<P>
    ): P = try {
        createKeysetHandle(keysetName, templateName)
            .getPrimitive(RegistryConfiguration.get(), primitiveClass)
    } catch (_: GeneralSecurityException) {
        resetNotesKeysetsOnly()
        createKeysetHandle(keysetName, templateName)
            .getPrimitive(RegistryConfiguration.get(), primitiveClass)
    } catch (_: IOException) {
        resetNotesKeysetsOnly()
        createKeysetHandle(keysetName, templateName)
            .getPrimitive(RegistryConfiguration.get(), primitiveClass)
    }

    private fun createKeysetHandle(
        keysetName: String,
        templateName: String
    ) = AndroidKeysetManager.Builder()
        .withSharedPref(appContext, keysetName, NOTES_TINK_PREF_FILE)
        .withKeyTemplate(KeyTemplates.get(templateName))
        .withMasterKeyUri(NOTES_MASTER_KEY_URI)
        .build()
        .keysetHandle

    private fun resetNotesKeysetsOnly() {
        appContext
            .getSharedPreferences(NOTES_TINK_PREF_FILE, Context.MODE_PRIVATE)
            .edit { clear() }
    }

    internal companion object {
        const val NOTES_TINK_PREF_FILE = "maya_notes_tink_keyset_prefs"
        const val NOTES_AEAD_KEYSET_NAME = "maya_notes_aead_keyset"
        const val MEDIA_STREAMING_KEYSET_NAME = "maya_media_streaming_aead_keyset"
        private const val NOTES_MASTER_KEY_URI = "android-keystore://maya_notes_master_key"
        private const val NOTES_AEAD_TEMPLATE = "AES256_GCM"
        private const val MEDIA_STREAMING_TEMPLATE = "AES256_GCM_HKDF_4KB"
    }
}

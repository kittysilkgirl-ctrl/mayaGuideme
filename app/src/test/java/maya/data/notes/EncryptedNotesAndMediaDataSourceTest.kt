package maya.data.notes

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.StreamingAead
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.streamingaead.StreamingAeadConfig
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.security.GeneralSecurityException
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import maya.core.storage.TinkDataStorePreferencesStore
import maya.core.storage.ValueCipher
import maya.domain.notes.MediaAttachmentRef
import maya.domain.notes.MediaLoadResult
import maya.domain.notes.NoteEntry
import maya.domain.notes.NoteGeoRef
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * JVM unit tests using real Google Tink `AES256_GCM` and `AES256_GCM_HKDF_4KB` primitives
 * verifying [EncryptedNotesLocalDataSource] and [EncryptedMediaLocalDataSource]:
 * - Round-trip encrypted persistence & zero plaintext on disk (`NOTE-01`, `NOTE-02`)
 * - Surgical `AEADBadTagException` isolation keeping healthy notes & [TinkDataStorePreferencesStore]
 *   intact (`NOTE-05`)
 * - Graceful `MediaLoadResult.Missing` handling on orphaned attachments (`NOTE-06`)
 */
class EncryptedNotesAndMediaDataSourceTest {

    private lateinit var tempRoot: File
    private lateinit var aeadCipher: NotesAeadCipher
    private lateinit var streamingCipher: MediaStreamingCipher

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("maya_notes_test_").toFile()
        AeadConfig.register()
        StreamingAeadConfig.register()

        val aeadPrimitive = KeysetHandle
            .generateNew(KeyTemplates.get("AES256_GCM"))
            .getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        val streamingPrimitive = KeysetHandle
            .generateNew(KeyTemplates.get("AES256_GCM_HKDF_4KB"))
            .getPrimitive(RegistryConfiguration.get(), StreamingAead::class.java)

        aeadCipher = object : NotesAeadCipher {
            override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray =
                aeadPrimitive.encrypt(plaintext, associatedData)

            override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray =
                aeadPrimitive.decrypt(ciphertext, associatedData)
        }
        streamingCipher = object : MediaStreamingCipher {
            override fun newEncryptingStream(
                destination: OutputStream,
                associatedData: ByteArray
            ): OutputStream = streamingPrimitive.newEncryptingStream(destination, associatedData)

            override fun newDecryptingStream(
                source: InputStream,
                associatedData: ByteArray
            ): InputStream = streamingPrimitive.newDecryptingStream(source, associatedData)
        }
    }

    @After
    fun tearDown() {
        tempRoot.deleteRecursively()
    }

    @Test
    fun `round trip encrypts notes at rest and quarantines tampered record without wiping prefs`() =
        runBlocking {
            val prefsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val prefsFile = File(tempRoot, "maya_secure_prefs.preferences_pb")
                val prefsDataStore = PreferenceDataStoreFactory.create(
                    scope = prefsScope,
                    produceFile = { prefsFile }
                )
                val prefsCipher = object : ValueCipher {
                    override fun encrypt(plaintext: String, associatedData: String): String {
                        val enc = aeadCipher.encrypt(
                            plaintext.toByteArray(Charsets.UTF_8),
                            associatedData.toByteArray(Charsets.UTF_8)
                        )
                        return Base64.getEncoder().encodeToString(enc)
                    }

                    override fun decrypt(encodedCiphertext: String, associatedData: String): String {
                        val raw = Base64.getDecoder().decode(encodedCiphertext)
                        val dec = aeadCipher.decrypt(raw, associatedData.toByteArray(Charsets.UTF_8))
                        return String(dec, Charsets.UTF_8)
                    }
                }
                val prefsStore = TinkDataStorePreferencesStore(prefsDataStore, prefsCipher)
                prefsStore.setConsentGranted(true)
                prefsStore.setGeminiApiKey("AQ.test-byok-key")

                val notesDir = File(tempRoot, EncryptedNotesLocalDataSource.NOTES_DIR_NAME)
                val dataSource = EncryptedNotesLocalDataSource(notesDir, aeadCipher)

                val healthy = NoteEntry(
                    id = "note-healthy",
                    text = "Secret landmark note near Sheldonian",
                    createdAtEpochMs = 1_000L,
                    updatedAtEpochMs = 2_000L,
                    spatialStamp = "///filled.count.soap",
                    geoRef = NoteGeoRef(latitude = 51.75331, longitude = -1.25402),
                    mediaAttachments = listOf(MediaAttachmentRef("img-1", 1_500L))
                )
                val doomed = NoteEntry(
                    id = "note-corrupt",
                    text = "Will be corrupted",
                    createdAtEpochMs = 1_000L,
                    updatedAtEpochMs = 1_500L
                )
                dataSource.saveNote(healthy)
                dataSource.saveNote(doomed)

                // Plaintext and raw coordinates must not appear in the ciphertext file on disk
                val healthyBytes = File(notesDir, "note-healthy.enc").readBytes()
                val rawCiphertext = String(healthyBytes, Charsets.UTF_8)
                assertFalse(rawCiphertext.contains("Sheldonian"))
                assertFalse(rawCiphertext.contains("51.75331"))

                // Corrupt one encrypted note file to trigger AEADBadTagException
                val corruptFile = File(notesDir, "note-corrupt.enc")
                val tampered = corruptFile.readBytes().also { bytes ->
                    bytes[bytes.lastIndex] = (bytes[bytes.lastIndex].toInt() xor 0x5A).toByte()
                }
                corruptFile.writeBytes(tampered)

                val loaded = dataSource.loadAllNotes()
                assertEquals(listOf(healthy), loaded.notes)
                assertEquals(1, loaded.quarantinedCount)
                assertFalse(corruptFile.exists())

                // Consent and BYOK keys remain 100% intact (NOTE-05)
                assertTrue(prefsStore.consentGrantedFlow.first())
                assertEquals("AQ.test-byok-key", prefsStore.geminiApiKeyFlow.first())
            } finally {
                prefsScope.cancel()
            }
        }

    @Test
    fun `streaming media encrypts binary blob without plaintext and handles missing or corrupt files`() {
        val mediaDir = File(tempRoot, EncryptedMediaLocalDataSource.MEDIA_DIR_NAME)
        val mediaSource = EncryptedMediaLocalDataSource(mediaDir, streamingCipher)

        val secretPayload = ByteArray(16_384) { idx -> (idx % 251).toByte() }
        mediaSource.saveEncryptedMedia("media-1", ByteArrayInputStream(secretPayload))

        val encFile = File(mediaDir, "media-1.enc")
        assertTrue(encFile.isFile)
        assertFalse(encFile.readBytes().contentEquals(secretPayload))

        // Decryption succeeds in memory
        val readBack = mediaSource.readDecryptedMedia("media-1")
        assertTrue(readBack is MediaLoadResult.Available)
        assertArrayEquals(secretPayload, (readBack as MediaLoadResult.Available).bytes)

        // Missing file returns Missing gracefully (NOTE-06)
        assertEquals(MediaLoadResult.Missing, mediaSource.readDecryptedMedia("does-not-exist"))

        // Tampered blob triggers AEAD corruption quarantine and returns Corrupted (NOTE-05)
        val tampered = encFile.readBytes().also { bytes ->
            bytes[bytes.lastIndex] = (bytes[bytes.lastIndex].toInt() xor 0x7F).toByte()
        }
        encFile.writeBytes(tampered)
        assertEquals(MediaLoadResult.Corrupted, mediaSource.readDecryptedMedia("media-1"))
        assertFalse(encFile.exists())
    }

    @Test
    fun `throwing GeneralSecurityException during decrypt quarantines single record`() {
        val notesDir = File(tempRoot, EncryptedNotesLocalDataSource.NOTES_DIR_NAME)
        notesDir.mkdirs()
        File(notesDir, "bad-tag.enc").writeBytes(byteArrayOf(1, 2, 3, 4))

        val failingCipher = object : NotesAeadCipher {
            override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray = plaintext
            override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray {
                throw GeneralSecurityException("Simulated AEADBadTagException")
            }
        }
        val source = EncryptedNotesLocalDataSource(notesDir, failingCipher)
        val result = source.loadAllNotes()
        assertTrue(result.notes.isEmpty())
        assertEquals(1, result.quarantinedCount)
    }

    @Test
    fun `legacy schema v1 encrypted note migrates cleanly to v2 with null geoRef`() {
        val notesDir = File(tempRoot, EncryptedNotesLocalDataSource.NOTES_DIR_NAME)
        notesDir.mkdirs()

        val legacyV1Json = """
            {
              "schemaVersion": 1,
              "id": "legacy-v1",
              "text": "Pre-geoRef note",
              "createdAtEpochMs": 1000,
              "updatedAtEpochMs": 2000,
              "spatialStamp": "Oxford High Street",
              "mediaAttachments": []
            }
        """.trimIndent()
        val encrypted = aeadCipher.encrypt(
            plaintext = legacyV1Json.toByteArray(Charsets.UTF_8),
            associatedData = "legacy-v1".toByteArray(Charsets.UTF_8)
        )
        File(notesDir, "legacy-v1.enc").writeBytes(encrypted)

        val dataSource = EncryptedNotesLocalDataSource(notesDir, aeadCipher)
        val loaded = dataSource.loadAllNotes()

        assertEquals(0, loaded.quarantinedCount)
        assertEquals(1, loaded.notes.size)
        val migrated = loaded.notes.single()
        assertEquals("legacy-v1", migrated.id)
        assertEquals("Pre-geoRef note", migrated.text)
        assertEquals("Oxford High Street", migrated.spatialStamp)
        assertNull(migrated.geoRef)
        assertEquals(NoteEntry.CURRENT_SCHEMA_VERSION, migrated.schemaVersion)
    }
}

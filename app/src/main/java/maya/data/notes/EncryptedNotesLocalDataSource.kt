package maya.data.notes

import android.content.Context
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.GeneralSecurityException
import maya.domain.notes.NoteEntry
import maya.domain.notes.NotesLoadResult

/**
 * Local storage abstraction for encrypted [NoteEntry] persistence, decoupling [NotesRepositoryImpl]
 * from concrete filesystem/Tink implementation details.
 */
interface NotesLocalDataSource {
    fun saveNote(note: NoteEntry)
    fun loadAllNotes(): NotesLoadResult
    fun loadNoteById(noteId: String): NoteEntry?
    fun deleteNote(noteId: String): Boolean
}

/**
 * On-device Tink AEAD (`AES256_GCM`) object/document store persisting each [NoteEntry] under
 * `filesDir/encrypted_notes/<noteId>.enc` without SQLite/Room or plaintext disk writes.
 *
 * Corrupted records (`GeneralSecurityException` / `AEADBadTagException` or malformed envelopes)
 * are quarantined individually inside `encrypted_notes/quarantine/` so healthy notes stay readable
 * and `TinkDataStorePreferencesStore` remains completely untouched (`NOTE-05`).
 */
class EncryptedNotesLocalDataSource(
    private val notesDir: File,
    private val aeadCipher: NotesAeadCipher
) : NotesLocalDataSource {
    constructor(
        context: Context,
        aeadCipher: NotesAeadCipher = TinkNotesCryptoProvider(context.applicationContext).aeadCipher
    ) : this(
        notesDir = File(context.applicationContext.filesDir, NOTES_DIR_NAME),
        aeadCipher = aeadCipher
    )

    override fun saveNote(note: NoteEntry) {
        val safeId = EncryptedFileStoreSupport.sanitizeId(note.id, KIND_LABEL)
        notesDir.mkdirs()
        val encodedBytes = NoteEntryJsonCodec.encode(note).toByteArray(Charsets.UTF_8)
        val ciphertext = aeadCipher.encrypt(encodedBytes, safeId.toByteArray(Charsets.UTF_8))
        val targetFile = EncryptedFileStoreSupport.targetEncFile(notesDir, safeId)
        FileOutputStream(targetFile).use { out ->
            out.write(ciphertext)
            out.fd.sync()
        }
    }

    override fun loadAllNotes(): NotesLoadResult {
        if (!notesDir.isDirectory) {
            return NotesLoadResult(notes = emptyList(), quarantinedCount = 0)
        }
        val encryptedFiles = notesDir.listFiles { file ->
            file.isFile && file.name.endsWith(EncryptedFileStoreSupport.ENC_EXTENSION)
        } ?: emptyArray()

        val loaded = mutableListOf<NoteEntry>()
        var quarantinedCount = 0
        for (file in encryptedFiles) {
            val noteId = file.name.removeSuffix(EncryptedFileStoreSupport.ENC_EXTENSION)
            val decoded = readAndDecryptFile(file, noteId)
            if (decoded != null) {
                loaded += decoded
            } else {
                EncryptedFileStoreSupport.quarantineFile(notesDir, file)
                quarantinedCount++
            }
        }
        return NotesLoadResult(
            notes = loaded.sortedByDescending { it.updatedAtEpochMs },
            quarantinedCount = quarantinedCount
        )
    }

    override fun loadNoteById(noteId: String): NoteEntry? {
        val safeId = EncryptedFileStoreSupport.sanitizeIdOrNull(noteId, KIND_LABEL)
        val targetFile = safeId?.let { EncryptedFileStoreSupport.targetEncFile(notesDir, it) }
            ?.takeIf { it.isFile }
        return if (safeId != null && targetFile != null) {
            readAndDecryptFile(targetFile, safeId).also { entry ->
                if (entry == null) EncryptedFileStoreSupport.quarantineFile(notesDir, targetFile)
            }
        } else {
            null
        }
    }

    override fun deleteNote(noteId: String): Boolean =
        EncryptedFileStoreSupport.deleteEncFile(notesDir, noteId, KIND_LABEL)

    private fun readAndDecryptFile(file: File, noteId: String): NoteEntry? = try {
        val ciphertext = FileInputStream(file).use { it.readBytes() }
        val plaintext = aeadCipher.decrypt(ciphertext, noteId.toByteArray(Charsets.UTF_8))
        NoteEntryJsonCodec.decodeWithMigration(String(plaintext, Charsets.UTF_8))
    } catch (_: GeneralSecurityException) {
        null
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    internal companion object {
        const val NOTES_DIR_NAME = "encrypted_notes"
        private const val KIND_LABEL = "note"
    }
}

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
) {
    constructor(
        context: Context,
        aeadCipher: NotesAeadCipher = TinkNotesCryptoProvider(context.applicationContext).aeadCipher
    ) : this(
        notesDir = File(context.applicationContext.filesDir, NOTES_DIR_NAME),
        aeadCipher = aeadCipher
    )

    fun saveNote(note: NoteEntry) {
        val safeId = sanitizeId(note.id)
        notesDir.mkdirs()
        val encodedBytes = NoteEntryJsonCodec.encode(note).toByteArray(Charsets.UTF_8)
        val ciphertext = aeadCipher.encrypt(encodedBytes, safeId.toByteArray(Charsets.UTF_8))
        val targetFile = File(notesDir, "$safeId$ENC_EXTENSION")
        FileOutputStream(targetFile).use { out ->
            out.write(ciphertext)
            out.fd.sync()
        }
    }

    fun loadAllNotes(): NotesLoadResult {
        if (!notesDir.isDirectory) {
            return NotesLoadResult(notes = emptyList(), quarantinedCount = 0)
        }
        val encryptedFiles = notesDir.listFiles { file ->
            file.isFile && file.name.endsWith(ENC_EXTENSION)
        } ?: emptyArray()

        val loaded = mutableListOf<NoteEntry>()
        var quarantinedCount = 0
        for (file in encryptedFiles) {
            val noteId = file.name.removeSuffix(ENC_EXTENSION)
            val decoded = readAndDecryptFile(file, noteId)
            if (decoded != null) {
                loaded += decoded
            } else {
                quarantineFile(file)
                quarantinedCount++
            }
        }
        return NotesLoadResult(
            notes = loaded.sortedByDescending { it.updatedAtEpochMs },
            quarantinedCount = quarantinedCount
        )
    }

    fun loadNoteById(noteId: String): NoteEntry? {
        val safeId = runCatchingOrNull { sanitizeId(noteId) }
        val targetFile = safeId?.let { File(notesDir, "$it$ENC_EXTENSION") }?.takeIf { it.isFile }
        val decoded = if (safeId != null && targetFile != null) {
            readAndDecryptFile(targetFile, safeId).also { entry ->
                if (entry == null) quarantineFile(targetFile)
            }
        } else {
            null
        }
        return decoded
    }

    private inline fun <T> runCatchingOrNull(block: () -> T): T? = try {
        block()
    } catch (_: IllegalArgumentException) {
        null
    }

    fun deleteNote(noteId: String): Boolean {
        val safeId = try {
            sanitizeId(noteId)
        } catch (_: IllegalArgumentException) {
            return false
        }
        val targetFile = File(notesDir, "$safeId$ENC_EXTENSION")
        return targetFile.isFile && targetFile.delete()
    }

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

    private fun quarantineFile(file: File) {
        val quarantineDir = File(notesDir, QUARANTINE_DIR_NAME).apply { mkdirs() }
        val quarantined = File(quarantineDir, "${file.name}.corrupt")
        if (!file.renameTo(quarantined)) {
            file.delete()
        }
    }

    private fun sanitizeId(rawId: String): String {
        val trimmed = rawId.trim()
        require(SAFE_ID_REGEX.matches(trimmed)) {
            "Invalid note identifier format"
        }
        return trimmed
    }

    internal companion object {
        const val NOTES_DIR_NAME = "encrypted_notes"
        private const val QUARANTINE_DIR_NAME = "quarantine"
        private const val ENC_EXTENSION = ".enc"
        private val SAFE_ID_REGEX = Regex("^[A-Za-z0-9_-]{1,128}$")
    }
}

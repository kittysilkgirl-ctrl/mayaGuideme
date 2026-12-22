package maya.data.notes

/**
 * Pure-JVM authenticated encryption seam for serialized [maya.domain.notes.NoteEntry] payloads.
 */
interface NotesAeadCipher {
    fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray
    fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray
}

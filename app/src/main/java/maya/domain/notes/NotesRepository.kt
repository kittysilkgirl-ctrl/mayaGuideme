package maya.domain.notes

/**
 * Domain repository port for 100% on-device encrypted [NoteEntry] persistence.
 */
interface NotesRepository {
    suspend fun getNotes(): NotesLoadResult
    suspend fun getNoteById(noteId: String): NoteEntry?
    suspend fun saveNote(note: NoteEntry)
    suspend fun deleteNote(noteId: String): Boolean
}

package maya.data.notes

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import maya.domain.notes.NoteEntry
import maya.domain.notes.NotesLoadResult
import maya.domain.notes.NotesRepository

/**
 * IO-dispatched [NotesRepository] delegating strictly to [EncryptedNotesLocalDataSource] on-device.
 */
class NotesRepositoryImpl(
    private val localDataSource: EncryptedNotesLocalDataSource,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : NotesRepository {

    override suspend fun getNotes(): NotesLoadResult = withContext(ioDispatcher) {
        localDataSource.loadAllNotes()
    }

    override suspend fun getNoteById(noteId: String): NoteEntry? = withContext(ioDispatcher) {
        localDataSource.loadNoteById(noteId)
    }

    override suspend fun saveNote(note: NoteEntry) = withContext(ioDispatcher) {
        localDataSource.saveNote(note)
    }

    override suspend fun deleteNote(noteId: String): Boolean = withContext(ioDispatcher) {
        localDataSource.deleteNote(noteId)
    }
}

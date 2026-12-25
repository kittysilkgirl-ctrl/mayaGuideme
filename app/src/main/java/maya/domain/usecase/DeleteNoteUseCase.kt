package maya.domain.usecase

import maya.domain.notes.MediaRepository
import maya.domain.notes.NotesRepository

/**
 * Outcome of deleting a local note and its cascade-owned encrypted media attachments (`NOTE-03`).
 */
data class DeleteNoteOutcome(
    val noteDeleted: Boolean,
    val deletedMediaCount: Int
)

/**
 * Domain interactor contract for [DeleteNoteUseCase], enabling Kotlin `by` decorators.
 */
fun interface DeleteNoteInteractor {
    suspend fun execute(noteId: String): DeleteNoteOutcome
}

/**
 * Removes a [maya.domain.notes.NoteEntry] and cascade-deletes every referenced `.enc` blob in
 * `filesDir/encrypted_media/` (`NOTE-03`).
 */
class DeleteNoteUseCase(
    private val notesRepository: NotesRepository,
    private val mediaRepository: MediaRepository
) : DeleteNoteInteractor {
    override suspend fun execute(noteId: String): DeleteNoteOutcome {
        val existing = notesRepository.getNoteById(noteId)
        val mediaIds = existing?.mediaAttachments.orEmpty().map { it.mediaId }
        val noteDeleted = notesRepository.deleteNote(noteId)
        var deletedMediaCount = 0
        for (mediaId in mediaIds) {
            if (mediaRepository.deleteEncryptedImage(mediaId)) {
                deletedMediaCount++
            }
        }
        return DeleteNoteOutcome(
            noteDeleted = noteDeleted,
            deletedMediaCount = deletedMediaCount
        )
    }
}

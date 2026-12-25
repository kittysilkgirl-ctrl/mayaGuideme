package maya.domain.usecase

import maya.domain.notes.NotesLoadResult
import maya.domain.notes.NotesRepository

/**
 * Domain interactor contract for [GetNotesUseCase], enabling Kotlin `by` decorators.
 */
fun interface GetNotesInteractor {
    suspend fun execute(): NotesLoadResult
}

/**
 * Loads all locally encrypted [maya.domain.notes.NoteEntry] records ordered newest-first (`NOTE-01`, `NOTE-05`).
 */
class GetNotesUseCase(
    private val notesRepository: NotesRepository
) : GetNotesInteractor {
    override suspend fun execute(): NotesLoadResult = notesRepository.getNotes()
}

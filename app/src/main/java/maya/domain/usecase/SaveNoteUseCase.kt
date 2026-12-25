package maya.domain.usecase

import java.io.IOException
import java.security.GeneralSecurityException
import java.util.UUID
import maya.domain.notes.MediaAttachmentRef
import maya.domain.notes.NoteEntry
import maya.domain.notes.NoteGeoRef
import maya.domain.notes.NotesRepository

/**
 * Request model for creating or updating an encrypted local note.
 */
data class SaveNoteRequest(
    val id: String? = null,
    val text: String,
    val spatialStamp: String? = null,
    val geoRef: NoteGeoRef? = null,
    val mediaAttachments: List<MediaAttachmentRef> = emptyList(),
    val existingCreatedAtEpochMs: Long? = null
)

/**
 * Typed outcome returned by [SaveNoteUseCase] (`NOTE-01`, `NOTE-04`).
 */
sealed interface SaveNoteResult {
    data class Success(val note: NoteEntry) : SaveNoteResult

    sealed interface ValidationError : SaveNoteResult {
        data object EmptyNoteAndAttachments : ValidationError
    }

    data class StorageFailure(val message: String) : SaveNoteResult
}

/**
 * Domain interactor contract for [SaveNoteUseCase], enabling Kotlin `by` decorators.
 */
fun interface SaveNoteInteractor {
    suspend fun execute(request: SaveNoteRequest): SaveNoteResult
}

/**
 * Validates and persists a [NoteEntry] via [NotesRepository] strictly on-device (`NOTE-01`, `NOTE-04`).
 */
class SaveNoteUseCase(
    private val notesRepository: NotesRepository,
    private val clockEpochMs: () -> Long = { System.currentTimeMillis() },
    private val idGenerator: () -> String = { UUID.randomUUID().toString() }
) : SaveNoteInteractor {
    override suspend fun execute(request: SaveNoteRequest): SaveNoteResult {
        val trimmedText = request.text.trim()
        if (trimmedText.isEmpty() && request.mediaAttachments.isEmpty()) {
            return SaveNoteResult.ValidationError.EmptyNoteAndAttachments
        }

        val nowMs = clockEpochMs()
        val note = NoteEntry(
            id = request.id?.trim()?.takeIf { it.isNotEmpty() } ?: idGenerator(),
            text = trimmedText,
            createdAtEpochMs = request.existingCreatedAtEpochMs ?: nowMs,
            updatedAtEpochMs = nowMs,
            spatialStamp = request.spatialStamp?.trim()?.takeIf { it.isNotEmpty() },
            geoRef = request.geoRef,
            mediaAttachments = request.mediaAttachments,
            schemaVersion = NoteEntry.CURRENT_SCHEMA_VERSION
        )

        return try {
            notesRepository.saveNote(note)
            SaveNoteResult.Success(note)
        } catch (error: GeneralSecurityException) {
            SaveNoteResult.StorageFailure(error.message ?: "Unable to encrypt local note.")
        } catch (error: IOException) {
            SaveNoteResult.StorageFailure(error.message ?: "Unable to write encrypted note.")
        }
    }
}

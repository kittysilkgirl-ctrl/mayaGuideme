package maya.ui.notes

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import maya.domain.notes.MediaAttachmentRef
import maya.domain.notes.MediaLoadResult
import maya.domain.notes.MediaRepository
import maya.domain.notes.NoteGeoClusterer
import maya.domain.notes.NoteGeoRef
import maya.domain.usecase.DeleteNoteInteractor
import maya.domain.usecase.GetNotesInteractor
import maya.domain.usecase.SaveNoteInteractor
import maya.domain.usecase.SaveNoteRequest
import maya.domain.usecase.SaveNoteResult

/**
 * Domain use-case bundle for [NotesViewModel] keeping constructor arity compact.
 */
data class NotesInteractors(
    val getNotesUseCase: GetNotesInteractor,
    val saveNoteUseCase: SaveNoteInteractor,
    val deleteNoteUseCase: DeleteNoteInteractor,
    val mediaRepository: MediaRepository
)

/**
 * Consent-gated MVVM + UDF ViewModel for 100% on-device encrypted local note-taking and
 * encrypted local image attachments (`NOTE-01`..`NOTE-07`).
 */
class NotesViewModel(
    consentGrantedFlow: Flow<Boolean>,
    private val interactors: NotesInteractors,
    private val clockEpochMs: () -> Long = { System.currentTimeMillis() },
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    externalScope: CoroutineScope? = null
) : ViewModel() {

    private val scope: CoroutineScope = externalScope ?: viewModelScope
    private val mutableUiState = MutableStateFlow(NotesUiState())
    val uiState: StateFlow<NotesUiState> = mutableUiState.asStateFlow()

    init {
        scope.launch {
            consentGrantedFlow.collect { granted ->
                if (!granted) {
                    mutableUiState.update {
                        NotesUiState(
                            consentGranted = false,
                            groupByLocation = it.groupByLocation,
                            currentSpatialStamp = it.currentSpatialStamp,
                            currentGeoRef = it.currentGeoRef
                        )
                    }
                } else {
                    mutableUiState.update { it.copy(consentGranted = true) }
                    refreshNotes()
                }
            }
        }
    }

    fun onDraftTextChanged(text: String) {
        if (!mutableUiState.value.consentGranted) return
        mutableUiState.update {
            it.copy(draftText = text, validationHint = null, statusNotice = null)
        }
    }

    fun onToggleIncludeSpatialStamp(include: Boolean) {
        if (!mutableUiState.value.consentGranted) return
        mutableUiState.update { it.copy(includeSpatialStamp = include) }
    }

    fun onToggleGroupByLocation(enabled: Boolean) {
        if (!mutableUiState.value.consentGranted) return
        mutableUiState.update { it.copy(groupByLocation = enabled) }
    }

    fun onSpatialContextUpdated(spatialStamp: String?, geoRef: NoteGeoRef? = null) {
        mutableUiState.update {
            it.copy(
                currentSpatialStamp = spatialStamp?.trim()?.takeIf { value -> value.isNotEmpty() },
                currentGeoRef = geoRef
            )
        }
    }

    fun onAttachImageBytes(
        bytes: ByteArray,
        mimeType: String = MediaAttachmentRef.DEFAULT_IMAGE_MIME_TYPE,
        caption: String? = null
    ) {
        val current = mutableUiState.value
        if (!current.consentGranted || bytes.isEmpty()) return

        val mediaId = idGenerator()
        val nowMs = clockEpochMs()
        val stamp = current.currentSpatialStamp.takeIf { current.includeSpatialStamp }
        scope.launch {
            val result = interactors.mediaRepository.saveEncryptedImageBytes(mediaId, bytes)
            if (result.isSuccess) {
                val ref = MediaAttachmentRef(
                    mediaId = mediaId,
                    createdAtEpochMs = nowMs,
                    mimeType = mimeType,
                    caption = caption?.trim()?.takeIf { it.isNotEmpty() },
                    spatialStamp = stamp
                )
                mutableUiState.update { state ->
                    state.copy(
                        pendingAttachments = state.pendingAttachments + ref,
                        mediaDisplayStates = state.mediaDisplayStates +
                            (mediaId to NoteMediaDisplayState.Loaded(bytes, mimeType)),
                        validationHint = null
                    )
                }
            } else {
                mutableUiState.update { state ->
                    state.copy(validationHint = "Unable to encrypt image attachment on device.")
                }
            }
        }
    }

    fun onRemovePendingAttachment(mediaId: String) {
        if (!mutableUiState.value.consentGranted) return
        scope.launch {
            interactors.mediaRepository.deleteEncryptedImage(mediaId)
            mutableUiState.update { state ->
                state.copy(
                    pendingAttachments = state.pendingAttachments.filterNot { it.mediaId == mediaId },
                    mediaDisplayStates = state.mediaDisplayStates - mediaId
                )
            }
        }
    }

    fun onSaveNote() {
        val current = mutableUiState.value
        if (!current.consentGranted || current.isSaving) return

        mutableUiState.update { it.copy(isSaving = true, validationHint = null, statusNotice = null) }
        val activeStamp = current.currentSpatialStamp.takeIf { current.includeSpatialStamp }
        val activeGeoRef = current.currentGeoRef.takeIf { current.includeSpatialStamp }
        scope.launch {
            when (
                val outcome = interactors.saveNoteUseCase.execute(
                    SaveNoteRequest(
                        text = current.draftText,
                        spatialStamp = activeStamp,
                        geoRef = activeGeoRef,
                        mediaAttachments = current.pendingAttachments
                    )
                )
            ) {
                is SaveNoteResult.Success -> {
                    mutableUiState.update { state ->
                        state.copy(
                            isSaving = false,
                            draftText = "",
                            pendingAttachments = emptyList(),
                            validationHint = null,
                            statusNotice = SAVED_NOTICE
                        )
                    }
                    refreshNotes()
                }
                SaveNoteResult.ValidationError.EmptyNoteAndAttachments -> {
                    mutableUiState.update { state ->
                        state.copy(isSaving = false, validationHint = EMPTY_NOTE_HINT)
                    }
                }
                is SaveNoteResult.StorageFailure -> {
                    mutableUiState.update { state ->
                        state.copy(isSaving = false, validationHint = outcome.message)
                    }
                }
            }
        }
    }

    fun onDeleteNote(noteId: String) {
        val current = mutableUiState.value
        if (!current.consentGranted) return

        val removedMediaIds = current.notes
            .firstOrNull { it.id == noteId }
            ?.mediaAttachments
            .orEmpty()
            .map { it.mediaId }

        scope.launch {
            interactors.deleteNoteUseCase.execute(noteId)
            mutableUiState.update { state ->
                val remaining = state.notes.filterNot { it.id == noteId }
                state.copy(
                    notes = remaining,
                    groupedNotes = NoteGeoClusterer.groupByProximity(remaining),
                    mediaDisplayStates = state.mediaDisplayStates - removedMediaIds.toSet()
                )
            }
        }
    }

    fun onLoadMedia(
        mediaId: String,
        mimeType: String = MediaAttachmentRef.DEFAULT_IMAGE_MIME_TYPE
    ) {
        val current = mutableUiState.value
        if (!current.consentGranted) return
        val existing = current.mediaDisplayStates[mediaId]
        if (existing is NoteMediaDisplayState.Loaded || existing is NoteMediaDisplayState.Loading) {
            return
        }

        mutableUiState.update { state ->
            state.copy(mediaDisplayStates = state.mediaDisplayStates + (mediaId to NoteMediaDisplayState.Loading))
        }
        scope.launch {
            val resolved = when (val loadResult = interactors.mediaRepository.readEncryptedImage(mediaId)) {
                is MediaLoadResult.Available -> NoteMediaDisplayState.Loaded(loadResult.bytes, mimeType)
                MediaLoadResult.Missing,
                MediaLoadResult.Corrupted -> NoteMediaDisplayState.Unavailable()
            }
            mutableUiState.update { state ->
                state.copy(mediaDisplayStates = state.mediaDisplayStates + (mediaId to resolved))
            }
        }
    }

    private fun refreshNotes() {
        scope.launch {
            mutableUiState.update { it.copy(isLoading = true) }
            val result = interactors.getNotesUseCase.execute()
            mutableUiState.update { state ->
                state.copy(
                    isLoading = false,
                    notes = result.notes,
                    groupedNotes = NoteGeoClusterer.groupByProximity(result.notes),
                    quarantinedCount = result.quarantinedCount
                )
            }
        }
    }

    companion object {
        const val EMPTY_NOTE_HINT = "Enter a note or attach an image to save."
        const val SAVED_NOTICE = "Saved locally (encrypted on device)"
    }
}

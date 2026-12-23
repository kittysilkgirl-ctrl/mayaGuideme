package maya.ui.notes

import maya.domain.notes.MediaAttachmentRef
import maya.domain.notes.NoteEntry
import maya.domain.notes.NoteGeoGroup
import maya.domain.notes.NoteGeoRef

private const val HASH_PRIME = 31

/**
 * Immutable UDF state for [NotesScreen] (`local-notes-and-encrypted-media-storage.yaml`).
 */
data class NotesUiState(
    val consentGranted: Boolean = false,
    val isLoading: Boolean = false,
    val isSaving: Boolean = false,
    val notes: List<NoteEntry> = emptyList(),
    val groupedNotes: List<NoteGeoGroup> = emptyList(),
    val groupByLocation: Boolean = true,
    val draftText: String = "",
    val includeSpatialStamp: Boolean = true,
    val currentSpatialStamp: String? = null,
    val currentGeoRef: NoteGeoRef? = null,
    val pendingAttachments: List<MediaAttachmentRef> = emptyList(),
    val mediaDisplayStates: Map<String, NoteMediaDisplayState> = emptyMap(),
    val validationHint: String? = null,
    val statusNotice: String? = null,
    val quarantinedCount: Int = 0
)

/**
 * In-memory display state for an encrypted local media attachment (`NOTE-02`, `NOTE-06`).
 */
sealed interface NoteMediaDisplayState {
    data object Loading : NoteMediaDisplayState

    data class Loaded(
        val bytes: ByteArray,
        val mimeType: String = MediaAttachmentRef.DEFAULT_IMAGE_MIME_TYPE
    ) : NoteMediaDisplayState {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Loaded) return false
            return mimeType == other.mimeType && bytes.contentEquals(other.bytes)
        }

        override fun hashCode(): Int = HASH_PRIME * mimeType.hashCode() + bytes.contentHashCode()
    }

    data class Unavailable(
        val message: String = UNAVAILABLE_LABEL
    ) : NoteMediaDisplayState

    companion object {
        const val UNAVAILABLE_LABEL = "Image unavailable"
    }
}

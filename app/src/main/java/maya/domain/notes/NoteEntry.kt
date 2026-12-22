package maya.domain.notes

/**
 * Versioned encrypted local note domain entity stored strictly on-device (`NOTE-01`).
 */
data class NoteEntry(
    val id: String,
    val text: String,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val spatialStamp: String? = null,
    val mediaAttachments: List<MediaAttachmentRef> = emptyList(),
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION
) {
    companion object {
        const val CURRENT_SCHEMA_VERSION = 1
    }
}

/**
 * Result of loading locally encrypted notes, separating readable records from the count of
 * records quarantined after cryptographic or structural corruption (`NOTE-05`).
 */
data class NotesLoadResult(
    val notes: List<NoteEntry>,
    val quarantinedCount: Int = 0
)

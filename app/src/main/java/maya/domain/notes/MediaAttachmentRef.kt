package maya.domain.notes

/**
 * Lightweight metadata reference inside a [NoteEntry] pointing to an encrypted binary media blob
 * stored separately in `filesDir/encrypted_media/<mediaId>.enc` via Tink StreamingAead (`NOTE-02`).
 *
 * Raw image bytes and Base64 blobs are strictly prohibited inside note documents.
 */
data class MediaAttachmentRef(
    val mediaId: String,
    val createdAtEpochMs: Long,
    val mimeType: String = DEFAULT_IMAGE_MIME_TYPE,
    val caption: String? = null,
    val spatialStamp: String? = null
) {
    companion object {
        const val DEFAULT_IMAGE_MIME_TYPE = "image/jpeg"
    }
}

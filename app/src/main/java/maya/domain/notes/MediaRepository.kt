package maya.domain.notes

import java.io.InputStream

/**
 * Domain outcome when loading an encrypted media blob from local storage (`NOTE-05`, `NOTE-06`).
 */
sealed interface MediaLoadResult {
    data class Available(val bytes: ByteArray) : MediaLoadResult {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Available) return false
            return bytes.contentEquals(other.bytes)
        }

        override fun hashCode(): Int = bytes.contentHashCode()
    }

    data object Missing : MediaLoadResult
    data object Corrupted : MediaLoadResult
}

/**
 * Domain repository port for encrypted local media attachment blobs (`filesDir/encrypted_media/`).
 */
interface MediaRepository {
    suspend fun saveEncryptedImage(
        mediaId: String,
        inputStream: InputStream
    ): Result<Unit>

    suspend fun saveEncryptedImageBytes(
        mediaId: String,
        bytes: ByteArray
    ): Result<Unit>

    suspend fun readEncryptedImage(mediaId: String): MediaLoadResult

    suspend fun deleteEncryptedImage(mediaId: String): Boolean
}

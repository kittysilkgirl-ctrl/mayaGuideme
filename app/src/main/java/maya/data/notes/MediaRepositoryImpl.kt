package maya.data.notes

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.security.GeneralSecurityException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import maya.domain.notes.MediaLoadResult
import maya.domain.notes.MediaRepository

/**
 * IO-dispatched [MediaRepository] delegating strictly to [EncryptedMediaLocalDataSource] on-device.
 */
class MediaRepositoryImpl(
    private val localDataSource: EncryptedMediaLocalDataSource,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : MediaRepository {

    override suspend fun saveEncryptedImage(
        mediaId: String,
        inputStream: InputStream
    ): Result<Unit> = withContext(ioDispatcher) {
        try {
            localDataSource.saveEncryptedMedia(mediaId, inputStream)
            Result.success(Unit)
        } catch (error: GeneralSecurityException) {
            Result.failure(error)
        } catch (error: IOException) {
            Result.failure(error)
        } catch (error: IllegalArgumentException) {
            Result.failure(error)
        }
    }

    override suspend fun saveEncryptedImageBytes(
        mediaId: String,
        bytes: ByteArray
    ): Result<Unit> = saveEncryptedImage(mediaId, ByteArrayInputStream(bytes))

    override suspend fun readEncryptedImage(mediaId: String): MediaLoadResult =
        withContext(ioDispatcher) {
            localDataSource.readDecryptedMedia(mediaId)
        }

    override suspend fun deleteEncryptedImage(mediaId: String): Boolean =
        withContext(ioDispatcher) {
            localDataSource.deleteMedia(mediaId)
        }
}

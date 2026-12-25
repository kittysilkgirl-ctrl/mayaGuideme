package maya.data.notes

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.GeneralSecurityException
import maya.domain.notes.MediaLoadResult

/**
 * Local storage abstraction for encrypted binary media blobs, decoupling [MediaRepositoryImpl]
 * from concrete filesystem/Tink streaming implementation details.
 */
interface MediaLocalDataSource {
    fun saveEncryptedMedia(mediaId: String, inputStream: InputStream)
    fun readDecryptedMedia(mediaId: String): MediaLoadResult
    fun deleteMedia(mediaId: String): Boolean
}

/**
 * On-device Tink `StreamingAead` (`AES256_GCM_HKDF_4KB`) local binary media store persisting each
 * attachment inside `filesDir/encrypted_media/<mediaId>.enc`.
 *
 * Pipes incoming image bytes straight from memory/input stream through Tink's encrypting stream
 * without ever writing unencrypted temporary image files to `cacheDir` or `MediaStore` (`NOTE-02`).
 * Quarantines corrupted `.enc` blobs surgically on `GeneralSecurityException` (`NOTE-05`) and
 * returns [MediaLoadResult.Missing] cleanly on orphaned references (`NOTE-06`).
 */
class EncryptedMediaLocalDataSource(
    private val mediaDir: File,
    private val streamingCipher: MediaStreamingCipher
) : MediaLocalDataSource {
    constructor(
        context: Context,
        streamingCipher: MediaStreamingCipher =
            TinkNotesCryptoProvider(context.applicationContext).streamingCipher
    ) : this(
        mediaDir = File(context.applicationContext.filesDir, MEDIA_DIR_NAME),
        streamingCipher = streamingCipher
    )

    override fun saveEncryptedMedia(mediaId: String, inputStream: InputStream) {
        val safeId = EncryptedFileStoreSupport.sanitizeId(mediaId, KIND_LABEL)
        mediaDir.mkdirs()
        val targetFile = EncryptedFileStoreSupport.targetEncFile(mediaDir, safeId)
        FileOutputStream(targetFile).use { rawOut ->
            streamingCipher.newEncryptingStream(rawOut, safeId.toByteArray(Charsets.UTF_8)).use { encOut ->
                inputStream.copyTo(encOut)
            }
        }
    }

    override fun readDecryptedMedia(mediaId: String): MediaLoadResult {
        val safeId = EncryptedFileStoreSupport.sanitizeIdOrNull(mediaId, KIND_LABEL)
        val targetFile = safeId?.let { EncryptedFileStoreSupport.targetEncFile(mediaDir, it) }
            ?.takeIf { it.isFile }
        return if (safeId == null || targetFile == null) {
            MediaLoadResult.Missing
        } else {
            decryptFileToMemory(targetFile, safeId)
        }
    }

    private fun decryptFileToMemory(targetFile: File, safeId: String): MediaLoadResult = try {
        val output = ByteArrayOutputStream()
        FileInputStream(targetFile).use { rawIn ->
            streamingCipher.newDecryptingStream(rawIn, safeId.toByteArray(Charsets.UTF_8)).use { decIn ->
                decIn.copyTo(output)
            }
        }
        MediaLoadResult.Available(output.toByteArray())
    } catch (_: GeneralSecurityException) {
        EncryptedFileStoreSupport.quarantineFile(mediaDir, targetFile)
        MediaLoadResult.Corrupted
    } catch (_: IOException) {
        EncryptedFileStoreSupport.quarantineFile(mediaDir, targetFile)
        MediaLoadResult.Corrupted
    }

    override fun deleteMedia(mediaId: String): Boolean =
        EncryptedFileStoreSupport.deleteEncFile(mediaDir, mediaId, KIND_LABEL)

    internal companion object {
        const val MEDIA_DIR_NAME = "encrypted_media"
        private const val KIND_LABEL = "media"
    }
}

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
) {
    constructor(
        context: Context,
        streamingCipher: MediaStreamingCipher =
            TinkNotesCryptoProvider(context.applicationContext).streamingCipher
    ) : this(
        mediaDir = File(context.applicationContext.filesDir, MEDIA_DIR_NAME),
        streamingCipher = streamingCipher
    )

    fun saveEncryptedMedia(mediaId: String, inputStream: InputStream) {
        val safeId = sanitizeId(mediaId)
        mediaDir.mkdirs()
        val targetFile = File(mediaDir, "$safeId$ENC_EXTENSION")
        FileOutputStream(targetFile).use { rawOut ->
            streamingCipher.newEncryptingStream(rawOut, safeId.toByteArray(Charsets.UTF_8)).use { encOut ->
                inputStream.copyTo(encOut)
            }
        }
    }

    fun readDecryptedMedia(mediaId: String): MediaLoadResult {
        val safeId = try {
            sanitizeId(mediaId)
        } catch (_: IllegalArgumentException) {
            null
        }
        val targetFile = safeId?.let { File(mediaDir, "$it$ENC_EXTENSION") }?.takeIf { it.isFile }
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
        quarantineFile(targetFile)
        MediaLoadResult.Corrupted
    } catch (_: IOException) {
        quarantineFile(targetFile)
        MediaLoadResult.Corrupted
    }

    fun deleteMedia(mediaId: String): Boolean {
        val safeId = try {
            sanitizeId(mediaId)
        } catch (_: IllegalArgumentException) {
            return false
        }
        val targetFile = File(mediaDir, "$safeId$ENC_EXTENSION")
        return targetFile.isFile && targetFile.delete()
    }

    private fun quarantineFile(file: File) {
        val quarantineDir = File(mediaDir, QUARANTINE_DIR_NAME).apply { mkdirs() }
        val quarantined = File(quarantineDir, "${file.name}.corrupt")
        if (!file.renameTo(quarantined)) {
            file.delete()
        }
    }

    private fun sanitizeId(rawId: String): String {
        val trimmed = rawId.trim()
        require(SAFE_ID_REGEX.matches(trimmed)) {
            "Invalid media identifier format"
        }
        return trimmed
    }

    internal companion object {
        const val MEDIA_DIR_NAME = "encrypted_media"
        private const val QUARANTINE_DIR_NAME = "quarantine"
        private const val ENC_EXTENSION = ".enc"
        private val SAFE_ID_REGEX = Regex("^[A-Za-z0-9_-]{1,128}$")
    }
}

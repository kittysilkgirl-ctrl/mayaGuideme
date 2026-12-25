package maya.data.notes

import java.io.File

/**
 * DRY helper shared by [EncryptedNotesLocalDataSource] and [EncryptedMediaLocalDataSource]
 * for safe identifier validation, `.enc` path resolution, and surgical corruption quarantine.
 */
internal object EncryptedFileStoreSupport {

    const val ENC_EXTENSION = ".enc"
    private const val QUARANTINE_DIR_NAME = "quarantine"
    private val SAFE_ID_REGEX = Regex("^[A-Za-z0-9_-]{1,128}$")

    fun sanitizeId(rawId: String, kindLabel: String): String {
        val trimmed = rawId.trim()
        require(SAFE_ID_REGEX.matches(trimmed)) { "Invalid $kindLabel identifier format" }
        return trimmed
    }

    fun sanitizeIdOrNull(rawId: String, kindLabel: String): String? = try {
        sanitizeId(rawId, kindLabel)
    } catch (_: IllegalArgumentException) {
        null
    }

    fun targetEncFile(baseDir: File, safeId: String): File =
        File(baseDir, "$safeId$ENC_EXTENSION")

    fun deleteEncFile(baseDir: File, rawId: String, kindLabel: String): Boolean {
        val safeId = sanitizeIdOrNull(rawId, kindLabel) ?: return false
        val targetFile = targetEncFile(baseDir, safeId)
        return targetFile.isFile && targetFile.delete()
    }

    fun quarantineFile(baseDir: File, file: File) {
        val quarantineDir = File(baseDir, QUARANTINE_DIR_NAME).apply { mkdirs() }
        val quarantined = File(quarantineDir, "${file.name}.corrupt")
        if (!file.renameTo(quarantined)) {
            file.delete()
        }
    }
}

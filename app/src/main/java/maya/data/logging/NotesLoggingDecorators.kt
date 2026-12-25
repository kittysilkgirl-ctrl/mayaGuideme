package maya.data.logging

import java.io.InputStream
import maya.data.logging.OperationalLogSanitizer.sanitize
import maya.domain.notes.MediaLoadResult
import maya.domain.notes.MediaRepository
import maya.domain.notes.NoteEntry
import maya.domain.notes.NotesLoadResult
import maya.domain.notes.NotesRepository

/**
 * Kotlin `by`-delegation logging decorator for [NotesRepository].
 */
class LoggingNotesRepository(
    private val delegate: NotesRepository,
    private val log: OperationalLogSink = DefaultLogcatSink
) : NotesRepository by delegate {

    override suspend fun getNotes(): NotesLoadResult {
        log(MAYA_OPERATIONAL_LOG_TAG, "NotesRepository.getNotes()")
        return delegate.getNotes()
    }

    override suspend fun getNoteById(noteId: String): NoteEntry? {
        log(MAYA_OPERATIONAL_LOG_TAG, "NotesRepository.getNoteById(noteId=${sanitize(noteId)})")
        return delegate.getNoteById(noteId)
    }

    override suspend fun saveNote(note: NoteEntry) {
        log(MAYA_OPERATIONAL_LOG_TAG, "NotesRepository.saveNote(note=${sanitize(note)})")
        delegate.saveNote(note)
    }

    override suspend fun deleteNote(noteId: String): Boolean {
        log(MAYA_OPERATIONAL_LOG_TAG, "NotesRepository.deleteNote(noteId=${sanitize(noteId)})")
        return delegate.deleteNote(noteId)
    }
}

/**
 * Kotlin `by`-delegation logging decorator for [MediaRepository].
 */
class LoggingMediaRepository(
    private val delegate: MediaRepository,
    private val log: OperationalLogSink = DefaultLogcatSink
) : MediaRepository by delegate {

    override suspend fun saveEncryptedImage(
        mediaId: String,
        inputStream: InputStream
    ): Result<Unit> {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "MediaRepository.saveEncryptedImage(" +
                "mediaId=${sanitize(mediaId)}, inputStream=${sanitize(inputStream)})"
        )
        return delegate.saveEncryptedImage(mediaId, inputStream)
    }

    override suspend fun saveEncryptedImageBytes(
        mediaId: String,
        bytes: ByteArray
    ): Result<Unit> {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "MediaRepository.saveEncryptedImageBytes(" +
                "mediaId=${sanitize(mediaId)}, bytes=${sanitize(bytes)})"
        )
        return delegate.saveEncryptedImageBytes(mediaId, bytes)
    }

    override suspend fun readEncryptedImage(mediaId: String): MediaLoadResult {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "MediaRepository.readEncryptedImage(mediaId=${sanitize(mediaId)})"
        )
        return delegate.readEncryptedImage(mediaId)
    }

    override suspend fun deleteEncryptedImage(mediaId: String): Boolean {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "MediaRepository.deleteEncryptedImage(mediaId=${sanitize(mediaId)})"
        )
        return delegate.deleteEncryptedImage(mediaId)
    }
}

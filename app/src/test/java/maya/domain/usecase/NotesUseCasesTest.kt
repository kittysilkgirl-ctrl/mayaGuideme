package maya.domain.usecase

import java.io.InputStream
import kotlinx.coroutines.runBlocking
import maya.domain.notes.MediaAttachmentRef
import maya.domain.notes.MediaLoadResult
import maya.domain.notes.MediaRepository
import maya.domain.notes.NoteEntry
import maya.domain.notes.NoteGeoRef
import maya.domain.notes.NotesLoadResult
import maya.domain.notes.NotesRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [SaveNoteUseCase], [GetNotesUseCase], and [DeleteNoteUseCase] mapped to
 * `local-notes-and-encrypted-media-storage.yaml` (`NOTE-01`, `NOTE-03`, `NOTE-04`).
 */
class NotesUseCasesTest {

    @Test
    fun `NOTE-01 SaveNoteUseCase saves trimmed note with spatial stamp, geoRef, and attachments`() =
        runBlocking {
            val notesRepo = FakeNotesRepository()
            val saveUseCase = SaveNoteUseCase(
                notesRepository = notesRepo,
                clockEpochMs = { 1_700_000_000_000L },
                idGenerator = { "note-1" }
            )
            val attachment = MediaAttachmentRef(
                mediaId = "media-1",
                createdAtEpochMs = 1_700_000_000_000L
            )
            val geoRef = NoteGeoRef(latitude = 51.75330, longitude = -1.25400)

            val result = saveUseCase.execute(
                SaveNoteRequest(
                    text = "  Radcliffe Camera entrance  ",
                    spatialStamp = "///filled.count.soap",
                    geoRef = geoRef,
                    mediaAttachments = listOf(attachment)
                )
            )

            assertTrue(result is SaveNoteResult.Success)
            val saved = (result as SaveNoteResult.Success).note
            assertEquals("note-1", saved.id)
            assertEquals("Radcliffe Camera entrance", saved.text)
            assertEquals("///filled.count.soap", saved.spatialStamp)
            assertEquals(geoRef, saved.geoRef)
            assertEquals(listOf(attachment), saved.mediaAttachments)
            assertEquals(NoteEntry.CURRENT_SCHEMA_VERSION, saved.schemaVersion)
            assertEquals(1, notesRepo.entries.size)
        }

    @Test
    fun `NOTE-04 SaveNoteUseCase rejects whitespace-only note with zero attachments`() = runBlocking {
        val notesRepo = FakeNotesRepository()
        val saveUseCase = SaveNoteUseCase(notesRepository = notesRepo)

        val result = saveUseCase.execute(
            SaveNoteRequest(
                text = "   \n\t  ",
                mediaAttachments = emptyList()
            )
        )

        assertEquals(SaveNoteResult.ValidationError.EmptyNoteAndAttachments, result)
        assertTrue(notesRepo.entries.isEmpty())
    }

    @Test
    fun `NOTE-03 DeleteNoteUseCase cascade-deletes note and all referenced encrypted media blobs`() =
        runBlocking {
            val notesRepo = FakeNotesRepository()
            val mediaRepo = FakeMediaRepository()
            mediaRepo.blobs["media-a"] = byteArrayOf(1, 2, 3)
            mediaRepo.blobs["media-b"] = byteArrayOf(4, 5, 6)
            mediaRepo.blobs["media-other"] = byteArrayOf(7, 8, 9)

            notesRepo.saveNote(
                NoteEntry(
                    id = "note-with-media",
                    text = "Two photos",
                    createdAtEpochMs = 100L,
                    updatedAtEpochMs = 100L,
                    mediaAttachments = listOf(
                        MediaAttachmentRef("media-a", 100L),
                        MediaAttachmentRef("media-b", 100L)
                    )
                )
            )

            val deleteUseCase = DeleteNoteUseCase(notesRepo, mediaRepo)
            val outcome = deleteUseCase.execute("note-with-media")

            assertTrue(outcome.noteDeleted)
            assertEquals(2, outcome.deletedMediaCount)
            assertTrue(notesRepo.entries.isEmpty())
            assertFalse(mediaRepo.blobs.containsKey("media-a"))
            assertFalse(mediaRepo.blobs.containsKey("media-b"))
            assertTrue(mediaRepo.blobs.containsKey("media-other"))
        }

    @Test
    fun `GetNotesUseCase forwards notes and quarantined count`() = runBlocking {
        val notesRepo = FakeNotesRepository().apply {
            quarantinedCount = 1
            entries["n1"] = NoteEntry("n1", "Hello", 10L, 20L)
        }
        val getUseCase = GetNotesUseCase(notesRepo)

        val result = getUseCase.execute()

        assertEquals(1, result.notes.size)
        assertEquals(1, result.quarantinedCount)
    }

    private class FakeNotesRepository : NotesRepository {
        val entries = linkedMapOf<String, NoteEntry>()
        var quarantinedCount: Int = 0

        override suspend fun getNotes(): NotesLoadResult =
            NotesLoadResult(
                notes = entries.values.sortedByDescending { it.updatedAtEpochMs },
                quarantinedCount = quarantinedCount
            )

        override suspend fun getNoteById(noteId: String): NoteEntry? = entries[noteId]

        override suspend fun saveNote(note: NoteEntry) {
            entries[note.id] = note
        }

        override suspend fun deleteNote(noteId: String): Boolean = entries.remove(noteId) != null
    }

    private class FakeMediaRepository : MediaRepository {
        val blobs = linkedMapOf<String, ByteArray>()

        override suspend fun saveEncryptedImage(
            mediaId: String,
            inputStream: InputStream
        ): Result<Unit> {
            blobs[mediaId] = inputStream.readBytes()
            return Result.success(Unit)
        }

        override suspend fun saveEncryptedImageBytes(
            mediaId: String,
            bytes: ByteArray
        ): Result<Unit> {
            blobs[mediaId] = bytes
            return Result.success(Unit)
        }

        override suspend fun readEncryptedImage(mediaId: String): MediaLoadResult =
            blobs[mediaId]?.let { MediaLoadResult.Available(it) } ?: MediaLoadResult.Missing

        override suspend fun deleteEncryptedImage(mediaId: String): Boolean =
            blobs.remove(mediaId) != null
    }
}

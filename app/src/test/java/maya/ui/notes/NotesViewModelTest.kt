package maya.ui.notes

import java.io.InputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import maya.domain.notes.MediaAttachmentRef
import maya.domain.notes.MediaLoadResult
import maya.domain.notes.MediaRepository
import maya.domain.notes.NoteEntry
import maya.domain.notes.NotesLoadResult
import maya.domain.notes.NotesRepository
import maya.domain.usecase.DeleteNoteUseCase
import maya.domain.usecase.GetNotesUseCase
import maya.domain.usecase.SaveNoteUseCase
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * UDF & state-transition tests for [NotesViewModel] mapped to
 * `local-notes-and-encrypted-media-storage.yaml` (`NOTE-01`..`NOTE-07`).
 */
class NotesViewModelTest {

    private lateinit var testScope: CoroutineScope

    @Before
    fun setUp() {
        testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        testScope.cancel()
    }

    @Test
    fun `NOTE-07 blocks note creation and reading while consentGranted is false`() {
        val consentFlow = MutableStateFlow(false)
        val notesRepo = InMemoryNotesRepository().apply {
            entries["existing"] = NoteEntry("existing", "Hidden", 10L, 10L)
        }
        val mediaRepo = InMemoryMediaRepository()
        val vm = createViewModel(consentFlow, notesRepo, mediaRepo)

        assertFalse(vm.uiState.value.consentGranted)
        assertTrue(vm.uiState.value.notes.isEmpty())

        vm.onDraftTextChanged("Should be ignored")
        vm.onAttachImageBytes(byteArrayOf(1, 2, 3))
        vm.onSaveNote()
        assertEquals("", vm.uiState.value.draftText)
        assertEquals(1, notesRepo.entries.size)
        assertTrue(mediaRepo.blobs.isEmpty())

        // Granting consent loads encrypted notes
        consentFlow.value = true
        assertTrue(vm.uiState.value.consentGranted)
        assertEquals(1, vm.uiState.value.notes.size)
    }

    @Test
    fun `NOTE-01 NOTE-02 NOTE-03 NOTE-04 NOTE-06 full note and encrypted media lifecycle`() {
        val consentFlow = MutableStateFlow(true)
        val notesRepo = InMemoryNotesRepository()
        val mediaRepo = InMemoryMediaRepository()
        var seq = 0
        val vm = createViewModel(
            consentFlow = consentFlow,
            notesRepo = notesRepo,
            mediaRepo = mediaRepo,
            idGenerator = { "id-${++seq}" }
        )

        // NOTE-04: Blank submission produces calm validation hint & zero disk writes
        vm.onDraftTextChanged("   ")
        vm.onSaveNote()
        assertEquals(NotesViewModel.EMPTY_NOTE_HINT, vm.uiState.value.validationHint)
        assertTrue(notesRepo.entries.isEmpty())

        // NOTE-01 + NOTE-02: Attach encrypted bytes and save with spatial stamp
        val imageBytes = byteArrayOf(10, 20, 30, 40)
        vm.onSpatialContextUpdated("Radcliffe Camera · ///filled.count.soap")
        vm.onAttachImageBytes(imageBytes, MediaAttachmentRef.DEFAULT_IMAGE_MIME_TYPE)
        assertEquals(1, vm.uiState.value.pendingAttachments.size)
        val attachedId = vm.uiState.value.pendingAttachments.first().mediaId
        assertArrayEquals(imageBytes, mediaRepo.blobs[attachedId])

        vm.onDraftTextChanged("South side gate")
        vm.onSaveNote()
        assertEquals(1, vm.uiState.value.notes.size)
        assertEquals("", vm.uiState.value.draftText)
        assertTrue(vm.uiState.value.pendingAttachments.isEmpty())
        assertNull(vm.uiState.value.validationHint)

        val savedNote = vm.uiState.value.notes.first()
        assertEquals("Radcliffe Camera · ///filled.count.soap", savedNote.spatialStamp)
        assertEquals(listOf(attachedId), savedNote.mediaAttachments.map { it.mediaId })

        // NOTE-06: Missing blob surfaces calm 'Image unavailable' placeholder
        mediaRepo.blobs.remove(attachedId)
        vm.onLoadMedia("missing-id")
        assertEquals(
            NoteMediaDisplayState.Unavailable(NoteMediaDisplayState.UNAVAILABLE_LABEL),
            vm.uiState.value.mediaDisplayStates["missing-id"]
        )

        // NOTE-03: Delete note cascade-deletes attachments & updates state
        mediaRepo.blobs[attachedId] = imageBytes
        vm.onDeleteNote(savedNote.id)
        assertTrue(vm.uiState.value.notes.isEmpty())
        assertFalse(mediaRepo.blobs.containsKey(attachedId))
    }

    private fun createViewModel(
        consentFlow: MutableStateFlow<Boolean>,
        notesRepo: InMemoryNotesRepository,
        mediaRepo: InMemoryMediaRepository,
        idGenerator: () -> String = { "gen-id" }
    ): NotesViewModel = NotesViewModel(
        consentGrantedFlow = consentFlow,
        interactors = NotesInteractors(
            getNotesUseCase = GetNotesUseCase(notesRepo),
            saveNoteUseCase = SaveNoteUseCase(notesRepo, { 5_000L }, idGenerator),
            deleteNoteUseCase = DeleteNoteUseCase(notesRepo, mediaRepo),
            mediaRepository = mediaRepo
        ),
        clockEpochMs = { 5_000L },
        idGenerator = idGenerator,
        externalScope = testScope
    )

    private class InMemoryNotesRepository : NotesRepository {
        val entries = linkedMapOf<String, NoteEntry>()
        override suspend fun getNotes(): NotesLoadResult =
            NotesLoadResult(entries.values.sortedByDescending { it.updatedAtEpochMs })
        override suspend fun getNoteById(noteId: String): NoteEntry? = entries[noteId]
        override suspend fun saveNote(note: NoteEntry) {
            entries[note.id] = note
        }
        override suspend fun deleteNote(noteId: String): Boolean = entries.remove(noteId) != null
    }

    private class InMemoryMediaRepository : MediaRepository {
        val blobs = linkedMapOf<String, ByteArray>()
        override suspend fun saveEncryptedImage(mediaId: String, inputStream: InputStream): Result<Unit> {
            blobs[mediaId] = inputStream.readBytes()
            return Result.success(Unit)
        }
        override suspend fun saveEncryptedImageBytes(mediaId: String, bytes: ByteArray): Result<Unit> {
            blobs[mediaId] = bytes
            return Result.success(Unit)
        }
        override suspend fun readEncryptedImage(mediaId: String): MediaLoadResult =
            blobs[mediaId]?.let { MediaLoadResult.Available(it) } ?: MediaLoadResult.Missing
        override suspend fun deleteEncryptedImage(mediaId: String): Boolean = blobs.remove(mediaId) != null
    }
}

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
import maya.domain.notes.NoteGeoClusterer
import maya.domain.notes.NoteGeoRef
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
        assertTrue(vm.uiState.value.groupedNotes.isEmpty())
        assertFalse(mediaRepo.blobs.containsKey(attachedId))
    }

    @Test
    fun `groups notes within 20m geo-ref and toggles grouped vs timeline view`() {
        val consentFlow = MutableStateFlow(true)
        val notesRepo = InMemoryNotesRepository()
        val mediaRepo = InMemoryMediaRepository()
        var seq = 0
        var clock = 10_000L
        val vm = NotesViewModel(
            consentGrantedFlow = consentFlow,
            interactors = NotesInteractors(
                getNotesUseCase = GetNotesUseCase(notesRepo),
                saveNoteUseCase = SaveNoteUseCase(notesRepo, { clock }, { "id-${++seq}" }),
                deleteNoteUseCase = DeleteNoteUseCase(notesRepo, mediaRepo),
                mediaRepository = mediaRepo
            ),
            clockEpochMs = { clock },
            idGenerator = { "id-${++seq}" },
            externalScope = testScope
        )

        val origin = NoteGeoRef(latitude = 51.75330, longitude = -1.25400)
        val within12m = NoteGeoRef(latitude = 51.75341, longitude = -1.25400)
        val farAway = NoteGeoRef(latitude = 51.75380, longitude = -1.25400) // ~55 m north

        // Save first note at origin
        vm.onSpatialContextUpdated("Radcliffe Camera", origin)
        vm.onDraftTextChanged("South steps")
        vm.onSaveNote()

        // Save second note 12 m away -> should merge into same 20 m group
        clock = 20_000L
        vm.onSpatialContextUpdated("Radcliffe Camera", within12m)
        vm.onDraftTextChanged("Bench nearby")
        vm.onSaveNote()

        // Save third note ~55 m away -> separate group
        clock = 30_000L
        vm.onSpatialContextUpdated("Broad Street", farAway)
        vm.onDraftTextChanged("Bookshop door")
        vm.onSaveNote()

        // Save fourth note without geo-ref -> trailing unlocated group
        clock = 40_000L
        vm.onToggleIncludeSpatialStamp(false)
        vm.onDraftTextChanged("General reminder")
        vm.onSaveNote()

        val state = vm.uiState.value
        assertTrue(state.groupByLocation)
        assertEquals(3, state.groupedNotes.size)
        assertEquals("Broad Street", state.groupedNotes[0].label)
        assertEquals(1, state.groupedNotes[0].notes.size)
        assertEquals("Radcliffe Camera", state.groupedNotes[1].label)
        assertEquals(2, state.groupedNotes[1].notes.size)
        assertEquals(listOf("Bench nearby", "South steps"), state.groupedNotes[1].notes.map { it.text })
        assertEquals(NoteGeoClusterer.UNLOCATED_GROUP_ID, state.groupedNotes[2].groupId)
        assertNull(state.groupedNotes[2].anchorGeoRef)

        // Toggle between Grouped (20m) and All Notes timeline
        vm.onToggleGroupByLocation(false)
        assertFalse(vm.uiState.value.groupByLocation)
        vm.onToggleGroupByLocation(true)
        assertTrue(vm.uiState.value.groupByLocation)

        // Deleting the sole Broad Street note removes its group immediately
        val broadStreetId = state.groupedNotes[0].notes.single().id
        vm.onDeleteNote(broadStreetId)
        assertEquals(2, vm.uiState.value.groupedNotes.size)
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

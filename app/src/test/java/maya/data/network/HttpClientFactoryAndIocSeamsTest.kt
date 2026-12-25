package maya.data.network

import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import maya.data.emergency.OsrmEmergencyRouteRepository
import maya.data.emergency.OverpassEmergencyServicesDataSource
import maya.data.emergency.WebEmergencyPlaceDetailsEnricher
import maya.data.location.HttpWhat3WordsResolver
import maya.data.notes.MediaLocalDataSource
import maya.data.notes.MediaRepositoryImpl
import maya.data.notes.NotesLocalDataSource
import maya.data.notes.NotesRepositoryImpl
import maya.data.reconcile.CameraOrientationDto
import maya.data.reconcile.GpsRawDto
import maya.data.reconcile.NetworkLinkDto
import maya.data.reconcile.SpatialEdgeApiService
import maya.data.reconcile.SpatialEdgeEndpointConfig
import maya.data.reconcile.SpatialReconcileRequestDto
import maya.domain.notes.MediaLoadResult
import maya.domain.notes.NoteEntry
import maya.domain.notes.NotesLoadResult
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpClientFactoryAndIocSeamsTest {

    @Test
    fun `derived service clients share one OkHttp connection pool and dispatcher with custom timeouts`() {
        val base = OkHttpClient()

        val edge = SpatialEdgeApiService.defaultClient(base)
        val w3w = HttpWhat3WordsResolver.defaultWhat3WordsOkHttpClient(base)
        val overpass = OverpassEmergencyServicesDataSource.defaultOkHttpClient(base)
        val osrm = OsrmEmergencyRouteRepository.defaultOkHttpClient(base)
        val enricher = WebEmergencyPlaceDetailsEnricher.defaultOkHttpClient(base)

        val derived = listOf(edge, w3w, overpass, osrm, enricher)
        for (client in derived) {
            assertSame(base.connectionPool, client.connectionPool)
            assertSame(base.dispatcher, client.dispatcher)
        }
        assertEquals(8_000, edge.connectTimeoutMillis)
        assertEquals(25_000, edge.readTimeoutMillis)
        assertEquals(3_000, w3w.connectTimeoutMillis)
        assertEquals(4_000, w3w.callTimeoutMillis)
        assertEquals(18_000, overpass.callTimeoutMillis)
        assertEquals(7_000, osrm.callTimeoutMillis)
        assertEquals(5_000, enricher.callTimeoutMillis)
    }

    @Test
    fun `notes and media repositories accept pure in-memory data source interfaces`() = runBlocking {
        val storedNotes = linkedMapOf<String, NoteEntry>()
        val notesSource = object : NotesLocalDataSource {
            override fun saveNote(note: NoteEntry) {
                storedNotes[note.id] = note
            }
            override fun loadAllNotes() = NotesLoadResult(storedNotes.values.toList())
            override fun loadNoteById(noteId: String) = storedNotes[noteId]
            override fun deleteNote(noteId: String) = storedNotes.remove(noteId) != null
        }
        val storedBlobs = linkedMapOf<String, ByteArray>()
        val mediaSource = object : MediaLocalDataSource {
            override fun saveEncryptedMedia(mediaId: String, inputStream: InputStream) {
                storedBlobs[mediaId] = inputStream.readBytes()
            }
            override fun readDecryptedMedia(mediaId: String): MediaLoadResult =
                storedBlobs[mediaId]?.let { MediaLoadResult.Available(it) } ?: MediaLoadResult.Missing
            override fun deleteMedia(mediaId: String) = storedBlobs.remove(mediaId) != null
        }

        val notesRepo = NotesRepositoryImpl(notesSource, Dispatchers.Unconfined)
        val mediaRepo = MediaRepositoryImpl(mediaSource, Dispatchers.Unconfined)
        val note = NoteEntry("n1", "test", 1L, 2L)

        notesRepo.saveNote(note)
        assertEquals(note, notesRepo.getNoteById("n1"))
        assertEquals(1, notesRepo.getNotes().notes.size)
        assertTrue(notesRepo.deleteNote("n1"))

        assertTrue(mediaRepo.saveEncryptedImageBytes("m1", byteArrayOf(1, 2, 3)).isSuccess)
        val loaded = mediaRepo.readEncryptedImage("m1")
        assertTrue(loaded is MediaLoadResult.Available && loaded.bytes.contentEquals(byteArrayOf(1, 2, 3)))
        assertTrue(mediaRepo.deleteEncryptedImage("m1"))
    }

    @Test
    fun `SpatialEdgeApiService uses injected correlationIdGenerator when correlationId is omitted`() =
        runBlocking {
            var capturedCorrelationId: String? = null
            val fakeClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val req = chain.request()
                    capturedCorrelationId = req.header(SpatialEdgeApiService.HEADER_CORRELATION_ID)
                    val json = """
                        {
                          "reconciled_location": {"latitude": 51.5, "longitude": -0.1, "accuracy_m": 6.0},
                          "confidence_score": 0.9,
                          "fallback_to_raw_gps": false,
                          "comparable_waypoints": []
                        }
                    """.trimIndent()
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(json.toResponseBody("application/json".toMediaType()))
                        .build()
                }
                .build()

            val service = SpatialEdgeApiService(
                callFactory = fakeClient,
                correlationIdGenerator = { "deterministic-corr-id-42" }
            )
            service.reconcile(
                endpoint = SpatialEdgeEndpointConfig(
                    baseUrl = "https://edge.example.com",
                    consentGranted = true,
                    installId = "inst-1"
                ),
                requestDto = SpatialReconcileRequestDto(
                    captureEpochMs = 1_700_000_000_000L,
                    image768HighpassBase64 = null,
                    gpsRaw = GpsRawDto(51.5, -0.1, 8.0f, null, null),
                    cameraOrientation = CameraOrientationDto(0f, 0f, 0f),
                    networkLink = NetworkLinkDto("WIFI", null),
                    navigationTarget = null
                )
            )
            assertEquals("deterministic-corr-id-42", capturedCorrelationId)
        }
}

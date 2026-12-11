package maya.data.reconcile

import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import maya.domain.model.GpsFix
import maya.domain.reconcile.LocationSource
import maya.domain.reconcile.NavigationTargetPoint
import maya.domain.reconcile.SpatialSnapshot
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract serialization, DTO-to-Domain mapping, and OkHttp service unit tests
 * for `maya-spatial-edge` `/v1/spatial/reconcile`.
 */
class SpatialReconcileDtosTest {

    @Test
    fun `no-photo snapshot serializes image_768_highpass_base64 as explicit JSON null`() {
        val snapshot = SpatialSnapshot(
            captureEpochMs = 1_700_000_123_456L,
            image768HighpassBase64 = null,
            gpsRaw = GpsFix(
                latitude = 51.5074,
                longitude = -0.1278,
                altitudeM = 14.5,
                horizontalAccuracyM = 6.2f,
                bearingDeg = 180f,
                speedMps = 1.4f,
                fixAgeMs = 120L,
                timestampEpochMs = 1_700_000_123_336L
            ),
            azimuthDeg = 270f,
            pitchDeg = -4f,
            rollDeg = 1.5f,
            transportType = "WIFI",
            signalStrengthDbm = -68,
            navigationTarget = null
        )

        val json = snapshot.toDto().toJson()

        assertTrue(json.contains("\"image_768_highpass_base64\":null"))
        assertTrue(json.contains("\"navigation_target\":null"))
        assertTrue(json.contains("\"capture_epoch_ms\":1700000123456"))
        assertTrue(json.contains("\"transport_type\":\"WIFI\""))
    }

    @Test
    fun `with-photo snapshot serializes base64 image and navigation target`() {
        val snapshot = SpatialSnapshot(
            captureEpochMs = 1_700_000_999_000L,
            image768HighpassBase64 = "dGVzdC1qcGVn",
            gpsRaw = GpsFix(51.5074, -0.1278, null, 8f, null, 100L, 1_700_000_998_900L),
            azimuthDeg = 90f,
            pitchDeg = 0f,
            rollDeg = 0f,
            transportType = "CELLULAR",
            signalStrengthDbm = -95,
            navigationTarget = NavigationTargetPoint(51.5080, -0.1260, "Charing Cross")
        )

        val json = snapshot.toDto().toJson()

        assertTrue(json.contains("\"image_768_highpass_base64\":\"dGVzdC1qcGVn\""))
        assertTrue(json.contains("\"label\":\"Charing Cross\""))
        assertTrue(json.contains("\"signal_strength_dbm\":-95"))
    }

    @Test
    fun `deserializes SpatialReconcileResponse and maps DTO to domain ReconciledFix`() {
        val rawResponse = """
            {
              "reconciled_location": {"latitude": 51.5075, "longitude": -0.1276, "accuracy_m": 4.5},
              "confidence_score": 0.91,
              "fallback_to_raw_gps": false,
              "comparable_waypoints": [
                {
                  "name": "National Gallery",
                  "category": "museum",
                  "latitude": 51.5089,
                  "longitude": -0.1283,
                  "distance_m": 42.0,
                  "bearing_deg": 12.5
                }
              ],
              "heading_to_destination_deg": 48.0,
              "distance_to_destination_m": 115.0
            }
        """.trimIndent()

        val dto = parseSpatialReconcileResponseDto(rawResponse)
        val domain = dto.toDomain()

        assertEquals(LocationSource.HOSTED_RECONCILED, domain.locationSource)
        assertEquals(51.5075, domain.latitude, 1e-6)
        assertEquals(-0.1276, domain.longitude, 1e-6)
        assertEquals(4.5f, domain.accuracyMeters, 1e-4f)
        assertEquals(0.91f, domain.confidenceScore, 1e-4f)
        assertEquals(1, domain.comparableWaypoints.size)
        assertEquals("National Gallery", domain.comparableWaypoints.first().name)
        assertEquals(48f, domain.headingToDestinationDeg ?: -1f, 1e-4f)
        assertEquals(115f, domain.distanceToDestinationMeters ?: -1f, 1e-4f)
    }

    @Test
    fun `SpatialEdgeApiService sends Bearer header and parses 200 OK`() = runBlocking {
        var capturedAuthHeader: String? = null
        var capturedPath: String? = null
        var capturedBody = ""

        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                capturedAuthHeader = req.header("Authorization")
                capturedPath = req.url.encodedPath
                val buf = Buffer()
                req.body?.writeTo(buf)
                capturedBody = buf.readUtf8()
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(
                        """
                        {
                          "reconciled_location": {"latitude": 51.5074, "longitude": -0.1278, "accuracy_m": 5.0},
                          "confidence_score": 0.82,
                          "fallback_to_raw_gps": false,
                          "comparable_waypoints": [],
                          "heading_to_destination_deg": null,
                          "distance_to_destination_m": null
                        }
                        """.trimIndent().toResponseBody("application/json".toMediaType())
                    )
                    .build()
            }
            .build()

        val service = SpatialEdgeApiService(mockClient)
        val repository = SpatialReconciliationRepositoryImpl(
            apiService = service,
            endpointConfigProvider = {
                SpatialEdgeEndpointConfig(
                    baseUrl = "https://maya-spatial-edge.example.run.app/",
                    bearerApiKey = "edge-bearer-test-token"
                )
            },
            ioDispatcher = Dispatchers.Unconfined
        )

        val result = repository.reconcile(minimalNoPhotoSnapshot())

        assertTrue(result.isSuccess)
        assertEquals("Bearer edge-bearer-test-token", capturedAuthHeader)
        assertEquals("/v1/spatial/reconcile", capturedPath)
        assertTrue(capturedBody.contains("\"image_768_highpass_base64\":null"))
        val fix = result.getOrThrow()
        assertEquals(LocationSource.HOSTED_RECONCILED, fix.locationSource)
        assertNull(fix.headingToDestinationDeg)
    }

    @Test
    fun `SpatialReconciliationRepositoryImpl traps HTTP 401 and network failure into Result failure`() =
        runBlocking {
            val unauthorizedClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(401)
                        .message("Unauthorized")
                        .body("{\"detail\":\"Unauthorized\"}".toResponseBody("application/json".toMediaType()))
                        .build()
                }
                .build()

            val repo401 = SpatialReconciliationRepositoryImpl(
                apiService = SpatialEdgeApiService(unauthorizedClient),
                endpointConfigProvider = {
                    SpatialEdgeEndpointConfig("https://maya-spatial-edge.example.run.app", "wrong-key")
                },
                ioDispatcher = Dispatchers.Unconfined
            )

            val snapshot = minimalNoPhotoSnapshot()
            val res401 = repo401.reconcile(snapshot)
            assertFalse(res401.isSuccess)
            assertTrue(res401.exceptionOrNull() is SpatialEdgeHttpException)

            val ioClient = OkHttpClient.Builder()
                .addInterceptor { throw IOException("Socket timeout") }
                .build()
            val repoIo = SpatialReconciliationRepositoryImpl(
                apiService = SpatialEdgeApiService(ioClient),
                endpointConfigProvider = {
                    SpatialEdgeEndpointConfig("https://maya-spatial-edge.example.run.app", "valid-key")
                },
                ioDispatcher = Dispatchers.Unconfined
            )
            assertTrue(repoIo.reconcile(snapshot).isFailure)
        }

    private fun minimalNoPhotoSnapshot() = SpatialSnapshot(
        captureEpochMs = 1_700_000_000_000L,
        image768HighpassBase64 = null,
        gpsRaw = GpsFix(51.5074, -0.1278, null, 7f, null, 50L, 1_700_000_000_000L),
        azimuthDeg = 45f,
        pitchDeg = 0f,
        rollDeg = 0f,
        transportType = "WIFI",
        signalStrengthDbm = null,
        navigationTarget = null
    )
}

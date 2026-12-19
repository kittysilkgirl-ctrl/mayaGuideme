package maya.data.reconcile

import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import maya.domain.model.GpsFix
import maya.domain.quota.QuotaChannel
import maya.domain.quota.QuotaScope
import maya.domain.reconcile.LocationSource
import maya.domain.reconcile.NavigationTargetPoint
import maya.domain.reconcile.ReconciliationMode
import maya.domain.reconcile.SpatialQuotaErrorCode
import maya.domain.reconcile.SpatialSnapshot
import maya.domain.reconcile.What3WordsErrorReason
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract serialization and DTO-to-Domain mapping unit tests for `maya-spatial-edge`
 * `POST /v1/spatial/reconcile`, including `QuotaStatusDto` (`HTTP 200`) and
 * `SpatialReconcileQuotaErrorDto` (`HTTP 401`/`403`/`429`/`503`).
 */
class SpatialReconcileDtosTest {

    @Test
    fun `no-photo snapshot serializes image_768_highpass_base64 as explicit JSON null`() {
        // Given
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

        // When
        val json = snapshot.toDto().toJson()

        // Then
        assertTrue(json.contains("\"image_768_highpass_base64\":null"))
        assertTrue(json.contains("\"navigation_target\":null"))
        assertTrue(json.contains("\"capture_epoch_ms\":1700000123456"))
        assertTrue(json.contains("\"transport_type\":\"WIFI\""))
    }

    @Test
    fun `with-photo snapshot serializes base64 image and navigation target`() {
        // Given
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

        // When
        val json = snapshot.toDto().toJson()

        // Then
        assertTrue(json.contains("\"image_768_highpass_base64\":\"dGVzdC1qcGVn\""))
        assertTrue(json.contains("\"label\":\"Charing Cross\""))
        assertTrue(json.contains("\"signal_strength_dbm\":-95"))
    }

    @Test
    fun `deserializes SpatialReconcileResponse with street_address what3words and QuotaStatusDto`() {
        // Given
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
              "distance_to_destination_m": 115.0,
              "street_address": "Trafalgar Square, London",
              "what3words": "///filled.count.soap",
              "quota_status": {
                "gemini_exhausted": false,
                "what3words_exhausted": false,
                "exhausted_scope": null,
                "what3words_error_reason": null,
                "resupply_window_hours": 24
              }
            }
        """.trimIndent()

        // When
        val dto = parseSpatialReconcileResponseDto(rawResponse)
        val domain = dto.toDomain()

        // Then
        assertEquals(LocationSource.HOSTED_RECONCILED, domain.locationSource)
        assertEquals(51.5075, domain.latitude, 1e-6)
        assertEquals(-0.1276, domain.longitude, 1e-6)
        assertEquals("Trafalgar Square, London", domain.streetAddress)
        assertEquals("///filled.count.soap", domain.what3words)
        assertFalse(domain.visualFrameUsed)
        assertEquals(ReconciliationMode.GPS_AND_OSM_ONLY, domain.reconciliationMode)
        val quota = requireNotNull(domain.quotaStatus)
        assertFalse(quota.geminiExhausted)
        assertFalse(quota.what3wordsExhausted)
        assertNull(quota.exhaustedScope)
        assertNull(quota.what3wordsErrorReason)
        assertEquals(24, quota.resupplyWindowHours)
    }

    @Test
    fun `deserializes visual_frame_used and reconciliation_mode and clamps RAW_GPS_FALLBACK invariants`() {
        val visualJson = """
            {
              "reconciled_location": {"latitude": 51.7534, "longitude": -1.2540, "accuracy_m": 4.2},
              "confidence_score": 0.93,
              "fallback_to_raw_gps": false,
              "comparable_waypoints": [],
              "heading_to_destination_deg": null,
              "distance_to_destination_m": null,
              "street_address": "Catte Street",
              "what3words": "///filled.count.soap",
              "visual_frame_used": true,
              "reconciliation_mode": "VISUAL_AND_OSM"
            }
        """.trimIndent()

        val visualFix = parseSpatialReconcileResponseDto(visualJson).toDomain()
        assertTrue(visualFix.visualFrameUsed)
        assertEquals(ReconciliationMode.VISUAL_AND_OSM, visualFix.reconciliationMode)
        assertEquals("Catte Street", visualFix.streetAddress)

        val indoorFallbackJson = """
            {
              "reconciled_location": {"latitude": 51.7520, "longitude": -1.2577, "accuracy_m": 28.0},
              "confidence_score": 0.25,
              "fallback_to_raw_gps": true,
              "comparable_waypoints": [],
              "heading_to_destination_deg": null,
              "distance_to_destination_m": null,
              "street_address": "Invented Street",
              "what3words": null,
              "visual_frame_used": true,
              "reconciliation_mode": "RAW_GPS_FALLBACK"
            }
        """.trimIndent()

        val fallbackFix = parseSpatialReconcileResponseDto(indoorFallbackJson).toDomain()
        assertEquals(LocationSource.RAW_GPS_FALLBACK, fallbackFix.locationSource)
        assertFalse(fallbackFix.visualFrameUsed)
        assertEquals(ReconciliationMode.RAW_GPS_FALLBACK, fallbackFix.reconciliationMode)
        assertNull(fallbackFix.streetAddress)

        val badModeJson = visualJson.replace("VISUAL_AND_OSM", "MADE_UP_MODE")
        assertTrue(runCatching { parseSpatialReconcileResponseDto(badModeJson) }.isFailure)
    }

    @Test
    fun `deserializes partial HTTP 200 what3words degradation QuotaStatusDto and rejects extra keys`() {
        // Given
        val partialW3wJson = """
            {
              "reconciled_location": {"latitude": 51.5075, "longitude": -0.1276, "accuracy_m": 4.5},
              "confidence_score": 0.89,
              "fallback_to_raw_gps": false,
              "comparable_waypoints": [],
              "heading_to_destination_deg": null,
              "distance_to_destination_m": null,
              "street_address": "Broad Street, Oxford",
              "what3words": null,
              "quota_status": {
                "gemini_exhausted": false,
                "what3words_exhausted": true,
                "exhausted_scope": "SHARED_FREE_TIER",
                "what3words_error_reason": "QUOTA_EXCEEDED",
                "resupply_window_hours": 24
              }
            }
        """.trimIndent()

        // When
        val domain = parseSpatialReconcileResponseDto(partialW3wJson).toDomain()

        // Then
        assertNull(domain.what3words)
        val quota = requireNotNull(domain.quotaStatus)
        assertTrue(quota.what3wordsExhausted)
        assertEquals(QuotaScope.SHARED_FREE_TIER, quota.exhaustedScope)
        assertEquals(What3WordsErrorReason.QUOTA_EXCEEDED, quota.what3wordsErrorReason)

        // Strict additionalProperties: false check on QuotaStatusDto
        val extraFieldJson = partialW3wJson.replace(
            "\"resupply_window_hours\": 24",
            "\"resupply_window_hours\": 24, \"unexpected\": true"
        )
        val rejected = runCatching { parseSpatialReconcileResponseDto(extraFieldJson) }
        assertTrue(rejected.isFailure)
    }

    @Test
    fun `parses SpatialReconcileQuotaErrorDto strictly per YAML schema`() {
        // Given
        val shared429 = """
            {
              "error_code": "SHARED_QUOTA_EXHAUSTED",
              "exhausted_service": "GEMINI_SPATIAL",
              "exhausted_scope": "SHARED_FREE_TIER",
              "retryable": false,
              "resupply_window_hours": 24
            }
        """.trimIndent()

        val burst429 = """
            {
              "error_code": "TRANSIENT_RATE_BURST",
              "exhausted_service": "GEMINI_SPATIAL",
              "exhausted_scope": "SHARED_FREE_TIER",
              "retryable": true,
              "resupply_window_hours": null
            }
        """.trimIndent()

        // When
        val parsedShared = requireNotNull(parseSpatialReconcileQuotaErrorDtoOrNull(shared429)).toDomain(429)
        val parsedBurst = requireNotNull(parseSpatialReconcileQuotaErrorDtoOrNull(burst429)).toDomain(429)

        // Then
        assertEquals(SpatialQuotaErrorCode.SHARED_QUOTA_EXHAUSTED, parsedShared.errorCode)
        assertEquals(QuotaChannel.GEMINI_SPATIAL, parsedShared.exhaustedService)
        assertEquals(QuotaScope.SHARED_FREE_TIER, parsedShared.exhaustedScope)
        assertFalse(parsedShared.retryable)
        assertEquals(24, parsedShared.resupplyWindowHours)

        assertEquals(SpatialQuotaErrorCode.TRANSIENT_RATE_BURST, parsedBurst.errorCode)
        assertTrue(parsedBurst.retryable)
        assertNull(parsedBurst.resupplyWindowHours)
        assertNull(parseSpatialReconcileQuotaErrorDtoOrNull("{\"detail\":\"Unauthorized\"}"))
    }

    @Test
    fun `SpatialReconciliationRepositoryImpl traps HTTP 401 quota payload and IOException into Result failure`() =
        runBlocking {
            // Given
            val unauthorizedClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(401)
                        .message("Unauthorized")
                        .body(
                            """
                            {
                              "error_code": "USER_BYOK_INVALID",
                              "exhausted_service": "GEMINI_SPATIAL",
                              "exhausted_scope": "USER_BYOK",
                              "retryable": false,
                              "resupply_window_hours": null
                            }
                            """.trimIndent().toResponseBody("application/json".toMediaType())
                        )
                        .build()
                }
                .build()

            val repo401 = SpatialReconciliationRepositoryImpl(
                apiService = SpatialEdgeApiService(unauthorizedClient),
                endpointConfigProvider = {
                    SpatialEdgeEndpointConfig(
                        baseUrl = "https://maya-spatial-edge.example.run.app",
                        consentGranted = true,
                        installId = "11111111-2222-4333-8444-555555555555",
                        geminiApiKey = "AIzaUserKey123"
                    )
                },
                ioDispatcher = Dispatchers.Unconfined
            )

            // When
            val snapshot = minimalNoPhotoSnapshot()
            val res401 = repo401.reconcile(snapshot)

            // Then
            assertFalse(res401.isSuccess)
            val err = res401.exceptionOrNull() as? SpatialEdgeHttpException
            assertNotNull(err)
            assertEquals(SpatialQuotaErrorCode.USER_BYOK_INVALID, err?.quotaFailure?.errorCode)

            val ioClient = OkHttpClient.Builder()
                .addInterceptor { throw IOException("Socket timeout") }
                .build()
            val repoIo = SpatialReconciliationRepositoryImpl(
                apiService = SpatialEdgeApiService(ioClient),
                endpointConfigProvider = {
                    SpatialEdgeEndpointConfig(
                        baseUrl = "https://maya-spatial-edge.example.run.app",
                        consentGranted = true,
                        installId = "11111111-2222-4333-8444-555555555555"
                    )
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

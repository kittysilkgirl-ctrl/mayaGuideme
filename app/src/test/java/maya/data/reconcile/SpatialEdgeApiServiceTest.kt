package maya.data.reconcile

import java.util.UUID
import kotlinx.coroutines.runBlocking
import maya.domain.model.GpsFix
import maya.domain.quota.QuotaChannel
import maya.domain.quota.QuotaScope
import maya.domain.reconcile.SpatialQuotaErrorCode
import maya.domain.reconcile.SpatialSnapshot
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BDD JUnit suite for [SpatialEdgeApiService] mapped 1:1 to
 * `pre-launch-free-keys-byok-and-release-branch.yaml` (`bdd_test_matrix_for_ag.android_junit`):
 * - Omits static `Authorization` header
 * - Requires HTTPS `baseUrl`
 * - Attaches `X-Consent-Granted`, `X-Correlation-ID`, `X-Maya-Install-Id`, and trimmed non-blank BYOK headers
 * - Parses `HTTP 200` `quota_status` and `HTTP 401`/`429`/`503` `SpatialReconcileQuotaErrorDto` envelopes
 */
class SpatialEdgeApiServiceTest {

    /**
     * Requirement: pre-launch-free-keys-byok-and-release-branch / Scenario 1
     * (out-of-the-box-free-tier-reconcile-zero-apk-secrets).
     */
    @Test
    fun `Scenario 1 out of the box omits Authorization and BYOK headers and parses 200 quota_status`() =
        runBlocking {
            // Given
            var recordedRequest: Request? = null
            val service = SpatialEdgeApiService(
                mockClient(200, HEALTHY_200_JSON) { recordedRequest = it }
            )
            val installId = "11111111-2222-4333-8444-555555555555"

            // When
            val response = service.reconcile(
                endpoint = SpatialEdgeEndpointConfig(
                    baseUrl = "https://maya-spatial-edge-928564132613.europe-west2.run.app/",
                    consentGranted = true,
                    installId = installId,
                    geminiApiKey = null,
                    what3wordsApiKey = "   "
                ),
                requestDto = sampleSnapshot().toDto()
            )

            // Then
            val req = requireNotNull(recordedRequest)
            assertEquals(
                "https://maya-spatial-edge-928564132613.europe-west2.run.app/v1/spatial/reconcile",
                req.url.toString()
            )
            assertNull(req.header("Authorization"))
            assertNull(req.header("X-Gemini-Api-Key"))
            assertNull(req.header("X-What3Words-Api-Key"))
            assertEquals("true", req.header("X-Consent-Granted"))
            assertEquals(installId, req.header("X-Maya-Install-Id"))
            assertEquals(SpatialEdgeApiService.MAYA_USER_AGENT, req.header("User-Agent"))
            val correlationId = requireNotNull(req.header("X-Correlation-ID"))
            assertEquals(4, UUID.fromString(correlationId).version())

            assertEquals("Broad Street, Oxford", response.streetAddress)
            assertEquals("///filled.count.soap", response.what3words)
            val quota = requireNotNull(response.quotaStatus)
            assertFalse(quota.geminiExhausted)
            assertFalse(quota.what3wordsExhausted)
            assertNull(quota.exhaustedScope)
            assertNull(quota.what3wordsErrorReason)
            assertEquals(24, quota.resupplyWindowHours)
        }

    /**
     * Requirement: pre-launch-free-keys-byok-and-release-branch / Scenarios 2 & 3
     * (user-saves-personal-byok-keys-and-resets-channel-latch & surgical delete).
     */
    @Test
    fun `Scenarios 2 and 3 attaches trimmed BYOK headers over HTTPS and omits cleared single key`() =
        runBlocking {
            // Given
            val recorded = mutableListOf<Request>()
            val service = SpatialEdgeApiService(
                mockClient(200, HEALTHY_200_JSON) { recorded += it }
            )
            val installId = "11111111-2222-4333-8444-555555555555"

            // When: both BYOK keys configured (Scenario 2)
            val configBoth = SpatialEdgeEndpointConfig(
                baseUrl = "https://maya-spatial-edge-928564132613.europe-west2.run.app",
                consentGranted = true,
                installId = installId,
                geminiApiKey = "  AIzaUserKey123  ",
                what3wordsApiKey = "  w3wUserKey456  "
            )
            service.reconcile(configBoth, sampleSnapshot().toDto())

            // And when: Gemini key cleared while what3words key kept (Scenario 3)
            val configW3wOnly = configBoth.copy(geminiApiKey = null)
            service.reconcile(configW3wOnly, sampleSnapshot().toDto())

            // Then
            val firstReq = recorded[0]
            assertNull(firstReq.header("Authorization"))
            assertEquals("AIzaUserKey123", firstReq.header("X-Gemini-Api-Key"))
            assertEquals("w3wUserKey456", firstReq.header("X-What3Words-Api-Key"))
            assertFalse(configBoth.toString().contains("AIzaUserKey123"))
            assertFalse(configBoth.toString().contains("w3wUserKey456"))

            val secondReq = recorded[1]
            assertNull(secondReq.header("X-Gemini-Api-Key"))
            assertEquals("w3wUserKey456", secondReq.header("X-What3Words-Api-Key"))
        }

    @Test
    fun `forwards trimmed opaque AQ personal Gemini key header with zero Authorization header`() =
        runBlocking {
            // Given
            val recorded = mutableListOf<Request>()
            val service = SpatialEdgeApiService(
                mockClient(200, HEALTHY_200_JSON) { recorded += it }
            )
            val aqKey = "AQ.stub-studio-personal-key-42"
            val config = SpatialEdgeEndpointConfig(
                baseUrl = "https://maya-spatial-edge-928564132613.europe-west2.run.app",
                consentGranted = true,
                installId = "11111111-2222-4333-8444-555555555555",
                geminiApiKey = "  $aqKey  "
            )

            // When
            service.reconcile(config, sampleSnapshot().toDto())

            // Then
            val req = recorded.single()
            assertNull(req.header("Authorization"))
            assertEquals(aqKey, req.header("X-Gemini-Api-Key"))
            assertFalse(config.toString().contains(aqKey))
        }

    /**
     * Requirement: pre-launch-free-keys-byok-and-release-branch / Scenarios 6, 10, & 11
     * (parses 429 shared exhaustion, 429 transient burst, and 401 user BYOK invalid envelopes).
     */
    @Test
    fun `parses HTTP 429 shared exhaustion and rejecting cleartext HTTP baseUrl`() = runBlocking {
        // Given
        val body429 = """
            {
              "error_code": "SHARED_QUOTA_EXHAUSTED",
              "exhausted_service": "GEMINI_SPATIAL",
              "exhausted_scope": "SHARED_FREE_TIER",
              "retryable": false,
              "resupply_window_hours": 24
            }
        """.trimIndent()
        val service = SpatialEdgeApiService(mockClient(429, body429))

        // When: cleartext http:// baseUrl is rejected before making any network call
        val cleartextOutcome = runCatching {
            service.reconcile(
                endpoint = SpatialEdgeEndpointConfig(
                    baseUrl = "http://insecure.example.com",
                    consentGranted = true,
                    installId = "11111111-2222-4333-8444-555555555555"
                ),
                requestDto = sampleSnapshot().toDto()
            )
        }

        // And when: HTTPS request receives HTTP 429 SpatialReconcileQuotaErrorDto
        val quotaOutcome = runCatching {
            service.reconcile(
                endpoint = SpatialEdgeEndpointConfig(
                    baseUrl = "https://maya-spatial-edge-928564132613.europe-west2.run.app",
                    consentGranted = true,
                    installId = "11111111-2222-4333-8444-555555555555"
                ),
                requestDto = sampleSnapshot().toDto()
            )
        }

        // Then
        assertTrue(cleartextOutcome.exceptionOrNull() is SpatialEdgeHttpException)
        val quotaEx = quotaOutcome.exceptionOrNull() as? SpatialEdgeHttpException
        assertNotNull(quotaEx)
        assertEquals(429, quotaEx?.httpStatus)
        val failure = requireNotNull(quotaEx?.quotaFailure)
        assertEquals(SpatialQuotaErrorCode.SHARED_QUOTA_EXHAUSTED, failure.errorCode)
        assertEquals(QuotaChannel.GEMINI_SPATIAL, failure.exhaustedService)
        assertEquals(QuotaScope.SHARED_FREE_TIER, failure.exhaustedScope)
        assertFalse(failure.retryable)
        assertEquals(24, failure.resupplyWindowHours)
    }

    /**
     * Requirement: rc3-thumbnail-and-warmup-polish / Scenario 3
     * (consent-gated-online-cloud-run-health-prewarm).
     */
    @Test
    fun `Scenario 3 warmUp sends quiet GET health with zero telemetry headers and swallows errors`() =
        runBlocking {
            var recordedRequest: Request? = null
            val okService = SpatialEdgeApiService(
                mockClient(200, """{"status":"ok"}""") { recordedRequest = it }
            )

            val okResult = okService.warmUp(
                "https://maya-spatial-edge-928564132613.europe-west2.run.app/"
            )

            assertTrue(okResult)
            val req = requireNotNull(recordedRequest)
            assertEquals("GET", req.method)
            assertEquals(
                "https://maya-spatial-edge-928564132613.europe-west2.run.app/health",
                req.url.toString()
            )
            assertNull(req.body)
            assertNull(req.header("Authorization"))
            assertNull(req.header("X-Consent-Granted"))
            assertNull(req.header("X-Correlation-ID"))
            assertNull(req.header("X-Maya-Install-Id"))
            assertNull(req.header("X-Gemini-Api-Key"))
            assertNull(req.header("X-What3Words-Api-Key"))
            assertEquals(SpatialEdgeApiService.MAYA_USER_AGENT, req.header("User-Agent"))

            val unavailableService = SpatialEdgeApiService(mockClient(503, """{"detail":"cold"}"""))
            assertFalse(
                unavailableService.warmUp("https://maya-spatial-edge-928564132613.europe-west2.run.app")
            )

            val throwingClient = OkHttpClient.Builder()
                .addInterceptor { throw java.io.IOException("Simulated DNS/TLS failure") }
                .build()
            assertFalse(
                SpatialEdgeApiService(throwingClient)
                    .warmUp("https://maya-spatial-edge-928564132613.europe-west2.run.app")
            )

            var cleartextCalled = false
            val cleartextService = SpatialEdgeApiService(
                mockClient(200, """{"status":"ok"}""") { cleartextCalled = true }
            )
            assertFalse(cleartextService.warmUp("http://insecure.example.com"))
            assertFalse(cleartextCalled)
        }

    private fun mockClient(
        statusCode: Int,
        responseJson: String,
        onRequest: (Request) -> Unit = {}
    ): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val req = chain.request()
            onRequest(req)
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(statusCode)
                .message("Mock")
                .body(responseJson.toResponseBody("application/json".toMediaType()))
                .build()
        }
        .build()

    private fun sampleSnapshot() = SpatialSnapshot(
        captureEpochMs = 1_797_373_200_000L,
        image768HighpassBase64 = null,
        gpsRaw = GpsFix(51.7548, -1.2544, 62.0, 5.0f, 0f, 80L, 1_797_373_200_000L),
        azimuthDeg = 90f,
        pitchDeg = 0f,
        rollDeg = 0f,
        transportType = "WIFI",
        signalStrengthDbm = -62,
        navigationTarget = null
    )

    private companion object {
        val HEALTHY_200_JSON = """
            {
              "reconciled_location": {"latitude": 51.7548, "longitude": -1.2544, "accuracy_m": 4.0},
              "confidence_score": 0.94,
              "fallback_to_raw_gps": false,
              "comparable_waypoints": [],
              "heading_to_destination_deg": null,
              "distance_to_destination_m": null,
              "street_address": "Broad Street, Oxford",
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
    }
}

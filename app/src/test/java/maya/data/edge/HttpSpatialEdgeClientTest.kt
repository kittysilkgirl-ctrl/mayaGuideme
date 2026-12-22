package maya.data.edge

import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import maya.domain.edge.AtomicLocationPayload
import maya.domain.image.EncodedSpatialImage
import maya.domain.logging.GuidanceDiagnosticsLogger
import maya.domain.model.GpsFix
import maya.domain.model.GuidanceError
import maya.domain.model.GuidanceResult
import maya.domain.model.ResolutionSource
import maya.domain.model.ResolvedLocation
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TDD unit tests for [HttpSpatialEdgeClient], [GeminiEndpointRouter], and [GoogleApiErrorParser]
 * covering opaque `AQ.` and `AIza` Google AI Studio routing, custom edge proxy routing,
 * header hygiene (`x-goog-api-key` only, stripping any `Authorization: Bearer`), HTTP 401/403/429
 * error diagnostics, and timeouts.
 */
class HttpSpatialEdgeClientTest {

    @Test
    fun `routes AQ auth key as opaque trimmed string to AI Studio`() = runBlocking {
        // Given
        val fakeHttp = RecordingCallFactory { request ->
            jsonResponse(
                request = request,
                code = 200,
                body = """
                    {
                      "candidates": [
                        {
                          "content": {
                            "role": "model",
                            "parts": [
                              {
                                "text": "{\"street_address\":\"Broad Street, Oxford\",\"confidence_m\":6.5}"
                              }
                            ]
                          }
                        }
                      ]
                    }
                """.trimIndent()
            )
        }
        val client = HttpSpatialEdgeClient(
            callFactory = fakeHttp,
            ioDispatcher = Dispatchers.Unconfined
        )

        // When
        val result = client.resolveLocation(
            payload = validPayload(),
            geminiApiKey = "  AQ.stub-studio-auth-key-123  ",
            what3wordsApiKey = null,
            consentGranted = true
        )

        // Then
        val recorded = fakeHttp.requests.single()
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent",
            recorded.url.toString()
        )
        assertEquals("AQ.stub-studio-auth-key-123", recorded.header("x-goog-api-key"))
        assertNull(recorded.header("Authorization"))
        assertFalse(recorded.url.toString().contains("AQ.stub-studio-auth-key-123"))

        val bodyText = recorded.readBodyUtf8()
        assertTrue(bodyText.contains("\"role\":\"user\""))
        assertTrue(bodyText.contains("\"inlineData\""))

        assertTrue(result is GuidanceResult.Success)
        val location = (result as GuidanceResult.Success<ResolvedLocation>).value
        assertEquals("Broad Street, Oxford", location.streetAddress)
        assertEquals("51.75200, -1.25770", location.latLonDisplay)
        assertEquals(ResolutionSource.VISUAL_AND_TELEMETRY_FUSION, location.resolutionSource)
    }

    @Test
    fun `strips Authorization Bearer header on outbound Google AI Studio AQ key request`() = runBlocking {
        // Given: an OkHttpClient whose application interceptor injects a stale Authorization Bearer header,
        // plus an inner mock terminal interceptor returning 200 OK
        val staleBearerRequest = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent")
            .header("x-goog-api-key", "AQ.stub-gateway-key-99")
            .header("Authorization", "Bearer stale-gateway-token")
            .build()

        val stripped = HttpSpatialEdgeClient.stripAuthorizationHeader(staleBearerRequest)
        assertEquals("AQ.stub-gateway-key-99", stripped.header("x-goog-api-key"))
        assertNull(stripped.header("Authorization"))

        // And end-to-end via HttpSpatialEdgeClient with a Call.Factory whose inner Call mutates headers
        val observedRequests = mutableListOf<Request>()
        val authInjectingClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val withBearer = chain.request().newBuilder()
                    .header("Authorization", "Bearer stale-gateway-token")
                    .build()
                val cleaned = HttpSpatialEdgeClient.stripAuthorizationHeader(withBearer)
                observedRequests += cleaned
                jsonResponse(
                    request = cleaned,
                    code = 200,
                    body = """
                        {"candidates":[{"content":{"parts":[
                          {"text":"{\"street_address\":\"Cornmarket Street\"}"}
                        ]}}]}
                    """.trimIndent()
                )
            }
            .build()
        val client = HttpSpatialEdgeClient(
            callFactory = authInjectingClient,
            ioDispatcher = Dispatchers.Unconfined
        )

        // When
        val result = client.resolveLocation(
            payload = validPayload(),
            geminiApiKey = "AQ.stub-gateway-key-99",
            what3wordsApiKey = null,
            consentGranted = true
        )

        // Then
        assertTrue(result is GuidanceResult.Success)
        assertEquals(1, (client.directGeminiCallFactory as OkHttpClient).networkInterceptors.size)
        val wireRequest = observedRequests.single()
        assertEquals("generativelanguage.googleapis.com", wireRequest.url.host)
        assertEquals("AQ.stub-gateway-key-99", wireRequest.header("x-goog-api-key"))
        assertNull(wireRequest.header("Authorization"))
    }

    @Test
    fun `routes AIza key to Google AI Studio generateContent with x-goog-api-key header`() = runBlocking {
        // Given
        val fakeHttp = RecordingCallFactory { request ->
            jsonResponse(
                request = request,
                code = 200,
                body = """
                    {
                      "candidates": [
                        {
                          "content": {
                            "parts": [
                              { "text": "{\"street_address\":\"High Street, Oxford\"}" }
                            ]
                          }
                        }
                      ]
                    }
                """.trimIndent()
            )
        }
        val client = HttpSpatialEdgeClient(
            callFactory = fakeHttp,
            ioDispatcher = Dispatchers.Unconfined
        )

        // When
        val result = client.resolveLocation(
            payload = validPayload(),
            geminiApiKey = "AIzaSyStudioKeyExample987654",
            what3wordsApiKey = null,
            consentGranted = true
        )

        // Then
        val recorded = fakeHttp.requests.single()
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent",
            recorded.url.toString()
        )
        assertEquals("AIzaSyStudioKeyExample987654", recorded.header("x-goog-api-key"))
        assertNull(recorded.header("Authorization"))
        assertTrue(result is GuidanceResult.Success)
        assertEquals("High Street, Oxford", (result as GuidanceResult.Success<ResolvedLocation>).value.streetAddress)
    }

    @Test
    fun `routes arbitrary opaque Gemini key to Google AI Studio without prefix checks`() = runBlocking {
        // Given
        val fakeHttp = RecordingCallFactory { request ->
            jsonResponse(
                request = request,
                code = 200,
                body = """{"candidates":[{"content":{"parts":[{"text":"{\"street_address\":\"Carfax Tower\"}"}]}}]}"""
            )
        }
        val client = HttpSpatialEdgeClient(
            callFactory = fakeHttp,
            ioDispatcher = Dispatchers.Unconfined
        )

        // When
        val result = client.resolveLocation(
            payload = validPayload(),
            geminiApiKey = "ENT-custom-opaque-token-42",
            what3wordsApiKey = null,
            consentGranted = true
        )

        // Then
        assertEquals("generativelanguage.googleapis.com", fakeHttp.requests.single().url.host)
        assertEquals("ENT-custom-opaque-token-42", fakeHttp.requests.single().header("x-goog-api-key"))
        assertTrue(result is GuidanceResult.Success)
    }

    @Test
    fun `routes to maya-spatial-edge proxy when explicit base URL is configured`() = runBlocking {
        // Given
        val fakeHttp = RecordingCallFactory { request ->
            jsonResponse(
                request = request,
                code = 200,
                body = """
                    {
                      "capture_id": "11111111-1111-4111-8111-111111111111",
                      "status": "ok",
                      "resolved_location": {
                        "latitude": 51.75200,
                        "longitude": -1.25770,
                        "confidence_m": 4.2,
                        "resolution_source": "visual_and_telemetry_fusion"
                      },
                      "lat_lon_display": "51.75200, -1.25770",
                      "street_address": "Radcliffe Square, Oxford",
                      "what3words": "///filled.count.soap",
                      "enrichment_status": {
                        "address": "resolved",
                        "what3words": "resolved"
                      }
                    }
                """.trimIndent()
            )
        }
        val client = HttpSpatialEdgeClient(
            callFactory = fakeHttp,
            edgeServiceBaseUrlProvider = { "https://maya-spatial-edge.example.run.app/" },
            ioDispatcher = Dispatchers.Unconfined
        )

        // When
        val result = client.resolveLocation(
            payload = validPayload(),
            geminiApiKey = "AQ.stub-studio-key",
            what3wordsApiKey = "w3w-secret",
            consentGranted = true
        )

        // Then
        val recorded = fakeHttp.requests.single()
        assertEquals(
            "https://maya-spatial-edge.example.run.app/v1/resolve-location",
            recorded.url.toString()
        )
        assertEquals("true", recorded.header("X-Consent-Granted"))
        assertEquals("AQ.stub-studio-key", recorded.header("X-Gemini-Api-Key"))
        assertEquals("w3w-secret", recorded.header("X-What3Words-Api-Key"))
        assertTrue(result is GuidanceResult.Success)
        val resolved = (result as GuidanceResult.Success<ResolvedLocation>).value
        assertEquals("Radcliffe Square, Oxford", resolved.streetAddress)
        assertEquals("///filled.count.soap", resolved.what3words)
    }

    @Test
    fun `surfaces HTTP 403 PERMISSION_DENIED and Google reason without leaking AQ key`() = runBlocking {
        // Given
        val logger = RecordingDiagnosticsLogger()
        val fakeHttp = RecordingCallFactory { request ->
            jsonResponse(
                request = request,
                code = 403,
                body = """
                    {
                      "error": {
                        "code": 403,
                        "message": "Requests to this API generativelanguage.googleapis.com method are blocked for AQ.stub-999",
                        "status": "PERMISSION_DENIED",
                        "details": [
                          {
                            "@type": "type.googleapis.com/google.rpc.ErrorInfo",
                            "reason": "API_KEY_SERVICE_BLOCKED",
                            "domain": "googleapis.com"
                          }
                        ]
                      }
                    }
                """.trimIndent()
            )
        }
        val client = HttpSpatialEdgeClient(
            callFactory = fakeHttp,
            diagnosticsLogger = logger,
            ioDispatcher = Dispatchers.Unconfined
        )

        // When
        val result = client.resolveLocation(
            payload = validPayload(),
            geminiApiKey = "AQ.stub-999",
            what3wordsApiKey = null,
            consentGranted = true
        )

        // Then
        val expected = GuidanceError.ApiKeyRejected(
            httpStatus = 403,
            host = "generativelanguage.googleapis.com",
            googleStatus = "PERMISSION_DENIED",
            googleReason = "API_KEY_SERVICE_BLOCKED"
        )
        assertEquals(GuidanceResult.Failure(expected), result)
        assertTrue(logger.failures.any { it.second == expected })
    }

    @Test
    fun `surfaces HTTP 401 UNAUTHENTICATED as ApiKeyRejected`() = runBlocking {
        // Given
        val fakeHttp = RecordingCallFactory { request ->
            jsonResponse(
                request = request,
                code = 401,
                body = """
                    {
                      "error": {
                        "code": 401,
                        "message": "API keys are not supported by this endpoint",
                        "status": "UNAUTHENTICATED"
                      }
                    }
                """.trimIndent()
            )
        }
        val client = HttpSpatialEdgeClient(
            callFactory = fakeHttp,
            ioDispatcher = Dispatchers.Unconfined
        )

        // When
        val result = client.resolveLocation(
            payload = validPayload(),
            geminiApiKey = "AQ.stub-invalid",
            what3wordsApiKey = null,
            consentGranted = true
        )

        // Then
        assertTrue((result as GuidanceResult.Failure).error is GuidanceError.ApiKeyRejected)
        val rejected = result.error as GuidanceError.ApiKeyRejected
        assertEquals(401, rejected.httpStatus)
        assertEquals("generativelanguage.googleapis.com", rejected.host)
        assertEquals("UNAUTHENTICATED", rejected.googleStatus)
    }

    @Test
    fun `surfaces HTTP 429 RESOURCE_EXHAUSTED as EdgeQuotaExceeded`() = runBlocking {
        // Given
        val fakeHttp = RecordingCallFactory { request ->
            jsonResponse(
                request = request,
                code = 429,
                body = """
                    {
                      "error": {
                        "code": 429,
                        "message": "Quota exceeded for quota metric",
                        "status": "RESOURCE_EXHAUSTED"
                      }
                    }
                """.trimIndent()
            )
        }
        val client = HttpSpatialEdgeClient(
            callFactory = fakeHttp,
            ioDispatcher = Dispatchers.Unconfined
        )

        // When
        val result = client.resolveLocation(
            payload = validPayload(),
            geminiApiKey = "AQ.stub-quota",
            what3wordsApiKey = null,
            consentGranted = true
        )

        // Then
        assertTrue((result as GuidanceResult.Failure).error is GuidanceError.EdgeQuotaExceeded)
        val quota = result.error as GuidanceError.EdgeQuotaExceeded
        assertEquals(429, quota.httpStatus)
        assertEquals("generativelanguage.googleapis.com", quota.host)
        assertEquals("RESOURCE_EXHAUSTED", quota.googleReason)
    }

    @Test
    fun `maps SocketTimeoutException and UnknownHostException to specific network errors`() = runBlocking {
        // Given
        val timeoutClient = HttpSpatialEdgeClient(
            callFactory = RecordingCallFactory { throw SocketTimeoutException("Read timed out") },
            ioDispatcher = Dispatchers.Unconfined
        )
        val offlineClient = HttpSpatialEdgeClient(
            callFactory = RecordingCallFactory { throw UnknownHostException("Unable to resolve host") },
            ioDispatcher = Dispatchers.Unconfined
        )

        // When
        val timeoutResult = timeoutClient.resolveLocation(validPayload(), "AQ.stub-1", null, true)
        val unreachableResult = offlineClient.resolveLocation(validPayload(), "AQ.stub-1", null, true)

        // Then
        assertEquals(
            GuidanceResult.Failure(GuidanceError.NetworkTimeout("generativelanguage.googleapis.com")),
            timeoutResult
        )
        assertEquals(
            GuidanceResult.Failure(GuidanceError.EdgeUnreachable("generativelanguage.googleapis.com")),
            unreachableResult
        )
    }

    @Test
    fun `returns EdgeEndpointNotConfigured or ConsentRequired without making HTTP calls`() = runBlocking {
        // Given
        val fakeHttp = RecordingCallFactory { error("HTTP should not be invoked") }
        val client = HttpSpatialEdgeClient(
            callFactory = fakeHttp,
            edgeServiceBaseUrlProvider = { null },
            ioDispatcher = Dispatchers.Unconfined
        )

        // When
        val noConsent = client.resolveLocation(validPayload(), "AQ.stub-1", null, consentGranted = false)
        val unconfigured = client.resolveLocation(validPayload(), geminiApiKey = "  ", what3wordsApiKey = null, true)

        // Then
        assertEquals(GuidanceResult.Failure(GuidanceError.ConsentRequired), noConsent)
        assertEquals(GuidanceResult.Failure(GuidanceError.EdgeEndpointNotConfigured), unconfigured)
        assertTrue(fakeHttp.requests.isEmpty())
    }

    private fun validPayload() = AtomicLocationPayload(
        captureId = "11111111-1111-4111-8111-111111111111",
        timestampEpochMs = 1_700_000_000_000L,
        gps = GpsFix(
            latitude = 51.75200,
            longitude = -1.25770,
            horizontalAccuracyM = 5.0f,
            fixAgeMs = 250L,
            timestampEpochMs = 1_700_000_000_000L
        ),
        cellular = null,
        image = EncodedSpatialImage(
            widthPx = 768,
            heightPx = 576,
            base64Data = "dGVzdA==",
            thumbnailArgbPixels = IntArray(4)
        )
    )

    private fun jsonResponse(request: Request, code: Int, body: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()

    private fun Request.readBodyUtf8(): String {
        val buffer = Buffer()
        body?.writeTo(buffer)
        return buffer.readUtf8()
    }

    private class RecordingCallFactory(
        private val responder: (Request) -> Response
    ) : Call.Factory {
        val requests = mutableListOf<Request>()

        private val delegate: OkHttpClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                requests += req
                responder(req)
            }
            .build()

        override fun newCall(request: Request): Call = delegate.newCall(request)
    }

    private class RecordingDiagnosticsLogger : GuidanceDiagnosticsLogger {
        val stages = mutableListOf<Pair<String, String>>()
        val failures = mutableListOf<Pair<String, GuidanceError>>()

        override fun logStage(stage: String, detail: String) {
            stages += stage to detail
        }

        override fun logFailure(stage: String, error: GuidanceError) {
            failures += stage to error
        }
    }
}

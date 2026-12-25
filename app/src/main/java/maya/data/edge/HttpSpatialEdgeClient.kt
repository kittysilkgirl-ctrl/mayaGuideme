package maya.data.edge

import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.time.Instant
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import maya.data.json.JsonVal
import maya.data.json.MinimalJson
import maya.data.json.asArr
import maya.data.json.asDouble
import maya.data.json.asString
import maya.data.json.get
import maya.data.location.HttpWhat3WordsResolver
import maya.data.network.HttpClientFactory
import maya.data.network.HttpClientTimeouts
import maya.domain.edge.AtomicLocationPayload
import maya.domain.edge.SpatialEdgeClient
import maya.domain.image.EncodedSpatialImage
import maya.domain.image.SPATIAL_MAX_EDGE_PX
import maya.domain.image.SPATIAL_PREPROCESSING_TAG
import maya.domain.location.What3WordsResolver
import maya.domain.logging.GuidanceDiagnosticsLogger
import maya.domain.logging.NoOpGuidanceDiagnosticsLogger
import maya.domain.model.CellTowerSample
import maya.domain.model.CellularTelemetry
import maya.domain.model.GuidanceError
import maya.domain.model.GuidanceResult
import maya.domain.model.ResolutionSource
import maya.domain.model.ResolvedLocation
import maya.domain.model.TelemetryValidators
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Production OkHttp [SpatialEdgeClient] supporting:
 * - Google AI Studio opaque personal Gemini API keys including `AQ.` and `AIza` keys
 *   (`generativelanguage.googleapis.com` via `x-goog-api-key` only)
 * - Explicit `maya-spatial-edge` proxy URLs (`/v1/resolve-location`)
 * - Best-effort `what3words` enrichment when a what3words key is configured
 *
 * Strips any `Authorization` header on direct Google AI Studio requests, never places API keys
 * in query strings, and logs sanitized HTTP diagnostics without secrets or coordinates.
 */
class HttpSpatialEdgeClient(
    private val callFactory: Call.Factory = defaultOkHttpClient(),
    private val edgeServiceBaseUrlProvider: () -> String? = { null },
    private val diagnosticsLogger: GuidanceDiagnosticsLogger = NoOpGuidanceDiagnosticsLogger,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val what3WordsResolver: What3WordsResolver = HttpWhat3WordsResolver(
        callFactory = callFactory,
        diagnosticsLogger = diagnosticsLogger,
        ioDispatcher = ioDispatcher
    )
) : SpatialEdgeClient {

    internal val directGeminiCallFactory: Call.Factory =
        (callFactory as? OkHttpClient)?.newBuilder()
            ?.addNetworkInterceptor { chain ->
                chain.proceed(stripAuthorizationHeader(chain.request()))
            }
            ?.build()
            ?: Call.Factory { request -> callFactory.newCall(stripAuthorizationHeader(request)) }

    /**
     * Validates consent and atomic GPS+768px image preconditions, routes to the configured
     * AI Studio / Edge endpoint, and returns a verified [ResolvedLocation] or a specific
     * [GuidanceError].
     *
     * Verified by:
     * - HttpSpatialEdgeClientTest.`routes AQ auth key as opaque trimmed string to AI Studio`
     * - HttpSpatialEdgeClientTest.`strips Authorization Bearer header on outbound Google AI Studio AQ key request`
     * - HttpSpatialEdgeClientTest.`routes AIza key to Google AI Studio generateContent with x-goog-api-key header`
     * - HttpSpatialEdgeClientTest.`routes arbitrary opaque Gemini key to Google AI Studio without prefix checks`
     * - HttpSpatialEdgeClientTest.`routes to maya-spatial-edge proxy when explicit base URL is configured`
     * - HttpSpatialEdgeClientTest.`surfaces HTTP 403 PERMISSION_DENIED and Google reason without leaking AQ key`
     * - HttpSpatialEdgeClientTest.`surfaces HTTP 401 UNAUTHENTICATED as ApiKeyRejected`
     * - HttpSpatialEdgeClientTest.`surfaces HTTP 429 RESOURCE_EXHAUSTED as EdgeQuotaExceeded`
     * - HttpSpatialEdgeClientTest.`maps SocketTimeoutException and UnknownHostException to specific network errors`
     * - HttpSpatialEdgeClientTest.`returns EdgeEndpointNotConfigured or ConsentRequired without making HTTP calls`
     */
    override suspend fun resolveLocation(
        payload: AtomicLocationPayload,
        geminiApiKey: String?,
        what3wordsApiKey: String?,
        consentGranted: Boolean
    ): GuidanceResult<ResolvedLocation> {
        val preconditionError = validatePreconditions(payload, consentGranted)
        if (preconditionError != null) {
            diagnosticsLogger.logFailure("edge_precondition", preconditionError)
            return GuidanceResult.Failure(preconditionError)
        }

        return when (val target = GeminiEndpointRouter.route(edgeServiceBaseUrlProvider(), geminiApiKey)) {
            EndpointTarget.Unconfigured -> {
                diagnosticsLogger.logFailure("edge_routing", GuidanceError.EdgeEndpointNotConfigured)
                GuidanceResult.Failure(GuidanceError.EdgeEndpointNotConfigured)
            }
            is EndpointTarget.SpatialEdgeProxy -> withContext(ioDispatcher) {
                executeEdgeProxyCall(target, payload, geminiApiKey, what3wordsApiKey)
            }
            is EndpointTarget.GoogleAiStudio -> withContext(ioDispatcher) {
                executeDirectGeminiCall(target.url, target.host, target.apiKey, payload, what3wordsApiKey)
            }
        }
    }

    private fun validatePreconditions(
        payload: AtomicLocationPayload,
        consentGranted: Boolean
    ): GuidanceError? {
        val gpsResult = TelemetryValidators.validateGpsFix(payload.gps)
        val image = payload.image
        val validDims = image.widthPx in 1..SPATIAL_MAX_EDGE_PX &&
            image.heightPx in 1..SPATIAL_MAX_EDGE_PX
        return when {
            !consentGranted -> GuidanceError.ConsentRequired
            gpsResult is GuidanceResult.Failure -> gpsResult.error
            image.base64Data.isBlank() -> GuidanceError.ImageProcessingFailed("Encoded image payload is blank")
            !validDims -> GuidanceError.ImageProcessingFailed("Image dimensions exceed 768px contract")
            image.preprocessing != SPATIAL_PREPROCESSING_TAG ->
                GuidanceError.ImageProcessingFailed("Unexpected image preprocessing tag")
            else -> null
        }
    }

    private suspend fun executeDirectGeminiCall(
        url: String,
        host: String,
        apiKey: String,
        payload: AtomicLocationPayload,
        what3wordsApiKey: String?
    ): GuidanceResult<ResolvedLocation> {
        diagnosticsLogger.logStage("edge_http_dispatch", "target=$host")
        val request = Request.Builder()
            .url(url)
            .removeHeader(HEADER_AUTHORIZATION)
            .header(HEADER_GOOG_API_KEY, apiKey)
            .post(buildGeminiRequestBody(payload).toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val parsed = executeHttpRequest(request, host, directGeminiCallFactory) { bodyText ->
            parseDirectGeminiSuccess(bodyText, payload)
        }
        return if (parsed is GuidanceResult.Success && !what3wordsApiKey.isNullOrBlank()) {
            val threeWords = what3WordsResolver.resolveThreeWords(
                latitude = parsed.value.latitude,
                longitude = parsed.value.longitude,
                apiKey = what3wordsApiKey
            )
            GuidanceResult.Success(parsed.value.copy(what3words = threeWords))
        } else {
            parsed
        }
    }

    private fun executeEdgeProxyCall(
        target: EndpointTarget.SpatialEdgeProxy,
        payload: AtomicLocationPayload,
        geminiApiKey: String?,
        what3wordsApiKey: String?
    ): GuidanceResult<ResolvedLocation> {
        diagnosticsLogger.logStage("edge_http_dispatch", "target=${target.host}")
        val builder = Request.Builder()
            .url(target.url)
            .header("X-Correlation-ID", payload.captureId)
            .header("X-Consent-Granted", "true")
            .post(buildEdgeProxyRequestBody(payload).toRequestBody(JSON_MEDIA_TYPE))

        geminiApiKey?.trim()?.takeIf { it.isNotEmpty() }?.let {
            builder.header("X-Gemini-Api-Key", it)
        }
        what3wordsApiKey?.trim()?.takeIf { it.isNotEmpty() }?.let {
            builder.header("X-What3Words-Api-Key", it)
        }

        return executeHttpRequest(builder.build(), target.host, callFactory) { bodyText ->
            parseEdgeProxySuccess(bodyText, target.host, payload)
        }
    }

    private fun executeHttpRequest(
        request: Request,
        host: String,
        activeCallFactory: Call.Factory,
        onSuccessBody: (String) -> GuidanceResult<ResolvedLocation>
    ): GuidanceResult<ResolvedLocation> {
        val outcome = try {
            activeCallFactory.newCall(request).execute().use { response ->
                val rawBody = response.body.string()
                if (response.isSuccessful) {
                    onSuccessBody(rawBody)
                } else {
                    GuidanceResult.Failure(
                        GoogleApiErrorParser.parseHttpError(response.code, host, rawBody)
                    )
                }
            }
        } catch (_: SocketTimeoutException) {
            GuidanceResult.Failure(GuidanceError.NetworkTimeout(host))
        } catch (_: InterruptedIOException) {
            GuidanceResult.Failure(GuidanceError.NetworkTimeout(host))
        } catch (_: IOException) {
            GuidanceResult.Failure(GuidanceError.EdgeUnreachable(host))
        }

        if (outcome is GuidanceResult.Failure) {
            diagnosticsLogger.logFailure("edge_http_response", outcome.error)
        } else {
            diagnosticsLogger.logStage("edge_http_response", "status=ok host=$host")
        }
        return outcome
    }

    private fun parseDirectGeminiSuccess(
        bodyText: String,
        payload: AtomicLocationPayload
    ): GuidanceResult<ResolvedLocation> {
        val root = MinimalJson.parse(bodyText)
        val candidateText = root["candidates"]
            .asArr()
            ?.firstOrNull()
            ?.get("content")
            ?.get("parts")
            .asArr()
            ?.firstNotNullOfOrNull { it["text"].asString() }

        val extractedJson = candidateText
            ?.trim()
            ?.removePrefix("```json")
            ?.removePrefix("```")
            ?.removeSuffix("```")
            ?.trim()
            ?.let(MinimalJson::parse)

        val streetAddress = (
            extractedJson["street_address"].asString()
                ?: extractedJson["streetAddress"].asString()
                ?: extractedJson["matched_landmark_hint"].asString()
            )?.trim()?.takeIf { it.isNotEmpty() }

        val confidenceM = extractedJson["confidence_m"].asDouble()
            ?.takeIf { it >= 0.0 }
            ?: payload.gps.horizontalAccuracyM.toDouble()

        val gps = payload.gps
        return GuidanceResult.Success(
            ResolvedLocation(
                latitude = gps.latitude,
                longitude = gps.longitude,
                confidenceMeters = confidenceM,
                latLonDisplay = TelemetryValidators.formatLatLon(gps.latitude, gps.longitude),
                streetAddress = streetAddress,
                what3words = null,
                resolutionSource = ResolutionSource.VISUAL_AND_TELEMETRY_FUSION
            )
        )
    }

    private fun parseEdgeProxySuccess(
        bodyText: String,
        host: String,
        payload: AtomicLocationPayload
    ): GuidanceResult<ResolvedLocation> {
        val root = MinimalJson.parse(bodyText)
        val locObj = root["resolved_location"]
        val lat = locObj["latitude"].asDouble()
        val lon = locObj["longitude"].asDouble()

        return if (lat == null || lon == null || !TelemetryValidators.areValidCoordinates(lat, lon)) {
            GuidanceResult.Failure(
                GuidanceError.EdgeResolutionFailed(
                    code = "MALFORMED_EDGE_RESPONSE",
                    retryable = true,
                    httpStatus = HTTP_OK,
                    host = host
                )
            )
        } else {
            val source = when (locObj["resolution_source"].asString()) {
                "visual_and_telemetry_fusion" -> ResolutionSource.VISUAL_AND_TELEMETRY_FUSION
                "telemetry_refined" -> ResolutionSource.TELEMETRY_REFINED
                else -> ResolutionSource.GPS_ANCHORED
            }
            GuidanceResult.Success(
                ResolvedLocation(
                    latitude = lat,
                    longitude = lon,
                    confidenceMeters = locObj["confidence_m"].asDouble()
                        ?: payload.gps.horizontalAccuracyM.toDouble(),
                    latLonDisplay = root["lat_lon_display"].asString()
                        ?.takeIf { it.isNotBlank() }
                        ?: TelemetryValidators.formatLatLon(lat, lon),
                    streetAddress = root["street_address"].asString()?.trim()?.takeIf { it.isNotEmpty() },
                    what3words = root["what3words"].asString()?.trim()?.takeIf { it.isNotEmpty() },
                    resolutionSource = source
                )
            )
        }
    }

    companion object {
        private const val HEADER_AUTHORIZATION = "Authorization"
        private const val HEADER_GOOG_API_KEY = "x-goog-api-key"
        private const val CLIENT_TIMEOUT_SECONDS = 15L
        private const val HTTP_OK = 200
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        internal fun stripAuthorizationHeader(request: Request): Request =
            if (request.header(HEADER_AUTHORIZATION) == null) {
                request
            } else {
                request.newBuilder()
                    .removeHeader(HEADER_AUTHORIZATION)
                    .build()
            }

        private fun defaultOkHttpClient(
            baseClient: OkHttpClient = HttpClientFactory.sharedBaseClient
        ): OkHttpClient = HttpClientFactory.derive(
            timeouts = HttpClientTimeouts(
                connectSeconds = CLIENT_TIMEOUT_SECONDS,
                readSeconds = CLIENT_TIMEOUT_SECONDS,
                writeSeconds = CLIENT_TIMEOUT_SECONDS
            ),
            baseClient = baseClient
        )
    }
}

private fun buildGeminiRequestBody(payload: AtomicLocationPayload): String {
    val gps = payload.gps
    val prompt = buildString {
        append("You are an assistive pedestrian spatial localization helper. ")
        append("Examine the grayscale street/building photo anchored at GPS ")
        append(TelemetryValidators.formatLatLon(gps.latitude, gps.longitude))
        append(" (accuracy ")
        append(gps.horizontalAccuracyM)
        append("m). ")
        append("Read any visible street signs, building names, or storefronts and return strict JSON: ")
        append("{\"street_address\": string|null, \"matched_landmark_hint\": string|null, \"confidence_m\": number}. ")
        append("Set street_address to null if no street or landmark text can be verified.")
    }
    val tree = JsonVal.Obj(
        mapOf(
            "contents" to JsonVal.Arr(
                listOf(
                    JsonVal.Obj(
                        mapOf(
                            "role" to JsonVal.Str("user"),
                            "parts" to JsonVal.Arr(
                                listOf(
                                    JsonVal.Obj(mapOf("text" to JsonVal.Str(prompt))),
                                    JsonVal.Obj(
                                        mapOf(
                                            "inlineData" to JsonVal.Obj(
                                                mapOf(
                                                    "mimeType" to JsonVal.Str(payload.image.mimeType),
                                                    "data" to JsonVal.Str(payload.image.base64Data)
                                                )
                                            )
                                        )
                                    )
                                )
                            )
                        )
                    )
                )
            ),
            "generationConfig" to JsonVal.Obj(
                mapOf(
                    "temperature" to JsonVal.Num("0.1"),
                    "responseMimeType" to JsonVal.Str("application/json")
                )
            )
        )
    )
    return MinimalJson.stringify(tree)
}

private fun buildEdgeProxyRequestBody(payload: AtomicLocationPayload): String {
    val gps = payload.gps
    val tree = JsonVal.Obj(
        mapOf(
            "capture_id" to JsonVal.Str(payload.captureId),
            "timestamp_utc" to JsonVal.Str(Instant.ofEpochMilli(payload.timestampEpochMs).toString()),
            "gps" to JsonVal.Obj(
                mapOf(
                    "latitude" to JsonVal.Num(gps.latitude.toString()),
                    "longitude" to JsonVal.Num(gps.longitude.toString()),
                    "altitude_m" to (gps.altitudeM?.let { JsonVal.Num(it.toString()) } ?: JsonVal.Null),
                    "horizontal_accuracy_m" to JsonVal.Num(gps.horizontalAccuracyM.toString()),
                    "bearing_deg" to (gps.bearingDeg?.let { JsonVal.Num(it.toString()) } ?: JsonVal.Null),
                    "fix_age_ms" to JsonVal.Num(gps.fixAgeMs.toString())
                )
            ),
            "cellular" to serializeCellular(payload.cellular),
            "image" to serializeImage(payload.image)
        )
    )
    return MinimalJson.stringify(tree)
}

private fun serializeCellular(cellular: CellularTelemetry?): JsonVal =
    if (cellular == null) {
        JsonVal.Null
    } else {
        JsonVal.Obj(
            mapOf(
                "operator_mcc" to (cellular.operatorMcc?.let(JsonVal::Str) ?: JsonVal.Null),
                "operator_mnc" to (cellular.operatorMnc?.let(JsonVal::Str) ?: JsonVal.Null),
                "serving_cell" to serializeTower(cellular.servingCell),
                "neighbor_cells" to JsonVal.Arr(cellular.neighborCells.map(::serializeTower))
            )
        )
    }

private fun serializeTower(tower: CellTowerSample): JsonVal = JsonVal.Obj(
    mapOf(
        "radio_type" to JsonVal.Str(tower.radioType.name),
        "mcc" to (tower.mcc?.let(JsonVal::Str) ?: JsonVal.Null),
        "mnc" to (tower.mnc?.let(JsonVal::Str) ?: JsonVal.Null),
        "area_code" to (tower.areaCode?.let { JsonVal.Num(it.toString()) } ?: JsonVal.Null),
        "cell_id" to JsonVal.Num(tower.cellId.toString()),
        "physical_cell_id" to (tower.physicalCellId?.let { JsonVal.Num(it.toString()) } ?: JsonVal.Null),
        "signal_dbm" to JsonVal.Num(tower.signalDbm.toString()),
        "timing_advance" to (tower.timingAdvance?.let { JsonVal.Num(it.toString()) } ?: JsonVal.Null)
    )
)

private fun serializeImage(image: EncodedSpatialImage): JsonVal = JsonVal.Obj(
    mapOf(
        "mime_type" to JsonVal.Str(image.mimeType),
        "width_px" to JsonVal.Num(image.widthPx.toString()),
        "height_px" to JsonVal.Num(image.heightPx.toString()),
        "preprocessing" to JsonVal.Str(image.preprocessing),
        "base64_data" to JsonVal.Str(image.base64Data)
    )
)

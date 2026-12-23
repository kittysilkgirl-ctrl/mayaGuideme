package maya.data.emergency

import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import maya.domain.emergency.EmergencyServicesRepository
import maya.domain.emergency.NearbyEmergencyServices
import maya.domain.logging.GuidanceDiagnosticsLogger
import maya.domain.logging.NoOpGuidanceDiagnosticsLogger
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * HTTPS OpenStreetMap Overpass [EmergencyServicesRepository] requiring zero API keys.
 *
 * Searches [INITIAL_RADIUS_METERS] (`15 km`) first and expands once to [EXPANDED_RADIUS_METERS]
 * (`40 km`) if either a Police Station or A&E hospital is not yet found.
 */
class OverpassEmergencyServicesRepository(
    private val callFactory: Call.Factory = defaultOkHttpClient(),
    private val endpoints: List<String> = DEFAULT_ENDPOINTS,
    private val diagnosticsLogger: GuidanceDiagnosticsLogger = NoOpGuidanceDiagnosticsLogger,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : EmergencyServicesRepository {

    internal var requestTimeoutMs: Long = REQUEST_TIMEOUT_MS

    override suspend fun findNearestServices(
        latitude: Double,
        longitude: Double
    ): Result<NearbyEmergencyServices> = withContext(ioDispatcher) {
        val initialResult = queryRadius(latitude, longitude, INITIAL_RADIUS_METERS)
        val initial = initialResult.getOrNull()
        val needsExpansion = initial != null &&
            (initial.policeStation == null || initial.accidentAndEmergency == null)

        if (needsExpansion) {
            queryRadius(latitude, longitude, EXPANDED_RADIUS_METERS)
                .recover { initial }
        } else {
            initialResult
        }
    }

    private suspend fun queryRadius(
        latitude: Double,
        longitude: Double,
        radiusMeters: Int
    ): Result<NearbyEmergencyServices> {
        val query = buildOverpassQuery(latitude, longitude, radiusMeters)
        var lastError: IOException? = null
        var parsedResult: NearbyEmergencyServices? = null

        for (endpoint in endpoints) {
            val bodyText = executePost(endpoint, query)
            if (bodyText != null) {
                parsedResult = OverpassEmergencyServicesParser.parse(
                    rawJson = bodyText,
                    originLat = latitude,
                    originLon = longitude,
                    searchRadiusMeters = radiusMeters
                )
                break
            } else {
                lastError = IOException("Emergency services directory temporarily unreachable.")
            }
        }

        return if (parsedResult != null) {
            Result.success(parsedResult)
        } else {
            Result.failure(lastError ?: IOException("No Overpass endpoint configured."))
        }
    }

    private suspend fun executePost(endpointUrl: String, overpassQuery: String): String? {
        val request = Request.Builder()
            .url(endpointUrl)
            .header(HEADER_USER_AGENT, USER_AGENT_VALUE)
            .post(FormBody.Builder().add(FORM_FIELD_DATA, overpassQuery).build())
            .build()

        return withTimeoutOrNull(requestTimeoutMs) {
            enqueueAndReadBody(callFactory.newCall(request))
        }
    }

    private suspend fun enqueueAndReadBody(call: Call): String? =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        diagnosticsLogger.logStage(
                            "overpass_emergency_failed",
                            "reason=${e::class.simpleName}"
                        )
                        if (continuation.isActive) {
                            continuation.resume(null)
                        }
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val body = readSuccessfulBody(response)
                        if (continuation.isActive) {
                            continuation.resume(body)
                        }
                    }
                }
            )
        }

    private fun readSuccessfulBody(response: Response): String? =
        try {
            response.use { res ->
                if (res.isSuccessful) {
                    res.body.string()
                } else {
                    diagnosticsLogger.logStage("overpass_emergency_http", "code=${res.code}")
                    null
                }
            }
        } catch (_: IOException) {
            null
        }

    internal companion object {
        const val INITIAL_RADIUS_METERS = 15_000
        const val EXPANDED_RADIUS_METERS = 40_000
        private const val REQUEST_TIMEOUT_MS = 12_000L
        private const val CONNECT_TIMEOUT_SECONDS = 5L
        private const val READ_TIMEOUT_SECONDS = 12L
        private const val OVERPASS_QUERY_TIMEOUT_SECONDS = 10
        private const val FORM_FIELD_DATA = "data"
        private const val HEADER_USER_AGENT = "User-Agent"
        private const val USER_AGENT_VALUE = "MayaGuideMe/0.1 (Android; OSM Emergency Lookup)"

        val DEFAULT_ENDPOINTS: List<String> = listOf(
            "https://overpass-api.de/api/interpreter",
            "https://overpass.kumi.systems/api/interpreter"
        )

        internal fun buildOverpassQuery(
            latitude: Double,
            longitude: Double,
            radiusMeters: Int
        ): String {
            val latStr = String.format(Locale.US, "%.6f", latitude)
            val lonStr = String.format(Locale.US, "%.6f", longitude)
            return "[out:json][timeout:$OVERPASS_QUERY_TIMEOUT_SECONDS];" +
                "(" +
                "nwr[\"amenity\"=\"police\"](around:$radiusMeters,$latStr,$lonStr);" +
                "nwr[\"amenity\"=\"hospital\"](around:$radiusMeters,$latStr,$lonStr);" +
                "nwr[\"emergency\"=\"emergency_ward_entrance\"](around:$radiusMeters,$latStr,$lonStr);" +
                ");out center tags;"
        }

        internal fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }
}

package maya.data.emergency

import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import maya.data.json.JsonVal
import maya.data.json.MinimalJson
import maya.data.json.asArr
import maya.data.json.asDouble
import maya.data.json.get
import maya.domain.emergency.EmergencyRoute
import maya.domain.emergency.EmergencyRouteRepository
import maya.domain.emergency.EmergencyServicePlace
import maya.domain.emergency.RouteCoordinate
import maya.domain.location.NetworkConnectivityProvider
import maya.domain.logging.GuidanceDiagnosticsLogger
import maya.domain.logging.NoOpGuidanceDiagnosticsLogger
import maya.domain.model.TelemetryValidators
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Zero-API-key HTTPS OSRM [EmergencyRouteRepository] computing a street-following GeoJSON route
 * to a selected Police Station or A&E hospital, with automatic offline direct-line fallback so
 * a clear route line always renders on the OSMDroid map.
 */
class OsrmEmergencyRouteRepository(
    private val networkConnectivityProvider: NetworkConnectivityProvider,
    private val callFactory: Call.Factory = defaultOkHttpClient(),
    private val baseUrl: String = DEFAULT_OSRM_BASE_URL,
    private val diagnosticsLogger: GuidanceDiagnosticsLogger = NoOpGuidanceDiagnosticsLogger,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : EmergencyRouteRepository {

    override suspend fun buildRoute(
        originLat: Double,
        originLon: Double,
        destination: EmergencyServicePlace
    ): EmergencyRoute {
        val fallback = EmergencyRoute.directFallback(originLat, originLon, destination)
        return if (!networkConnectivityProvider.isOnline()) {
            fallback
        } else {
            withContext(ioDispatcher) {
                fetchOsrmRoute(originLat, originLon, destination) ?: fallback
            }
        }
    }

    private suspend fun fetchOsrmRoute(
        originLat: Double,
        originLon: Double,
        destination: EmergencyServicePlace
    ): EmergencyRoute? {
        val url = buildRouteUrl(originLat, originLon, destination.latitude, destination.longitude)
        val request = Request.Builder()
            .url(url)
            .header(HEADER_USER_AGENT, OverpassEmergencyServicesDataSource.USER_AGENT_VALUE)
            .get()
            .build()

        val rawJson = withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
            enqueueAndRead(callFactory.newCall(request))
        } ?: return null

        return parseOsrmGeoJson(rawJson, destination)
    }

    private suspend fun enqueueAndRead(call: Call): String? =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        diagnosticsLogger.logStage("osrm_route_failed", "reason=${e::class.simpleName}")
                        if (continuation.isActive) continuation.resume(null)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val body = try {
                            response.use { res -> if (res.isSuccessful) res.body.string() else null }
                        } catch (_: IOException) {
                            null
                        }
                        if (continuation.isActive) continuation.resume(body)
                    }
                }
            )
        }

    internal fun buildRouteUrl(
        originLat: Double,
        originLon: Double,
        destLat: Double,
        destLon: Double
    ): String {
        val oLon = String.format(Locale.US, "%.6f", originLon)
        val oLat = String.format(Locale.US, "%.6f", originLat)
        val dLon = String.format(Locale.US, "%.6f", destLon)
        val dLat = String.format(Locale.US, "%.6f", destLat)
        return "${baseUrl.trimEnd('/')}/$oLon,$oLat;$dLon,$dLat?overview=full&geometries=geojson"
    }

    internal fun parseOsrmGeoJson(
        rawJson: String,
        destination: EmergencyServicePlace
    ): EmergencyRoute? {
        val root = try {
            MinimalJson.parse(rawJson) as? JsonVal.Obj
        } catch (_: IllegalArgumentException) {
            null
        }
        val firstRoute = root?.get("routes").asArr()?.firstOrNull() as? JsonVal.Obj
        val coordsArr = (firstRoute?.get("geometry") as? JsonVal.Obj)?.get("coordinates").asArr()
        val waypoints = coordsArr.orEmpty().mapNotNull(::parseGeoJsonPair)

        return if (waypoints.size >= 2) {
            val distance = firstRoute?.get("distance").asDouble()
                ?: destination.distanceMeters
            val duration = firstRoute?.get("duration").asDouble()?.roundToInt()
            EmergencyRoute(
                destination = destination,
                waypoints = waypoints,
                distanceMeters = distance,
                durationSeconds = duration,
                isOfflineDirectLine = false
            )
        } else {
            null
        }
    }

    private fun parseGeoJsonPair(node: JsonVal): RouteCoordinate? {
        val pair = node.asArr()
        val lon = pair?.getOrNull(0).asDouble()
        val lat = pair?.getOrNull(1).asDouble()
        return if (lat != null && lon != null && TelemetryValidators.areValidCoordinates(lat, lon)) {
            RouteCoordinate(latitude = lat, longitude = lon)
        } else {
            null
        }
    }

    companion object {
        const val DEFAULT_OSRM_BASE_URL = "https://router.project-osrm.org/route/v1/driving"
        private const val REQUEST_TIMEOUT_MS = 6_500L
        private const val CONNECT_TIMEOUT_SECONDS = 5L
        private const val READ_TIMEOUT_SECONDS = 6L
        private const val HEADER_USER_AGENT = "User-Agent"

        fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(READ_TIMEOUT_SECONDS + 1L, TimeUnit.SECONDS)
            .build()
    }
}

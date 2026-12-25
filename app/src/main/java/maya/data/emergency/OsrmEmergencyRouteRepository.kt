package maya.data.emergency

import java.io.IOException
import java.util.Locale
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
import maya.data.json.asString
import maya.data.json.get
import maya.domain.emergency.EmergencyRoute
import maya.domain.emergency.EmergencyRouteRepository
import maya.domain.emergency.EmergencyServicePlace
import maya.domain.emergency.EmergencyTravelMode
import maya.domain.emergency.RouteCoordinate
import maya.domain.location.NetworkConnectivityProvider
import maya.domain.logging.GuidanceDiagnosticsLogger
import maya.domain.logging.NoOpGuidanceDiagnosticsLogger
import maya.domain.model.TelemetryValidators
import maya.data.network.HttpClientFactory
import maya.data.network.HttpClientTimeouts
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * Zero-API-key HTTPS pedestrian & transit [EmergencyRouteRepository] (`DEC-015`):
 * 1. Tries Valhalla (`pedestrian` costing, or `multimodal` when Bus/Transit mode is selected).
 * 2. Falls back cleanly to OSRM pedestrian foot routing (`routed-foot/route/v1/foot`).
 * 3. Falls back to [EmergencyRoute.directFallback] with true geodesic distance and forward
 *    compass bearing (`bearingDegrees` + `cardinalDirection`) whenever offline or engines fail.
 */
class OsrmEmergencyRouteRepository(
    private val networkConnectivityProvider: NetworkConnectivityProvider,
    private val callFactory: Call.Factory = defaultOkHttpClient(),
    private val baseUrl: String = DEFAULT_OSRM_BASE_URL,
    private val valhallaUrl: String? = DEFAULT_VALHALLA_URL,
    private val diagnosticsLogger: GuidanceDiagnosticsLogger = NoOpGuidanceDiagnosticsLogger,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : EmergencyRouteRepository {

    override suspend fun buildRoute(
        originLat: Double,
        originLon: Double,
        destination: EmergencyServicePlace
    ): EmergencyRoute = buildRoute(
        originLat = originLat,
        originLon = originLon,
        destination = destination,
        travelMode = EmergencyTravelMode.PEDESTRIAN
    )

    override suspend fun buildRoute(
        originLat: Double,
        originLon: Double,
        destination: EmergencyServicePlace,
        travelMode: EmergencyTravelMode
    ): EmergencyRoute {
        val fallback = EmergencyRoute.directFallback(originLat, originLon, destination, travelMode)
        return if (!networkConnectivityProvider.isOnline()) {
            fallback
        } else {
            withContext(ioDispatcher) {
                fetchValhallaRoute(originLat, originLon, destination, travelMode)
                    ?: fetchOsrmRoute(originLat, originLon, destination, travelMode)
                    ?: fallback
            }
        }
    }

    private suspend fun fetchValhallaRoute(
        originLat: Double,
        originLon: Double,
        destination: EmergencyServicePlace,
        travelMode: EmergencyTravelMode
    ): EmergencyRoute? {
        val endpoint = valhallaUrl?.trim()?.takeIf { it.isNotEmpty() }
        val rawJson = endpoint?.let { url ->
            val payload = buildValhallaPayload(originLat, originLon, destination, travelMode)
            val request = Request.Builder()
                .url(url)
                .header(HEADER_USER_AGENT, OverpassEmergencyServicesDataSource.USER_AGENT_VALUE)
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
                enqueueAndRead(callFactory.newCall(request), "valhalla_route_failed")
            }
        }
        return rawJson?.let { parseValhallaRoute(it, destination, travelMode) }
    }

    private suspend fun fetchOsrmRoute(
        originLat: Double,
        originLon: Double,
        destination: EmergencyServicePlace,
        travelMode: EmergencyTravelMode
    ): EmergencyRoute? {
        val url = buildRouteUrl(originLat, originLon, destination.latitude, destination.longitude)
        val request = Request.Builder()
            .url(url)
            .header(HEADER_USER_AGENT, OverpassEmergencyServicesDataSource.USER_AGENT_VALUE)
            .get()
            .build()

        val rawJson = withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
            enqueueAndRead(callFactory.newCall(request), "osrm_route_failed")
        } ?: return null

        return parseOsrmGeoJson(rawJson, destination, travelMode)
    }

    private suspend fun enqueueAndRead(call: Call, failureStage: String): String? =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        diagnosticsLogger.logStage(failureStage, "reason=${e::class.simpleName}")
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

    internal fun buildValhallaPayload(
        originLat: Double,
        originLon: Double,
        destination: EmergencyServicePlace,
        travelMode: EmergencyTravelMode
    ): String {
        val costing = if (travelMode == EmergencyTravelMode.TRANSIT) "multimodal" else "pedestrian"
        val oLat = String.format(Locale.US, "%.6f", originLat)
        val oLon = String.format(Locale.US, "%.6f", originLon)
        val dLat = String.format(Locale.US, "%.6f", destination.latitude)
        val dLon = String.format(Locale.US, "%.6f", destination.longitude)
        return "{\"locations\":[{\"lat\":$oLat,\"lon\":$oLon},{\"lat\":$dLat,\"lon\":$dLon}]," +
            "\"costing\":\"$costing\",\"directions_options\":{\"units\":\"kilometers\"}}"
    }

    internal fun parseValhallaRoute(
        rawJson: String,
        destination: EmergencyServicePlace,
        travelMode: EmergencyTravelMode = EmergencyTravelMode.PEDESTRIAN
    ): EmergencyRoute? {
        val root = try {
            MinimalJson.parse(rawJson) as? JsonVal.Obj
        } catch (_: IllegalArgumentException) {
            null
        }
        val trip = root?.get("trip") as? JsonVal.Obj ?: return null
        val legs = trip["legs"].asArr().orEmpty()
        val waypoints = legs.flatMap { leg ->
            val shape = (leg as? JsonVal.Obj)?.get("shape").asString().orEmpty()
            ValhallaPolylineDecoder.decode(shape)
        }
        val summary = trip["summary"] as? JsonVal.Obj
        val distanceMeters = summary?.get("length").asDouble()?.let { it * METERS_PER_KM }
            ?: destination.distanceMeters
        val durationSeconds = summary?.get("time").asDouble()?.roundToInt()

        return if (waypoints.size >= 2) {
            EmergencyRoute(
                destination = destination,
                waypoints = waypoints,
                distanceMeters = distanceMeters,
                durationSeconds = durationSeconds,
                isOfflineDirectLine = false,
                travelMode = travelMode,
                routingProvider = PROVIDER_VALHALLA
            )
        } else {
            null
        }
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
        destination: EmergencyServicePlace,
        travelMode: EmergencyTravelMode = EmergencyTravelMode.PEDESTRIAN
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
                isOfflineDirectLine = false,
                travelMode = travelMode,
                routingProvider = PROVIDER_OSRM_PEDESTRIAN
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
        const val DEFAULT_VALHALLA_URL = "https://valhalla1.openstreetmap.de/route"
        const val DEFAULT_OSRM_BASE_URL = "https://routing.openstreetmap.de/routed-foot/route/v1/foot"
        const val PROVIDER_VALHALLA = "Valhalla"
        const val PROVIDER_OSRM_PEDESTRIAN = "OSRM Pedestrian"

        private const val METERS_PER_KM = 1_000.0
        private const val REQUEST_TIMEOUT_MS = 6_500L
        private const val CONNECT_TIMEOUT_SECONDS = 5L
        private const val READ_TIMEOUT_SECONDS = 6L
        private const val HEADER_USER_AGENT = "User-Agent"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultOkHttpClient(
            baseClient: OkHttpClient = HttpClientFactory.sharedBaseClient
        ): OkHttpClient = HttpClientFactory.derive(
            timeouts = HttpClientTimeouts(
                connectSeconds = CONNECT_TIMEOUT_SECONDS,
                readSeconds = READ_TIMEOUT_SECONDS,
                callSeconds = READ_TIMEOUT_SECONDS + 1L
            ),
            baseClient = baseClient
        )
    }
}

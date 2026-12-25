package maya.domain.emergency

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import maya.domain.spatial.GeodesicBoundingBoxCalculator

/**
 * Pure-Kotlin WGS84 point along a mapped route polyline (zero OSMDroid/Android dependency).
 */
data class RouteCoordinate(
    val latitude: Double,
    val longitude: Double
)

/**
 * Travel mode for emergency routing (`DEC-015`): defaults to pedestrian walking routes with a
 * Bus / Transit multimodal toggle hook.
 */
enum class EmergencyTravelMode(val displayLabel: String) {
    PEDESTRIAN("Walk"),
    TRANSIT("Bus/Transit")
}

/**
 * Pure-Kotlin forward azimuth and 8-point cardinal direction calculator for offline bearing
 * fallback when routing servers or connectivity are unavailable.
 */
object EmergencyBearingCalculator {

    private const val FULL_CIRCLE_DEG = 360.0
    private const val SECTOR_WIDTH_DEG = 45.0
    private const val HALF_SECTOR_DEG = 22.5
    private const val COORD_EPSILON = 1e-12
    private val CARDINALS = listOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")

    fun initialBearingDegrees(
        originLat: Double,
        originLon: Double,
        destLat: Double,
        destLon: Double
    ): Double {
        if (abs(originLat - destLat) < COORD_EPSILON && abs(originLon - destLon) < COORD_EPSILON) {
            return 0.0
        }
        val phi1 = Math.toRadians(originLat)
        val phi2 = Math.toRadians(destLat)
        val dLambda = Math.toRadians(destLon - originLon)
        val y = sin(dLambda) * cos(phi2)
        val x = cos(phi1) * sin(phi2) - sin(phi1) * cos(phi2) * cos(dLambda)
        val rawDeg = Math.toDegrees(atan2(y, x))
        return (rawDeg + FULL_CIRCLE_DEG) % FULL_CIRCLE_DEG
    }

    fun cardinalDirection(bearingDegrees: Double): String {
        val normalized = ((bearingDegrees % FULL_CIRCLE_DEG) + FULL_CIRCLE_DEG) % FULL_CIRCLE_DEG
        val index = (((normalized + HALF_SECTOR_DEG) % FULL_CIRCLE_DEG) / SECTOR_WIDTH_DEG).toInt()
            .coerceIn(0, CARDINALS.lastIndex)
        return CARDINALS[index]
    }
}

/**
 * Active route from the user's current fix to a selected Police Station or A&E department.
 *
 * Supports Valhalla / OSRM pedestrian routing (`DEC-015`), a Bus / Transit toggle hook, and
 * automatic offline bearing fallback (`bearingDegrees` + `cardinalDirection`) so navigation
 * guidance always renders cleanly on the OSMDroid map.
 */
data class EmergencyRoute(
    val destination: EmergencyServicePlace,
    val waypoints: List<RouteCoordinate>,
    val distanceMeters: Double,
    val durationSeconds: Int? = null,
    val isOfflineDirectLine: Boolean = false,
    val travelMode: EmergencyTravelMode = EmergencyTravelMode.PEDESTRIAN,
    val bearingDegrees: Double? = null,
    val cardinalDirection: String? = null,
    val routingProvider: String? = null
) {
    fun formatSummary(): String {
        val distText = EmergencyDistanceFormatter.formatDistance(distanceMeters)
        val suffix = when {
            isOfflineDirectLine -> {
                val bearingPart = if (bearingDegrees != null && !cardinalDirection.isNullOrBlank()) {
                    "${bearingDegrees.roundToInt()}° $cardinalDirection · "
                } else {
                    ""
                }
                "$distText · ${bearingPart}direct line (offline)"
            }
            durationSeconds != null && durationSeconds > 0 -> {
                val minutes = max(1, ceil(durationSeconds / SECONDS_PER_MINUTE).toInt())
                "${travelMode.displayLabel} · $distText · ~$minutes min"
            }
            else -> "${travelMode.displayLabel} · $distText"
        }
        return "Route to ${destination.name} · $suffix"
    }

    companion object {
        private const val SECONDS_PER_MINUTE = 60.0
        const val PROVIDER_OFFLINE_BEARING = "Offline Bearing"

        fun directFallback(
            originLat: Double,
            originLon: Double,
            destination: EmergencyServicePlace,
            travelMode: EmergencyTravelMode = EmergencyTravelMode.PEDESTRIAN
        ): EmergencyRoute {
            val distance = GeodesicBoundingBoxCalculator.geodesicDistanceMeters(
                lat1 = originLat,
                lon1 = originLon,
                lat2 = destination.latitude,
                lon2 = destination.longitude
            )
            val bearing = EmergencyBearingCalculator.initialBearingDegrees(
                originLat = originLat,
                originLon = originLon,
                destLat = destination.latitude,
                destLon = destination.longitude
            )
            val cardinal = EmergencyBearingCalculator.cardinalDirection(bearing)
            return EmergencyRoute(
                destination = destination,
                waypoints = listOf(
                    RouteCoordinate(originLat, originLon),
                    RouteCoordinate(destination.latitude, destination.longitude)
                ),
                distanceMeters = distance,
                durationSeconds = null,
                isOfflineDirectLine = true,
                travelMode = travelMode,
                bearingDegrees = bearing,
                cardinalDirection = cardinal,
                routingProvider = PROVIDER_OFFLINE_BEARING
            )
        }
    }
}

/**
 * Domain boundary for computing a pedestrian or transit route (with offline bearing fallback)
 * between the user's location and a selected [EmergencyServicePlace].
 */
interface EmergencyRouteRepository {
    suspend fun buildRoute(
        originLat: Double,
        originLon: Double,
        destination: EmergencyServicePlace
    ): EmergencyRoute

    suspend fun buildRoute(
        originLat: Double,
        originLon: Double,
        destination: EmergencyServicePlace,
        travelMode: EmergencyTravelMode
    ): EmergencyRoute = buildRoute(originLat, originLon, destination)
}

/**
 * Domain boundary for on-demand online enrichment of a selected [EmergencyServicePlace] when
 * OpenStreetMap Overpass tags lack a street address or non-emergency phone number.
 */
interface EmergencyPlaceDetailsEnricher {
    suspend fun enrichIfNeeded(place: EmergencyServicePlace): EmergencyServicePlace
}

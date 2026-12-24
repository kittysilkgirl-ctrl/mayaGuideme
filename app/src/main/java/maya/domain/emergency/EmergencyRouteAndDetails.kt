package maya.domain.emergency

import kotlin.math.ceil
import kotlin.math.max
import maya.domain.spatial.GeodesicBoundingBoxCalculator

/**
 * Pure-Kotlin WGS84 point along a mapped route polyline (zero OSMDroid/Android dependency).
 */
data class RouteCoordinate(
    val latitude: Double,
    val longitude: Double
)

/**
 * Active route from the user's current fix to a selected Police Station or A&E department.
 *
 * Persists on the map until the user presses `Find Me` or `Camera` again. When offline or when
 * the routing endpoint is unreachable, [isOfflineDirectLine] is `true` and [waypoints] carries
 * a direct two-point geodesic line so navigation guidance still renders cleanly.
 */
data class EmergencyRoute(
    val destination: EmergencyServicePlace,
    val waypoints: List<RouteCoordinate>,
    val distanceMeters: Double,
    val durationSeconds: Int? = null,
    val isOfflineDirectLine: Boolean = false
) {
    fun formatSummary(): String {
        val distText = EmergencyDistanceFormatter.formatDistance(distanceMeters)
        val suffix = when {
            isOfflineDirectLine -> "$distText · direct line (offline)"
            durationSeconds != null && durationSeconds > 0 -> {
                val minutes = max(1, ceil(durationSeconds / SECONDS_PER_MINUTE).toInt())
                "$distText · ~$minutes min"
            }
            else -> distText
        }
        return "Route to ${destination.name} · $suffix"
    }

    companion object {
        private const val SECONDS_PER_MINUTE = 60.0

        fun directFallback(
            originLat: Double,
            originLon: Double,
            destination: EmergencyServicePlace
        ): EmergencyRoute {
            val distance = GeodesicBoundingBoxCalculator.geodesicDistanceMeters(
                lat1 = originLat,
                lon1 = originLon,
                lat2 = destination.latitude,
                lon2 = destination.longitude
            )
            return EmergencyRoute(
                destination = destination,
                waypoints = listOf(
                    RouteCoordinate(originLat, originLon),
                    RouteCoordinate(destination.latitude, destination.longitude)
                ),
                distanceMeters = distance,
                durationSeconds = null,
                isOfflineDirectLine = true
            )
        }
    }
}

/**
 * Domain boundary for computing a road route (with offline direct-line fallback) between the
 * user's location and a selected [EmergencyServicePlace].
 */
interface EmergencyRouteRepository {
    suspend fun buildRoute(
        originLat: Double,
        originLon: Double,
        destination: EmergencyServicePlace
    ): EmergencyRoute
}

/**
 * Domain boundary for on-demand online enrichment of a selected [EmergencyServicePlace] when
 * OpenStreetMap Overpass tags lack a street address or non-emergency phone number.
 */
interface EmergencyPlaceDetailsEnricher {
    suspend fun enrichIfNeeded(place: EmergencyServicePlace): EmergencyServicePlace
}

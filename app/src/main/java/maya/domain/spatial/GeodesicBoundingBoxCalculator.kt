package maya.domain.spatial

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin geodesic axis-aligned bounding box (`2R x 2R`) calculator centred on a WGS84 fix
 * whenever horizontal accuracy is finite and at least [MIN_DISPLAY_ACCURACY_METERS] (`2.0` m).
 *
 * Framework-free (`kotlin.math` only; zero Android or OSMDroid imports).
 */
object GeodesicBoundingBoxCalculator {

    const val EARTH_RADIUS_METERS = 6_378_137.0
    const val MIN_DISPLAY_ACCURACY_METERS = 2.0

    private const val DEGREES_PER_HALF_TURN = 180.0
    private const val FULL_TURN_DEGREES = 360.0
    private const val MIN_LATITUDE = -90.0
    private const val MAX_LATITUDE = 90.0
    private const val MIN_LONGITUDE = -180.0
    private const val MAX_LONGITUDE = 180.0
    private const val MAX_SAFE_POLE_LATITUDE = 89.999
    private const val MIN_COS_LAT = 1e-5
    private const val HALF_DIVISOR = 2.0

    /**
     * Computes a geodesic `±accuracyMeters` (`2R x 2R`) bounding box around `([latitude], [longitude])`,
     * compensating longitude span by `1 / cos(latitude)`, or returns `null` when inputs are invalid
     * or [accuracyMeters] is below [MIN_DISPLAY_ACCURACY_METERS].
     */
    fun calculate(
        latitude: Double,
        longitude: Double,
        accuracyMeters: Double
    ): GeodesicBoundingBox? {
        val validInputs = latitude.isFinite() &&
            longitude.isFinite() &&
            latitude in MIN_LATITUDE..MAX_LATITUDE &&
            longitude in MIN_LONGITUDE..MAX_LONGITUDE &&
            accuracyMeters.isFinite() &&
            accuracyMeters >= MIN_DISPLAY_ACCURACY_METERS
        if (!validInputs) {
            return null
        }

        val deltaLatDeg = (accuracyMeters / EARTH_RADIUS_METERS) * (DEGREES_PER_HALF_TURN / PI)
        val clampedLatForCos = latitude.coerceIn(-MAX_SAFE_POLE_LATITUDE, MAX_SAFE_POLE_LATITUDE)
        val cosLat = abs(cos(Math.toRadians(clampedLatForCos))).coerceAtLeast(MIN_COS_LAT)
        val deltaLonDeg = deltaLatDeg / cosLat

        return GeodesicBoundingBox(
            northLat = (latitude + deltaLatDeg).coerceAtMost(MAX_LATITUDE),
            southLat = (latitude - deltaLatDeg).coerceAtLeast(MIN_LATITUDE),
            eastLon = normalizeLongitude(longitude + deltaLonDeg),
            westLon = normalizeLongitude(longitude - deltaLonDeg),
            halfExtentMeters = accuracyMeters
        )
    }

    /**
     * Convenience overload accepting [Float] accuracy directly from Android `Location.accuracy`.
     */
    fun calculate(
        latitude: Double,
        longitude: Double,
        accuracyMeters: Float
    ): GeodesicBoundingBox? = calculate(
        latitude = latitude,
        longitude = longitude,
        accuracyMeters = accuracyMeters.toDouble()
    )

    /**
     * Spherical great-circle distance in metres for pure-Kotlin geodesic verification.
     */
    internal fun geodesicDistanceMeters(
        lat1: Double,
        lon1: Double,
        lat2: Double,
        lon2: Double
    ): Double {
        val phi1 = Math.toRadians(lat1)
        val phi2 = Math.toRadians(lat2)
        val dPhi = Math.toRadians(lat2 - lat1)
        val dLambda = Math.toRadians(lon2 - lon1)
        val sinPhi = sin(dPhi / HALF_DIVISOR)
        val sinLambda = sin(dLambda / HALF_DIVISOR)
        val a = (sinPhi * sinPhi + cos(phi1) * cos(phi2) * sinLambda * sinLambda).coerceIn(0.0, 1.0)
        return HALF_DIVISOR * EARTH_RADIUS_METERS * atan2(sqrt(a), sqrt(1.0 - a))
    }

    private fun normalizeLongitude(lonDeg: Double): Double {
        val shifted = (lonDeg + DEGREES_PER_HALF_TURN) % FULL_TURN_DEGREES
        val wrapped = (if (shifted < 0.0) shifted + FULL_TURN_DEGREES else shifted) - DEGREES_PER_HALF_TURN
        return if (wrapped == -DEGREES_PER_HALF_TURN && lonDeg > 0.0) MAX_LONGITUDE else wrapped
    }
}

/**
 * Axis-aligned WGS84 bounds representing a `2R x 2R` geodesic uncertainty square.
 */
data class GeodesicBoundingBox(
    val northLat: Double,
    val southLat: Double,
    val eastLon: Double,
    val westLon: Double,
    val halfExtentMeters: Double
)

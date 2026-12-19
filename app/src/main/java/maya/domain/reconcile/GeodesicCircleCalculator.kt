package maya.domain.reconcile

import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.overlay.Polygon

/**
 * Pure-Kotlin geodesic uncertainty circle generator and verifier wrapping OSMDroid's
 * [Polygon.pointsAsCircle] spherical destination-point math so map uncertainty rings never suffer
 * from latitude-uncorrected `metersToEquatorPixels` Web Mercator distortion at mid-latitudes
 * such as Oxford (`51.75°N`) (`rc4-gold-honesty-and-opsec-hardening` Scenario 3).
 */
object GeodesicCircleCalculator {

    const val MIN_RENDERABLE_RADIUS_METERS = 0.5
    const val WGS84_EQUATORIAL_RADIUS_METERS = 6_378_137.0
    private const val HALF_DIVISOR = 2.0

    /**
     * Generates a closed ring of geodesic [GeoPoint] perimeter vertices centred on
     * `([latitude], [longitude])` for [radiusMeters] using [Polygon.pointsAsCircle], or returns
     * an empty list when coordinates are out of range or [radiusMeters] is below
     * [MIN_RENDERABLE_RADIUS_METERS].
     */
    fun buildCirclePoints(
        latitude: Double,
        longitude: Double,
        radiusMeters: Double
    ): List<GeoPoint> {
        val coordsValid = latitude.isFinite() &&
            longitude.isFinite() &&
            latitude in MIN_LAT..MAX_LAT &&
            longitude in MIN_LON..MAX_LON
        val radiusValid = radiusMeters.isFinite() && radiusMeters >= MIN_RENDERABLE_RADIUS_METERS
        return if (!coordsValid || !radiusValid) {
            emptyList()
        } else {
            Polygon.pointsAsCircle(GeoPoint(latitude, longitude), radiusMeters)
        }
    }

    /**
     * Computes great-circle distance in metres between two WGS84 points using OSMDroid's
     * spherical Earth radius ([WGS84_EQUATORIAL_RADIUS_METERS]) for tight geodesic verification.
     */
    fun geodesicDistanceMeters(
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
        return HALF_DIVISOR * WGS84_EQUATORIAL_RADIUS_METERS * atan2(sqrt(a), sqrt(1.0 - a))
    }

    /**
     * Fallback pure spherical destination-point formula (`bearingDegrees` in `[0, 360)`) matching
     * `GeoPoint.destinationPoint` for standalone verification.
     */
    fun destinationPoint(
        latitude: Double,
        longitude: Double,
        distanceMeters: Double,
        bearingDegrees: Double
    ): Pair<Double, Double> {
        val angularDist = distanceMeters / WGS84_EQUATORIAL_RADIUS_METERS
        val brng = Math.toRadians(bearingDegrees)
        val lat1 = Math.toRadians(latitude)
        val lon1 = Math.toRadians(longitude)

        val sinLat2 = (sin(lat1) * cos(angularDist) + cos(lat1) * sin(angularDist) * cos(brng))
            .coerceIn(-1.0, 1.0)
        val lat2 = asin(sinLat2)
        val lon2 = lon1 + atan2(
            sin(brng) * sin(angularDist) * cos(lat1),
            cos(angularDist) - sin(lat1) * sin(lat2)
        )
        return Math.toDegrees(lat2) to Math.toDegrees(lon2)
    }

    private const val MIN_LAT = -90.0
    private const val MAX_LAT = 90.0
    private const val MIN_LON = -180.0
    private const val MAX_LON = 180.0
}

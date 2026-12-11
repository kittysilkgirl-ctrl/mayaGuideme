package maya.domain.reconcile

import maya.domain.model.GpsFix

/**
 * Provenance of the active map fix after spatial reconciliation or local GPS fallback.
 */
enum class LocationSource {
    HOSTED_RECONCILED,
    RAW_GPS_FALLBACK
}

/**
 * Optional destination coordinate used by `maya-spatial-edge` to compute heading and distance.
 */
data class NavigationTargetPoint(
    val latitude: Double,
    val longitude: Double,
    val label: String? = null
)

/**
 * Atomic client snapshot sent to `POST /v1/spatial/reconcile`.
 * [image768HighpassBase64] is explicitly nullable so no-photo reconciliation is first-class.
 */
data class SpatialSnapshot(
    val captureEpochMs: Long,
    val image768HighpassBase64: String?,
    val gpsRaw: GpsFix,
    val azimuthDeg: Float,
    val pitchDeg: Float = 0f,
    val rollDeg: Float = 0f,
    val transportType: String,
    val signalStrengthDbm: Int? = null,
    val navigationTarget: NavigationTargetPoint? = null
)

/**
 * Grounded nearby OpenStreetMap street, building, or POI inside the forward view cone.
 */
data class ComparableWaypoint(
    val name: String,
    val category: String,
    val latitude: Double,
    val longitude: Double,
    val distanceMeters: Float,
    val bearingDegrees: Float
)

/**
 * Verified spatial reconciliation outcome (either hosted Overpass+Gemini or safe raw-GPS fallback)
 * in Maya Guide Me.
 */
data class ReconciledFix(
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Float,
    val confidenceScore: Float,
    val locationSource: LocationSource,
    val comparableWaypoints: List<ComparableWaypoint> = emptyList(),
    val headingToDestinationDeg: Float? = null,
    val distanceToDestinationMeters: Float? = null,
    val what3words: String? = null,
    val visualFrameSubmitted: Boolean = false
)

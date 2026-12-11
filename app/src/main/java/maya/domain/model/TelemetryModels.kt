package maya.domain.model

import java.util.Locale
import kotlin.math.roundToInt

/**
 * Verified single-shot GPS fix collected during launch or explicit 'Find Me' capture.
 */
data class GpsFix(
    val latitude: Double,
    val longitude: Double,
    val altitudeM: Double? = null,
    val horizontalAccuracyM: Float,
    val bearingDeg: Float? = null,
    val fixAgeMs: Long,
    val timestampEpochMs: Long,
    val speedMps: Float? = null
)

/**
 * Hardware compass sensor accuracy classification.
 */
enum class CompassAccuracy {
    UNRELIABLE,
    LOW,
    MEDIUM,
    HIGH
}

/**
 * Normalized compass azimuth in degrees `[0f, 360f)` relative to magnetic/true north.
 */
data class CompassHeading(
    val azimuthDegrees: Float,
    val accuracy: CompassAccuracy,
    val pitchDegrees: Float = 0f,
    val rollDegrees: Float = 0f
)

/**
 * Supported cellular radio generations per `edge-service-contract.yaml`.
 */
enum class CellRadioType {
    NR,
    LTE,
    WCDMA,
    GSM
}

/**
 * Normalized cellular tower observation mapped from Android `CellInfo`.
 */
data class CellTowerSample(
    val radioType: CellRadioType,
    val mcc: String? = null,
    val mnc: String? = null,
    val areaCode: Int? = null,
    val cellId: Long,
    val physicalCellId: Int? = null,
    val signalDbm: Int,
    val timingAdvance: Int? = null
)

/**
 * Serving cell plus up to 8 strongest neighboring cells for telemetry triangulation.
 */
data class CellularTelemetry(
    val operatorMcc: String? = null,
    val operatorMnc: String? = null,
    val servingCell: CellTowerSample,
    val neighborCells: List<CellTowerSample> = emptyList()
)

/**
 * Provenance of a resolved location per `edge-service-contract.yaml`.
 */
enum class ResolutionSource {
    VISUAL_AND_TELEMETRY_FUSION,
    TELEMETRY_REFINED,
    GPS_ANCHORED
}

/**
 * Final verified location state rendered on the OSMDroid map and readout overlays.
 */
data class ResolvedLocation(
    val latitude: Double,
    val longitude: Double,
    val confidenceMeters: Double,
    val latLonDisplay: String,
    val streetAddress: String? = null,
    val what3words: String? = null,
    val resolutionSource: ResolutionSource
)

/**
 * Domain validation and formatting helpers for GPS fixes and compass headings.
 */
object TelemetryValidators {

    const val DEFAULT_MAX_FIX_AGE_MS: Long = 30_000L
    const val DEFAULT_GPS_TIMEOUT_MS: Long = 5_000L
    const val DEFAULT_CELL_TIMEOUT_MS: Long = 2_000L
    private const val MIN_LATITUDE = -90.0
    private const val MAX_LATITUDE = 90.0
    private const val MIN_LONGITUDE = -180.0
    private const val MAX_LONGITUDE = 180.0
    private const val FULL_CIRCLE_DEGREES = 360f
    private const val SECTOR_DEGREES = 45f
    private const val SECTOR_COUNT = 8
    private val CARDINAL_DIRECTIONS = listOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")

    /**
     * Returns true when [latitude] and [longitude] are finite and within valid WGS84 bounds.
     *
     * Verified by:
     * - TelemetryValidatorsTest.`valid GPS fix passes validation`
     * - TelemetryValidatorsTest.`out of range or NaN coordinates fail validation`
     */
    fun areValidCoordinates(latitude: Double, longitude: Double): Boolean =
        latitude.isFinite() &&
            longitude.isFinite() &&
            latitude in MIN_LATITUDE..MAX_LATITUDE &&
            longitude in MIN_LONGITUDE..MAX_LONGITUDE

    /**
     * Validates coordinates, accuracy, and fix freshness against [maxAgeMs].
     * Returns typed [GuidanceResult.Failure] for invalid coordinates or stale fixes.
     *
     * Verified by:
     * - TelemetryValidatorsTest.`valid GPS fix passes validation`
     * - TelemetryValidatorsTest.`out of range or NaN coordinates fail validation`
     * - TelemetryValidatorsTest.`stale GPS fix beyond maxAgeMs fails validation`
     * - TelemetryValidatorsTest.`negative accuracy or negative fix age fails validation`
     */
    fun validateGpsFix(
        fix: GpsFix,
        maxAgeMs: Long = DEFAULT_MAX_FIX_AGE_MS
    ): GuidanceResult<GpsFix> {
        val validCoords = areValidCoordinates(fix.latitude, fix.longitude)
        return when {
            !validCoords -> GuidanceResult.Failure(
                GuidanceError.InvalidCoordinates(fix.latitude, fix.longitude)
            )
            !fix.horizontalAccuracyM.isFinite() || fix.horizontalAccuracyM < 0f -> GuidanceResult.Failure(
                GuidanceError.GpsUnavailable("Invalid horizontal accuracy")
            )
            fix.fixAgeMs < 0L || fix.fixAgeMs > maxAgeMs -> GuidanceResult.Failure(
                GuidanceError.GpsStale(fix.fixAgeMs)
            )
            else -> GuidanceResult.Success(fix)
        }
    }

    /**
     * Normalizes an arbitrary azimuth angle into `[0f, 360f)`.
     * Returns null for non-finite values so corrupted sensor readings are rejected cleanly.
     *
     * Verified by:
     * - TelemetryValidatorsTest.`normalizeAzimuth wraps negative and overflow angles into 0 to 360`
     * - TelemetryValidatorsTest.`normalizeAzimuth rejects NaN and Infinite inputs`
     */
    fun normalizeAzimuth(rawDegrees: Float): Float? {
        if (!rawDegrees.isFinite()) return null
        val wrapped = ((rawDegrees % FULL_CIRCLE_DEGREES) + FULL_CIRCLE_DEGREES) % FULL_CIRCLE_DEGREES
        return if (wrapped >= FULL_CIRCLE_DEGREES) 0f else wrapped
    }

    /**
     * Formats a normalized compass azimuth into an 8-point cardinal + degree string (e.g. `NE 045°`).
     *
     * Verified by:
     * - TelemetryValidatorsTest.`formatCompassHeading maps key bearings to cardinal labels`
     */
    fun formatCompassHeading(azimuthDegrees: Float): String {
        val normalized = normalizeAzimuth(azimuthDegrees) ?: 0f
        val rounded = normalized.roundToInt() % FULL_CIRCLE_DEGREES.toInt()
        val index = ((normalized / SECTOR_DEGREES).roundToInt() % SECTOR_COUNT + SECTOR_COUNT) % SECTOR_COUNT
        return String.format(Locale.US, "%s %03d°", CARDINAL_DIRECTIONS[index], rounded)
    }

    /**
     * Formats coordinates into the edge-contract `lat_lon_display` representation (`"51.75200, -1.25770"`).
     *
     * Verified by:
     * - TelemetryValidatorsTest.`formatLatLon formats coordinates to five decimal places`
     */
    fun formatLatLon(latitude: Double, longitude: Double): String =
        String.format(Locale.US, "%.5f, %.5f", latitude, longitude)
}

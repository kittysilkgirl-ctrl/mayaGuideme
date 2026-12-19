package maya.domain.reconcile

import java.io.IOException
import maya.domain.model.GpsFix
import maya.domain.quota.QuotaChannel
import maya.domain.quota.QuotaScope

/**
 * Provenance of the active map fix after spatial reconciliation or local GPS fallback.
 */
enum class LocationSource {
    HOSTED_RECONCILED,
    RAW_GPS_FALLBACK
}

/**
 * Server-attested spatial reconciliation provenance distinguishing visual+OSM matching from
 * no-photo GPS+OSM matching and raw GPS fallback.
 */
enum class ReconciliationMode {
    VISUAL_AND_OSM,
    GPS_AND_OSM_ONLY,
    RAW_GPS_FALLBACK
}

/**
 * Specific failure reason reported for partial what3words degradation on `HTTP 200`.
 */
enum class What3WordsErrorReason {
    QUOTA_EXCEEDED,
    INVALID_KEY
}

/**
 * Structured error codes returned by `maya-spatial-edge` on `HTTP 401`, `403`, `429`, or `503`.
 */
enum class SpatialQuotaErrorCode {
    SHARED_QUOTA_EXHAUSTED,
    USER_BYOK_QUOTA_EXHAUSTED,
    USER_BYOK_INVALID,
    TRANSIENT_RATE_BURST,
    CONSENT_REQUIRED
}

/**
 * Domain representation of `quota_status` returned on `HTTP 200` from `POST /v1/spatial/reconcile`.
 */
data class SpatialQuotaStatus(
    val geminiExhausted: Boolean = false,
    val what3wordsExhausted: Boolean = false,
    val exhaustedScope: QuotaScope? = null,
    val what3wordsErrorReason: What3WordsErrorReason? = null,
    val resupplyWindowHours: Int = DEFAULT_RESUPPLY_HOURS
) {
    companion object {
        const val DEFAULT_RESUPPLY_HOURS = 24
    }
}

/**
 * Domain representation of `SpatialReconcileQuotaErrorDto` returned on `HTTP 401`/`403`/`429`/`503`.
 */
data class SpatialQuotaFailure(
    val httpStatus: Int,
    val errorCode: SpatialQuotaErrorCode,
    val exhaustedService: QuotaChannel?,
    val exhaustedScope: QuotaScope?,
    val retryable: Boolean,
    val resupplyWindowHours: Int?
)

/**
 * Clean Architecture carrier allowing domain use cases to inspect structured quota failures
 * without importing data-layer HTTP exception classes.
 */
interface SpatialQuotaErrorCarrier {
    val quotaFailure: SpatialQuotaFailure?
}

/**
 * Pure domain [IOException] carrying a structured [SpatialQuotaFailure] for unit tests and domain flows.
 */
class SpatialQuotaException(
    override val quotaFailure: SpatialQuotaFailure,
    message: String = "Spatial quota error: ${quotaFailure.errorCode} (HTTP ${quotaFailure.httpStatus})"
) : IOException(message), SpatialQuotaErrorCarrier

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
    val streetAddress: String? = null,
    val what3words: String? = null,
    val matchedLandmarkName: String? = null,
    val groundingSentence: String? = null,
    val quotaStatus: SpatialQuotaStatus? = null,
    val quotaFailure: SpatialQuotaFailure? = null,
    val visualFrameSubmitted: Boolean = false,
    val visualFrameUsed: Boolean = locationSource == LocationSource.HOSTED_RECONCILED &&
        visualFrameSubmitted,
    val reconciliationMode: ReconciliationMode = when {
        locationSource == LocationSource.RAW_GPS_FALLBACK -> ReconciliationMode.RAW_GPS_FALLBACK
        visualFrameUsed -> ReconciliationMode.VISUAL_AND_OSM
        else -> ReconciliationMode.GPS_AND_OSM_ONLY
    }
)

package maya.domain.usecase

import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import maya.domain.edge.AtomicLocationPayload
import maya.domain.edge.SpatialEdgeClient
import maya.domain.image.EncodedSpatialImage
import maya.domain.location.CellularTelemetryProvider
import maya.domain.location.LocationProvider
import maya.domain.logging.GuidanceDiagnosticsLogger
import maya.domain.logging.NoOpGuidanceDiagnosticsLogger
import maya.domain.model.GpsFix
import maya.domain.model.GuidanceError
import maya.domain.model.GuidanceResult
import maya.domain.model.ResolutionSource
import maya.domain.model.ResolvedLocation
import maya.domain.model.TelemetryValidators

/**
 * Timeout and freshness budget for single-shot GPS and cellular telemetry collection.
 */
data class TelemetryCollectionConfig(
    val gpsTimeoutMs: Long = TelemetryValidators.DEFAULT_GPS_TIMEOUT_MS,
    val maxFixAgeMs: Long = TelemetryValidators.DEFAULT_MAX_FIX_AGE_MS,
    val cellTimeoutMs: Long = TelemetryValidators.DEFAULT_CELL_TIMEOUT_MS,
    val idGenerator: () -> String = { UUID.randomUUID().toString() }
)

/**
 * Coordinates immediate GPS map anchoring and atomic spatial location resolution
 * behind the hard telemetry consent gate.
 *
 * Enforces `camerax-and-location-update.yaml`:
 * - Zero telemetry collection or dispatch when `consentGranted == false`.
 * - Immediate GPS/indoor anchor updates the map as soon as coordinates validate without waiting on AI.
 * - Both a valid 768px grayscale image and a fresh GPS fix (`<= 30s`, timeout `5s`) are mandatory for edge calls.
 * - Cellular telemetry (`2s` timeout) is best-effort and omitted (`null`) when unavailable.
 */
/**
 * Domain interactor contract for [ResolveGuidanceLocationUseCase], enabling Kotlin `by` decorators.
 */
interface ResolveGuidanceLocationInteractor {
    val diagnosticsLogger: GuidanceDiagnosticsLogger

    suspend fun acquireGpsAnchor(consentGranted: Boolean): GuidanceResult<ResolvedLocation>

    suspend fun execute(
        image: EncodedSpatialImage,
        consentGranted: Boolean,
        geminiApiKey: String?,
        what3wordsApiKey: String?,
        onGpsAnchored: (ResolvedLocation) -> Unit = {}
    ): GuidanceResult<ResolvedLocation>
}

class ResolveGuidanceLocationUseCase(
    private val locationProvider: LocationProvider,
    private val cellularProvider: CellularTelemetryProvider,
    private val edgeClient: SpatialEdgeClient,
    private val config: TelemetryCollectionConfig = TelemetryCollectionConfig(),
    private val clockEpochMs: () -> Long = { System.currentTimeMillis() },
    override val diagnosticsLogger: GuidanceDiagnosticsLogger = NoOpGuidanceDiagnosticsLogger
) : ResolveGuidanceLocationInteractor {

    /**
     * Acquires a single-shot validated GPS/indoor anchor for immediate street-level map centering
     * without blocking on CameraX capture or AI edge inference.
     *
     * Verified by:
     * - ResolveGuidanceLocationUseCaseTest.`acquireGpsAnchor resolves immediate GPS anchor or blocks without consent`
     */
    override suspend fun acquireGpsAnchor(
        consentGranted: Boolean
    ): GuidanceResult<ResolvedLocation> = when {
        !consentGranted -> {
            diagnosticsLogger.logFailure("gps_anchor_consent", GuidanceError.ConsentRequired)
            GuidanceResult.Failure(GuidanceError.ConsentRequired)
        }
        !locationProvider.isLocationEnabled() -> {
            diagnosticsLogger.logFailure("gps_anchor_service", GuidanceError.GpsDisabled)
            GuidanceResult.Failure(GuidanceError.GpsDisabled)
        }
        else -> {
            when (
                val fixResult = locationProvider.getCurrentFix(
                    maxAgeMs = config.maxFixAgeMs,
                    timeoutMs = config.gpsTimeoutMs
                )
            ) {
                is GuidanceResult.Failure -> {
                    diagnosticsLogger.logFailure("gps_anchor_fix", fixResult.error)
                    fixResult
                }
                is GuidanceResult.Success -> {
                    when (val valid = TelemetryValidators.validateGpsFix(fixResult.value, config.maxFixAgeMs)) {
                        is GuidanceResult.Failure -> {
                            diagnosticsLogger.logFailure("gps_anchor_validation", valid.error)
                            valid
                        }
                        is GuidanceResult.Success -> {
                            diagnosticsLogger.logStage("gps_anchor", "immediate_fix_ready")
                            GuidanceResult.Success(valid.value.toGpsAnchoredLocation())
                        }
                    }
                }
            }
        }
    }

    /**
     * Collects GPS + optional cellular telemetry concurrently, invokes [onGpsAnchored] immediately
     * once GPS validates so map centering is never blocked on AI, and dispatches the atomic payload
     * to [edgeClient]. Never dispatches partial payloads when GPS or consent fails.
     *
     * Verified by:
     * - ResolveGuidanceLocationUseCaseTest.`blocks execution when consent is false`
     * - ResolveGuidanceLocationUseCaseTest.`assembles atomic payload with GPS image and cellular`
     * - ResolveGuidanceLocationUseCaseTest.`omits cellular when unavailable and still resolves`
     * - ResolveGuidanceLocationUseCaseTest.`does not call edge client when GPS fails`
     * - ResolveGuidanceLocationUseCaseTest.`does not call edge client when GPS is disabled`
     * - ResolveGuidanceLocationUseCaseTest.`propagates EdgeQuotaExceeded for HTTP 429 handling`
     * - ResolveGuidanceLocationUseCaseTest.`emits onGpsAnchored immediately before edge client resolves`
     */
    override suspend fun execute(
        image: EncodedSpatialImage,
        consentGranted: Boolean,
        geminiApiKey: String?,
        what3wordsApiKey: String?,
        onGpsAnchored: (ResolvedLocation) -> Unit
    ): GuidanceResult<ResolvedLocation> = when {
        !consentGranted -> {
            diagnosticsLogger.logFailure("resolve_consent", GuidanceError.ConsentRequired)
            GuidanceResult.Failure(GuidanceError.ConsentRequired)
        }
        !locationProvider.isLocationEnabled() -> {
            diagnosticsLogger.logFailure("resolve_gps_service", GuidanceError.GpsDisabled)
            GuidanceResult.Failure(GuidanceError.GpsDisabled)
        }
        else -> collectAndDispatch(image, geminiApiKey, what3wordsApiKey, onGpsAnchored)
    }

    /**
     * Collects GPS and optional cellular telemetry concurrently, notifies [onGpsAnchored] as soon
     * as GPS validates, and dispatches the atomic payload to [edgeClient].
     *
     * Verified by:
     * - ResolveGuidanceLocationUseCaseTest.`assembles atomic payload with GPS image and cellular`
     * - ResolveGuidanceLocationUseCaseTest.`emits onGpsAnchored immediately before edge client resolves`
     */
    private suspend fun collectAndDispatch(
        image: EncodedSpatialImage,
        geminiApiKey: String?,
        what3wordsApiKey: String?,
        onGpsAnchored: (ResolvedLocation) -> Unit
    ): GuidanceResult<ResolvedLocation> = coroutineScope {
        val gpsDeferred = async {
            locationProvider.getCurrentFix(
                maxAgeMs = config.maxFixAgeMs,
                timeoutMs = config.gpsTimeoutMs
            )
        }
        val cellDeferred = async {
            cellularProvider.collectCellularTelemetry(timeoutMs = config.cellTimeoutMs)
        }

        when (val gpsResult = gpsDeferred.await()) {
            is GuidanceResult.Failure -> {
                cellDeferred.cancel()
                diagnosticsLogger.logFailure("resolve_gps_collect", gpsResult.error)
                gpsResult
            }
            is GuidanceResult.Success -> {
                when (val validatedGps = TelemetryValidators.validateGpsFix(gpsResult.value, config.maxFixAgeMs)) {
                    is GuidanceResult.Failure -> {
                        cellDeferred.cancel()
                        diagnosticsLogger.logFailure("resolve_gps_validate", validatedGps.error)
                        validatedGps
                    }
                    is GuidanceResult.Success -> {
                        val fix = validatedGps.value
                        onGpsAnchored(fix.toGpsAnchoredLocation())
                        val payload = AtomicLocationPayload(
                            captureId = config.idGenerator(),
                            timestampEpochMs = clockEpochMs(),
                            gps = fix,
                            cellular = cellDeferred.await(),
                            image = image
                        )
                        val edgeOutcome = edgeClient.resolveLocation(
                            payload = payload,
                            geminiApiKey = geminiApiKey,
                            what3wordsApiKey = what3wordsApiKey,
                            consentGranted = true
                        )
                        if (edgeOutcome is GuidanceResult.Failure) {
                            diagnosticsLogger.logFailure("resolve_edge", edgeOutcome.error)
                        }
                        edgeOutcome
                    }
                }
            }
        }
    }

    private fun GpsFix.toGpsAnchoredLocation(): ResolvedLocation = ResolvedLocation(
        latitude = latitude,
        longitude = longitude,
        confidenceMeters = horizontalAccuracyM.toDouble(),
        latLonDisplay = TelemetryValidators.formatLatLon(latitude, longitude),
        streetAddress = null,
        what3words = null,
        resolutionSource = ResolutionSource.GPS_ANCHORED
    )
}

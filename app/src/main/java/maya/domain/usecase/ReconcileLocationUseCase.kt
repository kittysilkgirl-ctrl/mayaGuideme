package maya.domain.usecase

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import maya.domain.location.CellularTelemetryProvider
import maya.domain.location.LocationProvider
import maya.domain.location.NetworkConnectivityProvider
import maya.domain.location.NoOpWhat3WordsResolver
import maya.domain.location.What3WordsResolver
import maya.domain.logging.GuidanceDiagnosticsLogger
import maya.domain.logging.NoOpGuidanceDiagnosticsLogger
import maya.domain.model.CompassAccuracy
import maya.domain.model.CompassHeading
import maya.domain.model.GpsFix
import maya.domain.model.GuidanceError
import maya.domain.model.GuidanceResult
import maya.domain.model.ResolutionSource
import maya.domain.model.ResolvedLocation
import maya.domain.model.TelemetryValidators
import maya.domain.reconcile.ComparableWaypoint
import maya.domain.reconcile.LocationSource
import maya.domain.reconcile.NavigationTargetPoint
import maya.domain.reconcile.ReconciledFix
import maya.domain.reconcile.ReconciliationMode
import maya.domain.reconcile.SpatialQuotaErrorCarrier
import maya.domain.reconcile.SpatialQuotaErrorCode
import maya.domain.reconcile.SpatialReconciliationRepository
import maya.domain.reconcile.SpatialSnapshot
import maya.domain.reconcile.WaypointDeduplicator
import maya.domain.time.QuotaClock

/**
 * Input bundle for [ReconcileLocationUseCase.execute] keeping parameter count compact and explicit.
 *
 * Overrides [toString] so [what3wordsApiKey] and raw [imageBase64] bytes are never leaked into logs.
 */
data class ReconcileInput(
    val consentGranted: Boolean,
    val imageBase64: String? = null,
    val what3wordsApiKey: String? = null,
    val orientation: CompassHeading = CompassHeading(0f, CompassAccuracy.MEDIUM),
    val navigationTarget: NavigationTargetPoint? = null,
    val latestMotionProvider: () -> MotionSample? = { null },
    val onLocalGpsReady: (ResolvedLocation) -> Unit = {}
) {
    override fun toString(): String {
        val keyLabel = if (what3wordsApiKey.isNullOrBlank()) "<none>" else "<redacted>"
        val imageLabel = "<${imageBase64?.length ?: 0} chars>"
        return "ReconcileInput(consentGranted=$consentGranted, imageBase64=$imageLabel, " +
            "what3wordsApiKey=$keyLabel, orientation=$orientation, navigationTarget=$navigationTarget)"
    }
}

/**
 * Live motion sample read when the hosted response arrives for dead-reckoning delta compensation.
 */
data class MotionSample(
    val speedMps: Float?,
    val headingDegrees: Float?
)

/**
 * Optional enrichment and runtime hooks for [ReconcileLocationUseCase] keeping primary constructor
 * arity strictly below Detekt's `LongParameterList` threshold.
 */
data class ReconcileRuntimeOptions(
    val what3WordsResolver: What3WordsResolver = NoOpWhat3WordsResolver,
    val quotaClock: QuotaClock = QuotaClock { System.currentTimeMillis() },
    val clockEpochMs: (() -> Long)? = null,
    val diagnosticsLogger: GuidanceDiagnosticsLogger = NoOpGuidanceDiagnosticsLogger
)

/**
 * Domain interactor contract for [ReconcileLocationUseCase], enabling Kotlin `by` decorators.
 */
interface ReconcileLocationInteractor {
    suspend fun warmUp(consentGranted: Boolean): Boolean
    suspend fun execute(input: ReconcileInput): GuidanceResult<ReconciledFix>
}

/**
 * Orchestrates hosted `maya-spatial-edge` reconciliation (both no-photo and CameraX with-photo)
 * for Maya Guide Me, applies dead-reckoning delta compensation over round-trip latency, uses
 * server-resolved `what3words` on `HTTP 200`, and invokes local BYOK [What3WordsResolver] only as
 * the on-phone GPS fallback when `maya-spatial-edge` fails (e.g. `GEMINI_SPATIAL` `HTTP 429`).
 */
class ReconcileLocationUseCase(
    private val repository: SpatialReconciliationRepository,
    private val locationProvider: LocationProvider,
    private val cellularProvider: CellularTelemetryProvider,
    private val networkProvider: NetworkConnectivityProvider,
    options: ReconcileRuntimeOptions = ReconcileRuntimeOptions()
) : ReconcileLocationInteractor {

    private val what3WordsResolver: What3WordsResolver = options.what3WordsResolver
    private val clockEpochMs: () -> Long = options.clockEpochMs ?: options.quotaClock::nowEpochMs
    val diagnosticsLogger: GuidanceDiagnosticsLogger = options.diagnosticsLogger

    /**
     * Silently pre-warms `maya-spatial-edge` (`GET /health`) only when user consent is granted
     * and an active network connection is available.
     */
    override suspend fun warmUp(consentGranted: Boolean): Boolean =
        if (!consentGranted || !networkProvider.isOnline()) {
            false
        } else {
            repository.warmUp()
        }

    /**
     * Executes spatial reconciliation behind the mandatory consent gate.
     * Returns [GuidanceResult.Failure] only when consent is missing or local GPS hardware itself
     * cannot produce any valid coordinate; upstream/network/quota failures always degrade cleanly
     * to [LocationSource.RAW_GPS_FALLBACK] carrying any structured `quotaFailure`.
     */
    override suspend fun execute(input: ReconcileInput): GuidanceResult<ReconciledFix> = when {
        !input.consentGranted -> {
            diagnosticsLogger.logFailure("reconcile_consent", GuidanceError.ConsentRequired)
            GuidanceResult.Failure(GuidanceError.ConsentRequired)
        }
        !locationProvider.isLocationEnabled() -> {
            diagnosticsLogger.logFailure("reconcile_gps_service", GuidanceError.GpsDisabled)
            GuidanceResult.Failure(GuidanceError.GpsDisabled)
        }
        else -> collectAndReconcile(input)
    }

    private suspend fun collectAndReconcile(
        input: ReconcileInput
    ): GuidanceResult<ReconciledFix> = coroutineScope {
        val gpsDeferred = async { locationProvider.getCurrentFix() }
        val cellDeferred = async { cellularProvider.collectCellularTelemetry() }

        when (val rawGps = gpsDeferred.await()) {
            is GuidanceResult.Failure -> {
                cellDeferred.cancel()
                diagnosticsLogger.logFailure("reconcile_gps_fix", rawGps.error)
                rawGps
            }
            is GuidanceResult.Success -> {
                when (val validGps = TelemetryValidators.validateGpsFix(rawGps.value)) {
                    is GuidanceResult.Failure -> {
                        cellDeferred.cancel()
                        diagnosticsLogger.logFailure("reconcile_gps_validate", validGps.error)
                        validGps
                    }
                    is GuidanceResult.Success -> dispatchSnapshot(
                        initialFix = validGps.value,
                        signalDbm = cellDeferred.await()?.servingCell?.signalDbm,
                        input = input
                    )
                }
            }
        }
    }

    private suspend fun dispatchSnapshot(
        initialFix: GpsFix,
        signalDbm: Int?,
        input: ReconcileInput
    ): GuidanceResult<ReconciledFix> {
        input.onLocalGpsReady(initialFix.toAnchoredResolvedLocation())

        if (!networkProvider.isOnline()) {
            diagnosticsLogger.logStage("reconcile_offline", "using_raw_gps_fallback")
            return GuidanceResult.Success(buildRawGpsFallback(initialFix, input.navigationTarget))
        }

        val snapshot = SpatialSnapshot(
            captureEpochMs = clockEpochMs(),
            image768HighpassBase64 = input.imageBase64?.trim()?.takeIf { it.isNotEmpty() },
            gpsRaw = initialFix,
            azimuthDeg = TelemetryValidators.normalizeAzimuth(input.orientation.azimuthDegrees) ?: 0f,
            pitchDeg = input.orientation.pitchDegrees,
            rollDeg = input.orientation.rollDegrees,
            transportType = networkProvider.currentTransportType(),
            signalStrengthDbm = signalDbm,
            navigationTarget = input.navigationTarget
        )

        return repository.reconcile(snapshot).fold(
            onSuccess = { remoteFix ->
                GuidanceResult.Success(resolveFinalFix(remoteFix, snapshot, input))
            },
            onFailure = { error -> handleRemoteFailure(error, initialFix, input) }
        )
    }

    private suspend fun handleRemoteFailure(
        error: Throwable,
        initialFix: GpsFix,
        input: ReconcileInput
    ): GuidanceResult<ReconciledFix> {
        val quotaFailure = (error as? SpatialQuotaErrorCarrier)?.quotaFailure
        if (quotaFailure?.errorCode == SpatialQuotaErrorCode.CONSENT_REQUIRED) {
            diagnosticsLogger.logFailure("reconcile_remote_consent", GuidanceError.ConsentRequired)
            return GuidanceResult.Failure(GuidanceError.ConsentRequired)
        }
        diagnosticsLogger.logStage(
            "reconcile_remote_failed",
            "fallback=RAW_GPS_FALLBACK reason=${error::class.simpleName}"
        )
        val latestFix = latestValidatedLocalFixOr(initialFix)
        val fallbackFix = buildRawGpsFallback(latestFix, input.navigationTarget)
        val resolvedWords = resolveWhat3WordsIfAllowed(
            latitude = fallbackFix.latitude,
            longitude = fallbackFix.longitude,
            input = input
        )
        return GuidanceResult.Success(
            fallbackFix.copy(
                what3words = resolvedWords,
                quotaFailure = quotaFailure
            )
        )
    }

    private suspend fun resolveFinalFix(
        remoteFix: ReconciledFix,
        snapshot: SpatialSnapshot,
        input: ReconcileInput
    ): ReconciledFix {
        val postDrFix = if (remoteFix.locationSource == LocationSource.RAW_GPS_FALLBACK) {
            val latestFix = latestValidatedLocalFixOr(snapshot.gpsRaw)
            buildRawGpsFallback(
                fix = latestFix,
                target = input.navigationTarget,
                waypoints = remoteFix.comparableWaypoints,
                confidence = remoteFix.confidenceScore
            )
        } else {
            applyDeadReckoning(remoteFix, snapshot, input.latestMotionProvider())
        }
        val dedupedWaypoints = WaypointDeduplicator.deduplicate(postDrFix.comparableWaypoints)
        val isHosted = postDrFix.locationSource == LocationSource.HOSTED_RECONCILED
        val attestedVisual = isHosted &&
            remoteFix.visualFrameUsed &&
            remoteFix.reconciliationMode == ReconciliationMode.VISUAL_AND_OSM
        val effectiveMode = when {
            !isHosted -> ReconciliationMode.RAW_GPS_FALLBACK
            attestedVisual -> ReconciliationMode.VISUAL_AND_OSM
            else -> ReconciliationMode.GPS_AND_OSM_ONLY
        }
        val resolvedWords = when {
            !remoteFix.what3words.isNullOrBlank() -> remoteFix.what3words
            remoteFix.quotaStatus != null -> null
            else -> resolveWhat3WordsIfAllowed(postDrFix.latitude, postDrFix.longitude, input)
        }
        return postDrFix.copy(
            comparableWaypoints = dedupedWaypoints,
            streetAddress = if (isHosted) remoteFix.streetAddress else null,
            what3words = resolvedWords,
            quotaStatus = remoteFix.quotaStatus,
            visualFrameSubmitted = attestedVisual,
            visualFrameUsed = attestedVisual,
            reconciliationMode = effectiveMode
        )
    }

    private suspend fun resolveWhat3WordsIfAllowed(
        latitude: Double,
        longitude: Double,
        input: ReconcileInput
    ): String? {
        val trimmedKey = input.what3wordsApiKey?.trim().orEmpty()
        val canEnrich = input.consentGranted && trimmedKey.isNotEmpty() && networkProvider.isOnline()
        return if (canEnrich) {
            what3WordsResolver.resolveThreeWords(
                latitude = latitude,
                longitude = longitude,
                apiKey = trimmedKey
            )
        } else {
            null
        }
    }

    private suspend fun latestValidatedLocalFixOr(fallback: GpsFix): GpsFix {
        val fresh = locationProvider.getCurrentFix()
        val validated = (fresh as? GuidanceResult.Success)?.let {
            TelemetryValidators.validateGpsFix(it.value)
        }
        return (validated as? GuidanceResult.Success)?.value ?: fallback
    }

    private fun applyDeadReckoning(
        remoteFix: ReconciledFix,
        snapshot: SpatialSnapshot,
        latestMotion: MotionSample?
    ): ReconciledFix {
        val elapsedMs = (clockEpochMs() - snapshot.captureEpochMs).coerceIn(0L, MAX_DR_WINDOW_MS)
        val speedMps = (latestMotion?.speedMps ?: snapshot.gpsRaw.speedMps ?: 0f)
            .takeIf { it.isFinite() && it >= MIN_MOVING_SPEED_MPS }
            ?.coerceAtMost(MAX_WALK_SPEED_MPS)

        val headingDeg = latestMotion?.headingDegrees
            ?: snapshot.gpsRaw.bearingDeg
            ?: snapshot.azimuthDeg
        val normalizedHeading = TelemetryValidators.normalizeAzimuth(headingDeg)

        return if (elapsedMs == 0L || speedMps == null || normalizedHeading == null) {
            remoteFix
        } else {
            val distanceM = speedMps.toDouble() * (elapsedMs.toDouble() / MS_PER_SECOND)
            val headingRad = Math.toRadians(normalizedHeading.toDouble())
            val latRad = Math.toRadians(remoteFix.latitude)
            val deltaLatDeg = Math.toDegrees((distanceM * cos(headingRad)) / EARTH_RADIUS_M)
            val cosLat = cos(latRad).coerceAtLeast(MIN_COS_LAT)
            val deltaLonDeg = Math.toDegrees((distanceM * sin(headingRad)) / (EARTH_RADIUS_M * cosLat))

            val newLat = (remoteFix.latitude + deltaLatDeg).coerceIn(MIN_LAT, MAX_LAT)
            val newLon = (remoteFix.longitude + deltaLonDeg).coerceIn(MIN_LON, MAX_LON)
            remoteFix.copy(latitude = newLat, longitude = newLon)
        }
    }

    private fun buildRawGpsFallback(
        fix: GpsFix,
        target: NavigationTargetPoint?,
        waypoints: List<ComparableWaypoint> = emptyList(),
        confidence: Float = FALLBACK_CONFIDENCE
    ): ReconciledFix {
        val vector = target?.let { computeTargetVector(fix.latitude, fix.longitude, it) }
        return ReconciledFix(
            latitude = fix.latitude,
            longitude = fix.longitude,
            accuracyMeters = fix.horizontalAccuracyM,
            confidenceScore = confidence,
            locationSource = LocationSource.RAW_GPS_FALLBACK,
            comparableWaypoints = waypoints,
            headingToDestinationDeg = vector?.first,
            distanceToDestinationMeters = vector?.second
        )
    }

    private companion object {
        const val MS_PER_SECOND = 1_000.0
        const val MAX_DR_WINDOW_MS = 20_000L
        const val MIN_MOVING_SPEED_MPS = 0.2f
        const val MAX_WALK_SPEED_MPS = 8.0f
        const val MIN_COS_LAT = 1e-6
        const val MIN_LAT = -90.0
        const val MAX_LAT = 90.0
        const val MIN_LON = -180.0
        const val MAX_LON = 180.0
        const val FALLBACK_CONFIDENCE = 0.3f
    }
}

private const val EARTH_RADIUS_M = 6_371_000.0
private const val FULL_CIRCLE_DEG = 360.0
private const val HALF_DIVISOR = 2.0

private fun GpsFix.toAnchoredResolvedLocation(): ResolvedLocation = ResolvedLocation(
    latitude = latitude,
    longitude = longitude,
    confidenceMeters = horizontalAccuracyM.toDouble(),
    latLonDisplay = TelemetryValidators.formatLatLon(latitude, longitude),
    streetAddress = null,
    what3words = null,
    resolutionSource = ResolutionSource.GPS_ANCHORED
)

private fun computeTargetVector(
    originLat: Double,
    originLon: Double,
    target: NavigationTargetPoint
): Pair<Float, Float> {
    val phi1 = Math.toRadians(originLat)
    val phi2 = Math.toRadians(target.latitude)
    val dPhi = Math.toRadians(target.latitude - originLat)
    val dLambda = Math.toRadians(target.longitude - originLon)

    val sinPhi = sin(dPhi / HALF_DIVISOR)
    val sinLambda = sin(dLambda / HALF_DIVISOR)
    val a = (sinPhi * sinPhi + cos(phi1) * cos(phi2) * sinLambda * sinLambda).coerceIn(0.0, 1.0)
    val distM = HALF_DIVISOR * EARTH_RADIUS_M * atan2(sqrt(a), sqrt(1.0 - a))

    val y = sin(dLambda) * cos(phi2)
    val x = cos(phi1) * sin(phi2) - sin(phi1) * cos(phi2) * cos(dLambda)
    val bearingDeg = ((Math.toDegrees(atan2(y, x)) + FULL_CIRCLE_DEG) % FULL_CIRCLE_DEG)
    return bearingDeg.toFloat() to distM.toFloat()
}

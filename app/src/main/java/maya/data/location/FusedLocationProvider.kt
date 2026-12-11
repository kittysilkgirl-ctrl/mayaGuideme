package maya.data.location

import android.Manifest
import android.content.Context
import com.google.android.gms.location.Priority
import kotlin.math.max
import maya.domain.location.LocationProvider
import maya.domain.logging.GuidanceDiagnosticsLogger
import maya.domain.logging.NoOpGuidanceDiagnosticsLogger
import maya.domain.model.GpsFix
import maya.domain.model.GuidanceError
import maya.domain.model.GuidanceResult
import maya.domain.model.TelemetryValidators

/**
 * Indoor-resilient single-shot location provider backed by [LocationClientGateway].
 *
 * Strategy:
 * 1. When fine location permission is granted, attempts a fresh `PRIORITY_HIGH_ACCURACY` GNSS fix.
 * 2. If fine GPS times out or returns null indoors (or only coarse permission is granted),
 *    falls back cleanly to a fresh `PRIORITY_BALANCED_POWER_ACCURACY` Wi-Fi/cell request.
 * 3. If both active requests fail, inspects `lastLocation` and accepts it strictly when fresh
 *    (`fixAgeMs <= maxAgeMs`), rejecting stale fixes so outdated coordinates are never used.
 */
class FusedLocationProvider(
    private val gateway: LocationClientGateway,
    private val diagnosticsLogger: GuidanceDiagnosticsLogger = NoOpGuidanceDiagnosticsLogger
) : LocationProvider {

    constructor(
        context: Context,
        diagnosticsLogger: GuidanceDiagnosticsLogger = NoOpGuidanceDiagnosticsLogger
    ) : this(
        gateway = PlayServicesLocationClientGateway(context.applicationContext),
        diagnosticsLogger = diagnosticsLogger
    )

    /**
     * Checks whether device location services are currently enabled.
     *
     * Verified by:
     * - FusedLocationProviderTest.`returns PermissionDenied or GpsDisabled when unavailable`
     */
    override fun isLocationEnabled(): Boolean = gateway.isLocationServicesEnabled()

    /**
     * Acquires a validated location fix using fine GNSS -> balanced indoor Wi-Fi/cell -> fresh `lastLocation`.
     * Logs sanitized fallback and failure stages to [diagnosticsLogger].
     *
     * Verified by:
     * - FusedLocationProviderTest.`returns fine high accuracy fix when outdoor GNSS succeeds`
     * - FusedLocationProviderTest.`falls back to balanced indoor fix when fine GPS times out`
     * - FusedLocationProviderTest.`uses balanced request directly when only coarse permission is granted`
     * - FusedLocationProviderTest.`recovers from fresh lastLocation when active requests time out`
     * - FusedLocationProviderTest.`rejects stale lastLocation and returns GpsTimeout indoors`
     * - FusedLocationProviderTest.`returns PermissionDenied or GpsDisabled when unavailable`
     */
    override suspend fun getCurrentFix(
        maxAgeMs: Long,
        timeoutMs: Long
    ): GuidanceResult<GpsFix> {
        val hasFine = gateway.hasFineLocationPermission()
        val hasCoarse = gateway.hasCoarseLocationPermission()
        return when {
            !hasFine && !hasCoarse -> {
                val err = GuidanceError.PermissionDenied(setOf(Manifest.permission.ACCESS_FINE_LOCATION))
                diagnosticsLogger.logFailure("gps_permission", err)
                GuidanceResult.Failure(err)
            }
            !gateway.isLocationServicesEnabled() -> {
                diagnosticsLogger.logFailure("gps_service_check", GuidanceError.GpsDisabled)
                GuidanceResult.Failure(GuidanceError.GpsDisabled)
            }
            else -> acquireWithIndoorFallback(hasFine = hasFine, maxAgeMs = maxAgeMs, timeoutMs = timeoutMs)
        }
    }

    /**
     * Runs the active fine -> balanced indoor -> fresh `lastLocation` cascade within [timeoutMs].
     *
     * Verified by:
     * - FusedLocationProviderTest.`falls back to balanced indoor fix when fine GPS times out`
     * - FusedLocationProviderTest.`recovers from fresh lastLocation when active requests time out`
     * - FusedLocationProviderTest.`rejects stale lastLocation and returns GpsTimeout indoors`
     */
    private suspend fun acquireWithIndoorFallback(
        hasFine: Boolean,
        maxAgeMs: Long,
        timeoutMs: Long
    ): GuidanceResult<GpsFix> {
        val perAttemptTimeoutMs = if (hasFine) {
            max(MIN_STEP_TIMEOUT_MS, timeoutMs / 2L)
        } else {
            max(MIN_STEP_TIMEOUT_MS, timeoutMs)
        }

        val fineCandidate = if (hasFine) {
            tryValidatedRequest(Priority.PRIORITY_HIGH_ACCURACY, perAttemptTimeoutMs, maxAgeMs)
        } else {
            null
        }

        if (fineCandidate is GuidanceResult.Success) {
            return fineCandidate
        }

        if (fineCandidate is GuidanceResult.Failure) {
            diagnosticsLogger.logStage("gps_fine_fallback", "falling_back_to_balanced_indoor")
        }

        val balancedCandidate = tryValidatedRequest(
            Priority.PRIORITY_BALANCED_POWER_ACCURACY,
            perAttemptTimeoutMs,
            maxAgeMs
        )
        return when (balancedCandidate) {
            is GuidanceResult.Success -> {
                diagnosticsLogger.logStage("gps_balanced_resolved", "indoor_balanced_fix_acquired")
                balancedCandidate
            }
            is GuidanceResult.Failure -> recoverFromFreshLastLocation(
                maxAgeMs = maxAgeMs,
                primaryFailure = fineCandidate ?: balancedCandidate,
                secondaryFailure = balancedCandidate
            )
        }
    }

    private suspend fun tryValidatedRequest(
        priority: Int,
        timeoutMs: Long,
        maxAgeMs: Long
    ): GuidanceResult<GpsFix> = when (val raw = gateway.requestCurrentLocation(priority, timeoutMs)) {
        is GuidanceResult.Failure -> raw
        is GuidanceResult.Success -> TelemetryValidators.validateGpsFix(raw.value, maxAgeMs)
    }

    private suspend fun recoverFromFreshLastLocation(
        maxAgeMs: Long,
        primaryFailure: GuidanceResult<GpsFix>,
        secondaryFailure: GuidanceResult.Failure
    ): GuidanceResult<GpsFix> {
        val lastFix = gateway.requestLastLocation()
        val validatedLast = lastFix?.let { TelemetryValidators.validateGpsFix(it, maxAgeMs) }
        return if (validatedLast is GuidanceResult.Success) {
            diagnosticsLogger.logStage("gps_last_location_fallback", "fresh_last_location_recovered")
            validatedLast
        } else {
            val finalError = if (
                (primaryFailure as? GuidanceResult.Failure)?.error == GuidanceError.GpsTimeout ||
                secondaryFailure.error == GuidanceError.GpsTimeout
            ) {
                GuidanceError.GpsTimeout
            } else {
                secondaryFailure.error
            }
            diagnosticsLogger.logFailure("gps_all_attempts_failed", finalError)
            GuidanceResult.Failure(finalError)
        }
    }

    private companion object {
        const val MIN_STEP_TIMEOUT_MS = 1_500L
    }
}

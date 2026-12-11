package maya.domain.location

import kotlinx.coroutines.flow.Flow
import maya.domain.model.CellularTelemetry
import maya.domain.model.CompassHeading
import maya.domain.model.GpsFix
import maya.domain.model.GuidanceResult
import maya.domain.model.TelemetryValidators

/**
 * Event-driven GPS provider (zero continuous background polling).
 */
interface LocationProvider {
    /**
     * Checks whether device location services are enabled before attempting a single-shot fix.
     */
    fun isLocationEnabled(): Boolean

    /**
     * Requests a single high-accuracy GPS fix bounded by [timeoutMs] and validated against [maxAgeMs].
     */
    suspend fun getCurrentFix(
        maxAgeMs: Long = TelemetryValidators.DEFAULT_MAX_FIX_AGE_MS,
        timeoutMs: Long = TelemetryValidators.DEFAULT_GPS_TIMEOUT_MS
    ): GuidanceResult<GpsFix>
}

/**
 * Lifecycle-scoped hardware compass/orientation provider.
 */
interface CompassSensorProvider {
    /**
     * Emits normalized compass headings while collected, or [GuidanceResult.Failure]
     * with `SensorUnavailable` when magnetometer/rotation sensors are absent.
     */
    fun observeHeading(): Flow<GuidanceResult<CompassHeading>>
}

/**
 * Best-effort cellular tower scanner (optional payload component per edge contract).
 */
interface CellularTelemetryProvider {
    /**
     * Collects current serving and neighbor cellular tower telemetry within [timeoutMs],
     * returning null when unavailable, unsupported, or timed out.
     */
    suspend fun collectCellularTelemetry(
        timeoutMs: Long = TelemetryValidators.DEFAULT_CELL_TIMEOUT_MS
    ): CellularTelemetry?
}

/**
 * Lightweight network availability check for safe offline UX feedback.
 */
interface NetworkConnectivityProvider {
    /**
     * Returns true if the device currently has an active validated or connected network transport.
     */
    fun isOnline(): Boolean

    /**
     * Returns a short uppercase transport label (`"WIFI"`, `"CELLULAR"`, `"ETHERNET"`, `"OFFLINE"`).
     */
    fun currentTransportType(): String = if (isOnline()) "ONLINE" else "OFFLINE"
}

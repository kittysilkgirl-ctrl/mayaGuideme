package maya.data.location

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationServices
import com.google.android.gms.tasks.CancellationTokenSource
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import maya.domain.model.GpsFix
import maya.domain.model.GuidanceError
import maya.domain.model.GuidanceResult

/**
 * Thin platform seam isolating Play Services [FusedLocationProviderClient] Tasks and
 * Android permission/service checks so [FusedLocationProvider]'s indoor fallback pipeline
 * is 100% unit-testable on the JVM.
 */
interface LocationClientGateway {
    fun hasFineLocationPermission(): Boolean
    fun hasCoarseLocationPermission(): Boolean
    fun isLocationServicesEnabled(): Boolean
    suspend fun requestCurrentLocation(priority: Int, timeoutMs: Long): GuidanceResult<GpsFix>
    suspend fun requestLastLocation(): GpsFix?
}

/**
 * Production [LocationClientGateway] backed by Google Play Services [FusedLocationProviderClient].
 */
class PlayServicesLocationClientGateway(
    context: Context,
    private val fusedClient: FusedLocationProviderClient =
        LocationServices.getFusedLocationProviderClient(context.applicationContext)
) : LocationClientGateway {

    private val appContext = context.applicationContext

    /**
     * Returns true when `ACCESS_FINE_LOCATION` is currently granted.
     *
     * Hardware/UI-verified on Pixel 8 Pro.
     */
    override fun hasFineLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

    /**
     * Returns true when `ACCESS_COARSE_LOCATION` is currently granted.
     *
     * Hardware/UI-verified on Pixel 8 Pro.
     */
    override fun hasCoarseLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

    /**
     * Checks whether device Location Services are enabled via [LocationManager].
     *
     * Hardware/UI-verified on Pixel 8 Pro.
     */
    override fun isLocationServicesEnabled(): Boolean {
        val manager = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        return manager?.isLocationEnabled == true
    }

    /**
     * Requests a fresh single-shot location at [priority] bounded by [timeoutMs],
     * cancelling the Play Services [CancellationTokenSource] on timeout or coroutine cancellation.
     *
     * Hardware/UI-verified on Pixel 8 Pro.
     */
    override suspend fun requestCurrentLocation(
        priority: Int,
        timeoutMs: Long
    ): GuidanceResult<GpsFix> {
        val tokenSource = CancellationTokenSource()
        val result = withTimeoutOrNull(timeoutMs) {
            awaitCurrentLocationTask(priority, tokenSource)
        }
        return if (result == null) {
            tokenSource.cancel()
            GuidanceResult.Failure(GuidanceError.GpsTimeout)
        } else {
            result
        }
    }

    /**
     * Fetches Play Services `lastLocation` bounded by a short timeout, returning null when absent
     * or if location permission was revoked mid-call.
     *
     * Hardware/UI-verified on Pixel 8 Pro.
     */
    override suspend fun requestLastLocation(): GpsFix? = withTimeoutOrNull(LAST_LOCATION_TIMEOUT_MS) {
        awaitLastLocationTask()
    }

    private suspend fun awaitCurrentLocationTask(
        priority: Int,
        tokenSource: CancellationTokenSource
    ): GuidanceResult<GpsFix> = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { tokenSource.cancel() }
        if (!hasFineLocationPermission() && !hasCoarseLocationPermission()) {
            if (continuation.isActive) {
                continuation.resume(
                    GuidanceResult.Failure(
                        GuidanceError.PermissionDenied(setOf(Manifest.permission.ACCESS_FINE_LOCATION))
                    )
                )
            }
            return@suspendCancellableCoroutine
        }
        try {
            fusedClient
                .getCurrentLocation(priority, tokenSource.token)
                .addOnSuccessListener { location ->
                    if (!continuation.isActive) return@addOnSuccessListener
                    val mapped = location?.let { GuidanceResult.Success(it.toDomainFix()) }
                        ?: GuidanceResult.Failure(GuidanceError.GpsUnavailable("Location provider returned null"))
                    continuation.resume(mapped)
                }
                .addOnFailureListener { error ->
                    if (!continuation.isActive) return@addOnFailureListener
                    continuation.resume(
                        GuidanceResult.Failure(
                            GuidanceError.GpsUnavailable(error.message ?: "Location request failed")
                        )
                    )
                }
                .addOnCanceledListener {
                    if (continuation.isActive) {
                        continuation.resume(GuidanceResult.Failure(GuidanceError.GpsTimeout))
                    }
                }
        } catch (_: SecurityException) {
            if (continuation.isActive) {
                continuation.resume(
                    GuidanceResult.Failure(
                        GuidanceError.PermissionDenied(setOf(Manifest.permission.ACCESS_FINE_LOCATION))
                    )
                )
            }
        }
    }

    private suspend fun awaitLastLocationTask(): GpsFix? = suspendCancellableCoroutine { continuation ->
        if (!hasFineLocationPermission() && !hasCoarseLocationPermission()) {
            if (continuation.isActive) continuation.resume(null)
            return@suspendCancellableCoroutine
        }
        try {
            fusedClient.lastLocation
                .addOnSuccessListener { location ->
                    if (continuation.isActive) {
                        continuation.resume(location?.toDomainFix())
                    }
                }
                .addOnFailureListener {
                    if (continuation.isActive) continuation.resume(null)
                }
                .addOnCanceledListener {
                    if (continuation.isActive) continuation.resume(null)
                }
        } catch (_: SecurityException) {
            if (continuation.isActive) continuation.resume(null)
        }
    }

    private fun Location.toDomainFix(): GpsFix {
        val elapsedNanosDelta = (SystemClock.elapsedRealtimeNanos() - elapsedRealtimeNanos).coerceAtLeast(0L)
        val fixAgeMs = TimeUnit.NANOSECONDS.toMillis(elapsedNanosDelta)
        return GpsFix(
            latitude = latitude,
            longitude = longitude,
            altitudeM = if (hasAltitude()) altitude else null,
            horizontalAccuracyM = accuracy,
            bearingDeg = if (hasBearing()) bearing else null,
            speedMps = if (hasSpeed()) speed else null,
            fixAgeMs = fixAgeMs,
            timestampEpochMs = time.takeIf { it > 0L } ?: System.currentTimeMillis()
        )
    }

    private companion object {
        const val LAST_LOCATION_TIMEOUT_MS = 1_000L
    }
}

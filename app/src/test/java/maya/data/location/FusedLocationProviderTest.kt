package maya.data.location

import com.google.android.gms.location.Priority
import kotlinx.coroutines.runBlocking
import maya.domain.logging.GuidanceDiagnosticsLogger
import maya.domain.model.GpsFix
import maya.domain.model.GuidanceError
import maya.domain.model.GuidanceResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TDD unit tests for [FusedLocationProvider] covering outdoor fine GPS, indoor Wi-Fi/cell
 * balanced fallback when fine GPS times out or `lastLocation` is null, coarse-only permission,
 * fresh `lastLocation` recovery, and stale-fix rejection.
 */
class FusedLocationProviderTest {

    @Test
    fun `returns fine high accuracy fix when outdoor GNSS succeeds`() = runBlocking {
        // Given
        val outdoorFix = sampleFix(lat = 51.75200, lon = -1.25770, accuracy = 4.5f)
        val gateway = FakeLocationClientGateway(
            fineResult = GuidanceResult.Success(outdoorFix)
        )
        val provider = FusedLocationProvider(gateway)

        // When
        val result = provider.getCurrentFix()

        // Then
        assertEquals(GuidanceResult.Success(outdoorFix), result)
        assertEquals(listOf(Priority.PRIORITY_HIGH_ACCURACY), gateway.requestedPriorities)
    }

    @Test
    fun `falls back to balanced indoor fix when fine GPS times out`() = runBlocking {
        // Given
        val indoorFix = sampleFix(lat = 51.75210, lon = -1.25780, accuracy = 22.0f)
        val logger = RecordingDiagnosticsLogger()
        val gateway = FakeLocationClientGateway(
            fineResult = GuidanceResult.Failure(GuidanceError.GpsTimeout),
            balancedResult = GuidanceResult.Success(indoorFix),
            lastLocation = null
        )
        val provider = FusedLocationProvider(gateway, logger)

        // When
        val result = provider.getCurrentFix(maxAgeMs = 30_000L, timeoutMs = 5_000L)

        // Then
        assertEquals(GuidanceResult.Success(indoorFix), result)
        assertEquals(
            listOf(Priority.PRIORITY_HIGH_ACCURACY, Priority.PRIORITY_BALANCED_POWER_ACCURACY),
            gateway.requestedPriorities
        )
        assertTrue(logger.stages.any { it.first == "gps_fine_fallback" })
    }

    @Test
    fun `uses balanced request directly when only coarse permission is granted`() = runBlocking {
        // Given
        val coarseFix = sampleFix(lat = 51.75000, lon = -1.25000, accuracy = 80.0f)
        val gateway = FakeLocationClientGateway(
            hasFine = false,
            hasCoarse = true,
            balancedResult = GuidanceResult.Success(coarseFix)
        )
        val provider = FusedLocationProvider(gateway)

        // When
        val result = provider.getCurrentFix()

        // Then
        assertEquals(GuidanceResult.Success(coarseFix), result)
        assertEquals(listOf(Priority.PRIORITY_BALANCED_POWER_ACCURACY), gateway.requestedPriorities)
    }

    @Test
    fun `recovers from fresh lastLocation when active requests time out`() = runBlocking {
        // Given
        val recentLastFix = sampleFix(lat = 51.75220, lon = -1.25790, accuracy = 15.0f, fixAgeMs = 4_000L)
        val gateway = FakeLocationClientGateway(
            fineResult = GuidanceResult.Failure(GuidanceError.GpsTimeout),
            balancedResult = GuidanceResult.Failure(GuidanceError.GpsTimeout),
            lastLocation = recentLastFix
        )
        val provider = FusedLocationProvider(gateway)

        // When
        val result = provider.getCurrentFix(maxAgeMs = 30_000L, timeoutMs = 5_000L)

        // Then
        assertEquals(GuidanceResult.Success(recentLastFix), result)
    }

    @Test
    fun `rejects stale lastLocation and returns GpsTimeout indoors`() = runBlocking {
        // Given
        val staleLastFix = sampleFix(lat = 51.75220, lon = -1.25790, accuracy = 15.0f, fixAgeMs = 95_000L)
        val logger = RecordingDiagnosticsLogger()
        val gateway = FakeLocationClientGateway(
            fineResult = GuidanceResult.Failure(GuidanceError.GpsTimeout),
            balancedResult = GuidanceResult.Failure(GuidanceError.GpsTimeout),
            lastLocation = staleLastFix
        )
        val provider = FusedLocationProvider(gateway, logger)

        // When
        val result = provider.getCurrentFix(maxAgeMs = 30_000L, timeoutMs = 5_000L)

        // Then
        assertEquals(GuidanceResult.Failure(GuidanceError.GpsTimeout), result)
        assertTrue(logger.failures.any { it.second == GuidanceError.GpsTimeout })
    }

    @Test
    fun `returns PermissionDenied or GpsDisabled when unavailable`() = runBlocking {
        // Given
        val noPermProvider = FusedLocationProvider(
            FakeLocationClientGateway(hasFine = false, hasCoarse = false)
        )
        val disabledProvider = FusedLocationProvider(
            FakeLocationClientGateway(enabled = false)
        )

        // When
        val permResult = noPermProvider.getCurrentFix()
        val disabledResult = disabledProvider.getCurrentFix()

        // Then
        assertTrue((permResult as GuidanceResult.Failure).error is GuidanceError.PermissionDenied)
        assertEquals(GuidanceResult.Failure(GuidanceError.GpsDisabled), disabledResult)
    }

    private fun sampleFix(
        lat: Double,
        lon: Double,
        accuracy: Float,
        fixAgeMs: Long = 250L
    ) = GpsFix(
        latitude = lat,
        longitude = lon,
        horizontalAccuracyM = accuracy,
        fixAgeMs = fixAgeMs,
        timestampEpochMs = 1_700_000_000_000L
    )

    private class FakeLocationClientGateway(
        private val hasFine: Boolean = true,
        private val hasCoarse: Boolean = true,
        private val enabled: Boolean = true,
        private val fineResult: GuidanceResult<GpsFix> = GuidanceResult.Failure(GuidanceError.GpsTimeout),
        private val balancedResult: GuidanceResult<GpsFix> = GuidanceResult.Failure(GuidanceError.GpsTimeout),
        private val lastLocation: GpsFix? = null
    ) : LocationClientGateway {
        val requestedPriorities = mutableListOf<Int>()

        override fun hasFineLocationPermission(): Boolean = hasFine
        override fun hasCoarseLocationPermission(): Boolean = hasCoarse
        override fun isLocationServicesEnabled(): Boolean = enabled

        override suspend fun requestCurrentLocation(
            priority: Int,
            timeoutMs: Long
        ): GuidanceResult<GpsFix> {
            requestedPriorities += priority
            return if (priority == Priority.PRIORITY_HIGH_ACCURACY) fineResult else balancedResult
        }

        override suspend fun requestLastLocation(): GpsFix? = lastLocation
    }

    private class RecordingDiagnosticsLogger : GuidanceDiagnosticsLogger {
        val stages = mutableListOf<Pair<String, String>>()
        val failures = mutableListOf<Pair<String, GuidanceError>>()

        override fun logStage(stage: String, detail: String) {
            stages += stage to detail
        }

        override fun logFailure(stage: String, error: GuidanceError) {
            failures += stage to error
        }
    }
}

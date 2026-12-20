package maya.domain.share

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import maya.domain.location.LocationProvider
import maya.domain.model.GpsFix
import maya.domain.model.GuidanceError
import maya.domain.model.GuidanceResult
import maya.domain.reconcile.ComparableWaypoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM unit tests for [BuildLocationSharePayloadUseCase] mapped 1:1 to Section 2.C of
 * `DEC-009` / Spec `DEC-005` (`share-location-sms.yaml`, `share-location-mms.yaml`, `share-location-email.yaml`).
 */
class BuildLocationSharePayloadUseCaseTest {

    @Test
    fun `assembles full telemetry summary with GPS accuracy compass what3words OSM link and nearby POIs`() =
        runBlocking {
            val useCase = BuildLocationSharePayloadUseCase(
                locationProvider = FakeShareLocationProvider(
                    fixResult = GuidanceResult.Success(sampleGpsFix(51.7534, -1.2540, 4.2f))
                )
            )

            val text = useCase.execute(
                LocationShareTelemetrySnapshot(
                    hasLocationPermission = true,
                    isOffline = false,
                    compassHeadingDegrees = 135f,
                    what3words = "filled.count.soap",
                    matchedLandmarkName = "Radcliffe Camera",
                    streetAddress = "Radcliffe Square, Oxford",
                    nearbyWaypoints = listOf(
                        ComparableWaypoint("Bodleian Library", "library", 51.7540, -1.2545, 34f, 340f)
                    )
                )
            )

            assertTrue(text.contains("Maya Guide Me — Location Share"))
            assertTrue(text.contains("GPS: 51.753400, -1.254000 (±4.2 m)"))
            assertTrue(text.contains("Compass: 135° SE"))
            assertTrue(text.contains("what3words: ///filled.count.soap"))
            assertTrue(
                text.contains(
                    "Map: https://www.openstreetmap.org/?mlat=51.753400&mlon=-1.254000#map=18/51.753400/-1.254000"
                )
            )
            assertTrue(
                text.contains("Nearby: Radcliffe Camera · Radcliffe Square, Oxford · Bodleian Library (34m)")
            )
        }

    @Test
    fun `offline or partial telemetry labels missing what3words and nearby POIs cleanly without crashing`() =
        runBlocking {
            val useCase = BuildLocationSharePayloadUseCase(
                locationProvider = FakeShareLocationProvider(
                    fixResult = GuidanceResult.Failure(GuidanceError.GpsUnavailable("No satellite lock"))
                )
            )

            val text = useCase.execute(
                LocationShareTelemetrySnapshot(
                    hasLocationPermission = true,
                    isOffline = true,
                    cachedLatitude = 51.5007,
                    cachedLongitude = -0.1246,
                    cachedAccuracyMeters = 12.0f,
                    compassHeadingDegrees = null,
                    what3words = null,
                    nearbyWaypoints = emptyList()
                )
            )

            assertTrue(text.contains("GPS: 51.500700, -0.124600 (±12.0 m)"))
            assertTrue(text.contains("Compass: unavailable"))
            assertTrue(text.contains("what3words: unavailable offline"))
            assertTrue(text.contains("Map: https://www.openstreetmap.org/?mlat=51.500700&mlon=-0.124600"))
            assertTrue(text.contains("Nearby: unavailable offline"))
        }

    @Test
    fun `enforces strict max 4000ms GPS timeout and reports GPS unavailable while preserving compass heading`() =
        runBlocking {
            assertEquals(4_000L, BuildLocationSharePayloadUseCase.MAX_GPS_FETCH_TIMEOUT_MS)
            var observedProviderTimeoutMs = -1L
            val slowProvider = object : LocationProvider {
                override fun isLocationEnabled(): Boolean = true

                override suspend fun getCurrentFix(maxAgeMs: Long, timeoutMs: Long): GuidanceResult<GpsFix> {
                    observedProviderTimeoutMs = timeoutMs
                    delay(400L)
                    return GuidanceResult.Success(sampleGpsFix(51.0, -1.0, 5f))
                }
            }
            val useCase = BuildLocationSharePayloadUseCase(
                locationProvider = slowProvider,
                gpsTimeoutMs = 60L
            )

            val text = useCase.execute(
                LocationShareTelemetrySnapshot(
                    hasLocationPermission = true,
                    isOffline = false,
                    compassHeadingDegrees = 270f
                )
            )

            assertEquals(60L, observedProviderTimeoutMs)
            assertTrue(text.contains("GPS: unavailable"))
            assertTrue(text.contains("Compass: 270° W"))
            assertTrue(text.contains("what3words: unavailable"))
            assertTrue(text.contains("Map: unavailable"))
            assertTrue(text.contains("Nearby: unavailable"))
        }

    @Test
    fun `clamps excessive timeout configuration strictly to 4000ms upper bound`() = runBlocking {
        var observedProviderTimeoutMs = -1L
        val fastProvider = object : LocationProvider {
            override fun isLocationEnabled(): Boolean = true
            override suspend fun getCurrentFix(maxAgeMs: Long, timeoutMs: Long): GuidanceResult<GpsFix> {
                observedProviderTimeoutMs = timeoutMs
                return GuidanceResult.Failure(GuidanceError.GpsTimeout)
            }
        }
        val useCase = BuildLocationSharePayloadUseCase(
            locationProvider = fastProvider,
            gpsTimeoutMs = 99_000L
        )

        val text = useCase.execute(
            LocationShareTelemetrySnapshot(hasLocationPermission = true, isOffline = false)
        )

        assertEquals(4_000L, observedProviderTimeoutMs)
        assertTrue(text.contains("GPS: unavailable"))
    }

    @Test
    fun `revoked location permission skips GPS provider and degrades to GPS unavailable cleanly`() =
        runBlocking {
            var providerQueried = false
            val guardedProvider = object : LocationProvider {
                override fun isLocationEnabled(): Boolean = true

                override suspend fun getCurrentFix(maxAgeMs: Long, timeoutMs: Long): GuidanceResult<GpsFix> {
                    providerQueried = true
                    throw SecurityException("Location permission revoked")
                }
            }
            val useCase = BuildLocationSharePayloadUseCase(locationProvider = guardedProvider)

            val text = useCase.execute(
                LocationShareTelemetrySnapshot(
                    hasLocationPermission = false,
                    isOffline = false,
                    compassHeadingDegrees = 0f
                )
            )

            assertFalse(providerQueried)
            assertTrue(text.contains("GPS: unavailable"))
            assertTrue(text.contains("Compass: 0° N"))
        }

    @Test
    fun `applies accuracy gating to what3words when GPS accuracy exceeds 25 metres`() = runBlocking {
        val useCase = BuildLocationSharePayloadUseCase(
            locationProvider = FakeShareLocationProvider(
                fixResult = GuidanceResult.Success(sampleGpsFix(51.7534, -1.2540, 38f))
            )
        )

        val text = useCase.execute(
            LocationShareTelemetrySnapshot(
                hasLocationPermission = true,
                isOffline = false,
                what3words = "filled.count.soap"
            )
        )

        assertTrue(text.contains("what3words: withheld (GPS ±38 m > 25 m)"))
    }

    private fun sampleGpsFix(lat: Double, lon: Double, accMeters: Float): GpsFix =
        GpsFix(lat, lon, null, accMeters, null, 100L, 1_700_000_000_000L)

    private class FakeShareLocationProvider(
        private val fixResult: GuidanceResult<GpsFix>,
        private val enabled: Boolean = true
    ) : LocationProvider {
        override fun isLocationEnabled(): Boolean = enabled

        override suspend fun getCurrentFix(maxAgeMs: Long, timeoutMs: Long): GuidanceResult<GpsFix> = fixResult
    }
}

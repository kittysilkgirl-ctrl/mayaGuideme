package maya.domain.usecase

import java.io.IOException
import kotlinx.coroutines.runBlocking
import maya.domain.location.CellularTelemetryProvider
import maya.domain.location.LocationProvider
import maya.domain.location.NetworkConnectivityProvider
import maya.domain.model.CellularTelemetry
import maya.domain.model.CompassAccuracy
import maya.domain.model.CompassHeading
import maya.domain.model.GpsFix
import maya.domain.model.GuidanceResult
import maya.domain.reconcile.ComparableWaypoint
import maya.domain.reconcile.LocationSource
import maya.domain.reconcile.NavigationTargetPoint
import maya.domain.reconcile.ReconciledFix
import maya.domain.reconcile.SpatialReconciliationRepository
import maya.domain.reconcile.SpatialSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [ReconcileLocationUseCase] covering no-photo reconciliation,
 * dead-reckoning delta compensation, and automatic `RAW_GPS_FALLBACK`.
 */
class ReconcileLocationUseCaseTest {

    @Test
    fun `no-photo snapshot reconciles hosted fix and comparable waypoints`() = runBlocking {
        var capturedSnapshot: SpatialSnapshot? = null
        val waypoints = listOf(
            ComparableWaypoint("Radcliffe Camera", "historic", 51.7534, -1.2540, 38f, 15f)
        )
        val repository = SpatialReconciliationRepository { snapshot ->
            capturedSnapshot = snapshot
            Result.success(
                ReconciledFix(
                    latitude = 51.7531,
                    longitude = -1.2541,
                    accuracyMeters = 4.2f,
                    confidenceScore = 0.86f,
                    locationSource = LocationSource.HOSTED_RECONCILED,
                    comparableWaypoints = waypoints,
                    headingToDestinationDeg = null,
                    distanceToDestinationMeters = null
                )
            )
        }

        val useCase = createUseCase(repository = repository)
        val result = useCase.execute(
            ReconcileInput(
                consentGranted = true,
                imageBase64 = null,
                orientation = CompassHeading(18f, CompassAccuracy.HIGH, pitchDegrees = -2f, rollDegrees = 1f)
            )
        )

        assertTrue(result is GuidanceResult.Success)
        val fix = (result as GuidanceResult.Success).value
        assertNull(capturedSnapshot?.image768HighpassBase64)
        assertEquals(LocationSource.HOSTED_RECONCILED, fix.locationSource)
        assertEquals(0.86f, fix.confidenceScore, 1e-4f)
        assertEquals(1, fix.comparableWaypoints.size)
        assertEquals("Radcliffe Camera", fix.comparableWaypoints.first().name)
    }

    @Test
    fun `applies dead-reckoning delta compensation from capture_epoch_ms`() = runBlocking {
        var nowMs = 1_700_000_000_000L
        val repository = SpatialReconciliationRepository {
            // Simulate 3.0 seconds of round-trip latency before server response returns
            nowMs += 3_000L
            Result.success(
                ReconciledFix(
                    latitude = 51.500000,
                    longitude = -0.120000,
                    accuracyMeters = 5f,
                    confidenceScore = 0.90f,
                    locationSource = LocationSource.HOSTED_RECONCILED,
                    comparableWaypoints = emptyList(),
                    headingToDestinationDeg = null,
                    distanceToDestinationMeters = null
                )
            )
        }

        val useCase = createUseCase(
            repository = repository,
            clockEpochMs = { nowMs }
        )

        // Walking due North (heading 0 deg) at 2.0 m/s for 3.0s => ~6.0m north (~+0.000054 deg latitude)
        val result = useCase.execute(
            ReconcileInput(
                consentGranted = true,
                imageBase64 = "dGVzdA==",
                orientation = CompassHeading(0f, CompassAccuracy.HIGH),
                latestMotionProvider = { MotionSample(speedMps = 2.0f, headingDegrees = 0f) }
            )
        )

        val fix = (result as GuidanceResult.Success).value
        assertEquals(LocationSource.HOSTED_RECONCILED, fix.locationSource)
        assertTrue("Expected latitude to advance north via dead reckoning", fix.latitude > 51.500040)
        assertEquals(-0.120000, fix.longitude, 1e-6)
    }

    @Test
    fun `network or HTTP failure degrades cleanly to RAW_GPS_FALLBACK`() = runBlocking {
        val failingRepository = SpatialReconciliationRepository {
            Result.failure(IOException("HTTP 503 Service Unavailable"))
        }
        val latestLocalFix = GpsFix(51.7525, -1.2570, null, 9.5f, null, 50L, 1_700_000_002_000L, 1.0f)
        var callCount = 0
        val locationProvider = object : LocationProvider {
            override fun isLocationEnabled(): Boolean = true
            override suspend fun getCurrentFix(maxAgeMs: Long, timeoutMs: Long): GuidanceResult<GpsFix> {
                callCount++
                return if (callCount == 1) {
                    GuidanceResult.Success(
                        GpsFix(51.7520, -1.2577, null, 11f, null, 80L, 1_700_000_000_000L, 1.0f)
                    )
                } else {
                    GuidanceResult.Success(latestLocalFix)
                }
            }
        }

        val useCase = createUseCase(
            repository = failingRepository,
            locationProvider = locationProvider
        )
        val result = useCase.execute(
            ReconcileInput(
                consentGranted = true,
                imageBase64 = null,
                navigationTarget = NavigationTargetPoint(51.7540, -1.2570, "Broad Street")
            )
        )

        val fix = (result as GuidanceResult.Success).value
        assertEquals(LocationSource.RAW_GPS_FALLBACK, fix.locationSource)
        assertEquals(51.7525, fix.latitude, 1e-6)
        assertEquals(-1.2570, fix.longitude, 1e-6)
        assertTrue((fix.distanceToDestinationMeters ?: 0f) > 100f)
    }

    @Test
    fun `offline connectivity skips remote call and emits RAW_GPS_FALLBACK`() = runBlocking {
        var remoteCalled = false
        val repository = SpatialReconciliationRepository {
            remoteCalled = true
            Result.failure(IOException("Should not be called"))
        }
        val useCase = createUseCase(
            repository = repository,
            isOnline = false
        )

        val result = useCase.execute(ReconcileInput(consentGranted = true, imageBase64 = null))

        val fix = (result as GuidanceResult.Success).value
        assertEquals(false, remoteCalled)
        assertEquals(LocationSource.RAW_GPS_FALLBACK, fix.locationSource)
        assertEquals(51.7520, fix.latitude, 1e-6)
    }

    @Test
    fun `server fallback_to_raw_gps uses latest local GPS fix`() = runBlocking {
        val repository = SpatialReconciliationRepository {
            Result.success(
                ReconciledFix(
                    latitude = 51.7520,
                    longitude = -1.2577,
                    accuracyMeters = 12f,
                    confidenceScore = 0.25f,
                    locationSource = LocationSource.RAW_GPS_FALLBACK,
                    comparableWaypoints = listOf(
                        ComparableWaypoint("Carfax Tower", "historic", 51.7520, -1.2579, 18f, 270f)
                    ),
                    headingToDestinationDeg = null,
                    distanceToDestinationMeters = null
                )
            )
        }
        val refreshedGps = GpsFix(51.7522, -1.2575, null, 7f, null, 40L, 1_700_000_001_000L)
        var calls = 0
        val useCase = createUseCase(
            repository = repository,
            locationProvider = object : LocationProvider {
                override fun isLocationEnabled(): Boolean = true
                override suspend fun getCurrentFix(maxAgeMs: Long, timeoutMs: Long): GuidanceResult<GpsFix> {
                    calls++
                    return if (calls == 1) {
                        GuidanceResult.Success(
                            GpsFix(51.7520, -1.2577, null, 12f, null, 90L, 1_700_000_000_000L)
                        )
                    } else {
                        GuidanceResult.Success(refreshedGps)
                    }
                }
            }
        )

        val result = useCase.execute(ReconcileInput(consentGranted = true))
        val fix = (result as GuidanceResult.Success).value

        assertEquals(LocationSource.RAW_GPS_FALLBACK, fix.locationSource)
        assertEquals(51.7522, fix.latitude, 1e-6)
        assertEquals(1, fix.comparableWaypoints.size)
        assertEquals(false, fix.visualFrameSubmitted)
    }

    @Test
    fun `ReconcileInput toString redacts what3wordsApiKey and raw imageBase64`() {
        val populated = ReconcileInput(
            consentGranted = true,
            imageBase64 = "SENSITIVE_BASE64_PAYLOAD_BYTES",
            what3wordsApiKey = "w3w-super-secret-key"
        )
        val rendered = populated.toString()
        assertTrue(rendered.contains("what3wordsApiKey=<redacted>"))
        assertTrue(rendered.contains("imageBase64=<30 chars>"))
        assertEquals(false, rendered.contains("w3w-super-secret-key"))
        assertEquals(false, rendered.contains("SENSITIVE_BASE64_PAYLOAD_BYTES"))

        val empty = ReconcileInput(consentGranted = true, imageBase64 = null, what3wordsApiKey = "  ")
        assertTrue(empty.toString().contains("what3wordsApiKey=<none>"))
        assertTrue(empty.toString().contains("imageBase64=<0 chars>"))
    }

    @Test
    fun `what3words skips without consent and enriches post-dead-reckoning coordinates`() =
        runBlocking {
            var nowMs = 1_700_000_000_000L
            var w3wLat: Double? = null
            var w3wLon: Double? = null
            var w3wCalls = 0
            val repository = SpatialReconciliationRepository {
                nowMs += 3_000L
                Result.success(
                    ReconciledFix(
                        latitude = 51.500000,
                        longitude = -0.120000,
                        accuracyMeters = 4f,
                        confidenceScore = 0.88f,
                        locationSource = LocationSource.HOSTED_RECONCILED
                    )
                )
            }
            val useCase = createUseCase(
                repository = repository,
                clockEpochMs = { nowMs },
                what3WordsResolver = { lat, lon, _ ->
                    w3wCalls++
                    w3wLat = lat
                    w3wLon = lon
                    "///filled.count.soap"
                }
            )

            val denied = useCase.execute(
                ReconcileInput(consentGranted = false, what3wordsApiKey = "w3w-key")
            )
            assertTrue(denied is GuidanceResult.Failure)
            assertEquals(0, w3wCalls)

            val noPhotoResult = useCase.execute(
                ReconcileInput(
                    consentGranted = true,
                    imageBase64 = null,
                    what3wordsApiKey = "w3w-key",
                    latestMotionProvider = { MotionSample(speedMps = 2.0f, headingDegrees = 0f) }
                )
            )
            val noPhotoFix = (noPhotoResult as GuidanceResult.Success).value
            assertEquals(1, w3wCalls)
            assertEquals(noPhotoFix.latitude, w3wLat ?: 0.0, 1e-9)
            assertEquals(noPhotoFix.longitude, w3wLon ?: 0.0, 1e-9)
            assertTrue("Expected post-DR latitude > 51.500040", (w3wLat ?: 0.0) > 51.500040)
            assertEquals("///filled.count.soap", noPhotoFix.what3words)
            assertEquals(false, noPhotoFix.visualFrameSubmitted)
        }

    @Test
    fun `photo reconciliation requires server visualFrameUsed attestation`() =
        runBlocking {
            var serverVisualAttested = false
            val repository = SpatialReconciliationRepository {
                Result.success(
                    ReconciledFix(
                        latitude = 51.500000,
                        longitude = -0.120000,
                        accuracyMeters = 4f,
                        confidenceScore = 0.88f,
                        locationSource = LocationSource.HOSTED_RECONCILED,
                        visualFrameUsed = serverVisualAttested
                    )
                )
            }
            val nullW3wUseCase = createUseCase(
                repository = repository,
                what3WordsResolver = { _, _, _ -> null }
            )

            // Even when client uploads imageBase64, unattested response stays GPS_AND_OSM_ONLY
            val unattestedFix = (nullW3wUseCase.execute(
                ReconcileInput(
                    consentGranted = true,
                    imageBase64 = "dGVzdA==",
                    what3wordsApiKey = "w3w-key"
                )
            ) as GuidanceResult.Success).value
            assertEquals(LocationSource.HOSTED_RECONCILED, unattestedFix.locationSource)
            assertEquals(false, unattestedFix.visualFrameUsed)
            assertEquals(false, unattestedFix.visualFrameSubmitted)

            // When server attests visualFrameUsed = true, client marks VISUAL_AND_OSM
            serverVisualAttested = true
            val photoResult = nullW3wUseCase.execute(
                ReconcileInput(
                    consentGranted = true,
                    imageBase64 = "dGVzdA==",
                    what3wordsApiKey = "w3w-key"
                )
            )
            val photoFix = (photoResult as GuidanceResult.Success).value
            assertEquals(LocationSource.HOSTED_RECONCILED, photoFix.locationSource)
            assertNull(photoFix.what3words)
            assertEquals(true, photoFix.visualFrameUsed)
            assertEquals(true, photoFix.visualFrameSubmitted)
        }

    /**
     * Requirement: pre-launch-free-keys-byok-and-release-branch / Scenario 6
     * (local_byok_fallback_seam: Gemini 429 invokes local BYOK HttpWhat3WordsResolver on verified GPS,
     * while HTTP 200 with server quota_status never double-calls on-device w3w).
     */
    @Test
    fun `Scenario 6 Gemini 429 invokes local BYOK w3w fallback while HTTP 200 avoids double w3w`() =
        runBlocking {
            // Given
            var localW3wCalls = 0
            var shouldReturn429 = false
            val repository = SpatialReconciliationRepository {
                if (shouldReturn429) Result.failure(sharedGemini429Exception())
                else Result.success(hostedW3wExhaustedFix())
            }
            val useCase = createUseCase(
                repository = repository,
                what3WordsResolver = { _, _, _ ->
                    localW3wCalls++
                    "///local.byok.words"
                }
            )

            // When: HTTP 200 returned from maya-spatial-edge with server quota_status
            val hosted200 = (useCase.execute(
                ReconcileInput(consentGranted = true, what3wordsApiKey = "w3wUserKey456")
            ) as GuidanceResult.Success).value

            // Then: server quota_status is authoritative (0 redundant on-device w3w calls)
            assertEquals(0, localW3wCalls)
            assertNull(hosted200.what3words)

            // When: maya-spatial-edge returns HTTP 429 on GEMINI_SPATIAL and local BYOK w3w exists
            shouldReturn429 = true
            val fallback429 = (useCase.execute(
                ReconcileInput(consentGranted = true, what3wordsApiKey = "w3wUserKey456")
            ) as GuidanceResult.Success).value

            // Then: anchors to RAW_GPS_FALLBACK and resolves ///local.byok.words via local seam
            assertEquals(1, localW3wCalls)
            assertEquals(LocationSource.RAW_GPS_FALLBACK, fallback429.locationSource)
            assertEquals("///local.byok.words", fallback429.what3words)
            assertEquals(
                maya.domain.reconcile.SpatialQuotaErrorCode.SHARED_QUOTA_EXHAUSTED,
                fallback429.quotaFailure?.errorCode
            )
        }

    private fun sharedGemini429Exception() = maya.domain.reconcile.SpatialQuotaException(
        maya.domain.reconcile.SpatialQuotaFailure(
            httpStatus = 429,
            errorCode = maya.domain.reconcile.SpatialQuotaErrorCode.SHARED_QUOTA_EXHAUSTED,
            exhaustedService = maya.domain.quota.QuotaChannel.GEMINI_SPATIAL,
            exhaustedScope = maya.domain.quota.QuotaScope.SHARED_FREE_TIER,
            retryable = false,
            resupplyWindowHours = 24
        )
    )

    private fun hostedW3wExhaustedFix() = ReconciledFix(
        latitude = 51.7520,
        longitude = -1.2577,
        accuracyMeters = 4f,
        confidenceScore = 0.91f,
        locationSource = LocationSource.HOSTED_RECONCILED,
        streetAddress = "Broad Street, Oxford",
        what3words = null,
        quotaStatus = maya.domain.reconcile.SpatialQuotaStatus(
            geminiExhausted = false,
            what3wordsExhausted = true,
            exhaustedScope = maya.domain.quota.QuotaScope.SHARED_FREE_TIER,
            what3wordsErrorReason = maya.domain.reconcile.What3WordsErrorReason.QUOTA_EXCEEDED
        )
    )

    private fun createUseCase(
        repository: SpatialReconciliationRepository,
        locationProvider: LocationProvider = object : LocationProvider {
            override fun isLocationEnabled(): Boolean = true
            override suspend fun getCurrentFix(maxAgeMs: Long, timeoutMs: Long): GuidanceResult<GpsFix> =
                GuidanceResult.Success(
                    GpsFix(51.7520, -1.2577, 62.0, 6f, 0f, 100L, 1_700_000_000_000L, 0f)
                )
        },
        isOnline: Boolean = true,
        clockEpochMs: () -> Long = { 1_700_000_000_000L },
        what3WordsResolver: maya.domain.location.What3WordsResolver =
            maya.domain.location.NoOpWhat3WordsResolver
    ): ReconcileLocationUseCase = ReconcileLocationUseCase(
        repository = repository,
        locationProvider = locationProvider,
        cellularProvider = object : CellularTelemetryProvider {
            override suspend fun collectCellularTelemetry(timeoutMs: Long): CellularTelemetry? = null
        },
        networkProvider = object : NetworkConnectivityProvider {
            override fun isOnline(): Boolean = isOnline
            override fun currentTransportType(): String = if (isOnline) "WIFI" else "OFFLINE"
        },
        options = ReconcileRuntimeOptions(
            what3WordsResolver = what3WordsResolver,
            clockEpochMs = clockEpochMs
        )
    )
}

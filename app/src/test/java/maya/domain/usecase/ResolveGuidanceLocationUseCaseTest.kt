package maya.domain.usecase

import kotlinx.coroutines.runBlocking
import maya.domain.edge.AtomicLocationPayload
import maya.domain.edge.LocalGpsAnchoredEdgeClient
import maya.domain.edge.SpatialEdgeClient
import maya.domain.image.EncodedSpatialImage
import maya.domain.location.CellularTelemetryProvider
import maya.domain.location.LocationProvider
import maya.domain.model.CellRadioType
import maya.domain.model.CellTowerSample
import maya.domain.model.CellularTelemetry
import maya.domain.model.GpsFix
import maya.domain.model.GuidanceError
import maya.domain.model.GuidanceResult
import maya.domain.model.ResolutionSource
import maya.domain.model.ResolvedLocation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BDD/TDD tests for [ResolveGuidanceLocationUseCase] covering consent gating,
 * immediate GPS map anchoring, atomic GPS+image enforcement, optional cellular omission,
 * and HTTP 429 propagation.
 */
class ResolveGuidanceLocationUseCaseTest {

    @Test
    fun `blocks execution when consent is false`() = runBlocking {
        // Given
        var locationCalled = false
        var edgeCalled = false
        val useCase = ResolveGuidanceLocationUseCase(
            locationProvider = FakeLocationProvider {
                locationCalled = true
                GuidanceResult.Success(validFix())
            },
            cellularProvider = FakeCellularProvider(null),
            edgeClient = RecordingEdgeClient {
                edgeCalled = true
                GuidanceResult.Failure(GuidanceError.ConsentRequired)
            }
        )

        // When
        val result = useCase.execute(
            image = validImage(),
            consentGranted = false,
            geminiApiKey = null,
            what3wordsApiKey = null
        )

        // Then
        assertEquals(GuidanceResult.Failure(GuidanceError.ConsentRequired), result)
        assertFalse(locationCalled)
        assertFalse(edgeCalled)
    }

    @Test
    fun `acquireGpsAnchor resolves immediate GPS anchor or blocks without consent`() = runBlocking {
        // Given
        var locationCalls = 0
        val useCase = ResolveGuidanceLocationUseCase(
            locationProvider = FakeLocationProvider {
                locationCalls++
                GuidanceResult.Success(validFix())
            },
            cellularProvider = FakeCellularProvider(null),
            edgeClient = LocalGpsAnchoredEdgeClient()
        )

        // When
        val blocked = useCase.acquireGpsAnchor(consentGranted = false)
        val allowed = useCase.acquireGpsAnchor(consentGranted = true)

        // Then
        assertEquals(GuidanceResult.Failure(GuidanceError.ConsentRequired), blocked)
        assertEquals(1, locationCalls)
        assertTrue(allowed is GuidanceResult.Success)
        val anchor = (allowed as GuidanceResult.Success<ResolvedLocation>).value
        assertEquals("51.75200, -1.25770", anchor.latLonDisplay)
        assertEquals(ResolutionSource.GPS_ANCHORED, anchor.resolutionSource)
    }

    @Test
    fun `emits onGpsAnchored immediately before edge client resolves`() = runBlocking {
        // Given
        val events = mutableListOf<String>()
        val useCase = ResolveGuidanceLocationUseCase(
            locationProvider = FakeLocationProvider { GuidanceResult.Success(validFix()) },
            cellularProvider = FakeCellularProvider(null),
            edgeClient = RecordingEdgeClient {
                events += "edge_called"
                GuidanceResult.Failure(
                    GuidanceError.ApiKeyRejected(
                        httpStatus = 403,
                        host = "aiplatform.googleapis.com",
                        googleStatus = "PERMISSION_DENIED",
                        googleReason = "API_KEY_SERVICE_BLOCKED"
                    )
                )
            }
        )

        // When
        var anchoredLocation: ResolvedLocation? = null
        val result = useCase.execute(
            image = validImage(),
            consentGranted = true,
            geminiApiKey = "vtx-stub-test-key",
            what3wordsApiKey = null,
            onGpsAnchored = { loc ->
                events += "gps_anchored"
                anchoredLocation = loc
            }
        )

        // Then
        assertEquals(listOf("gps_anchored", "edge_called"), events)
        assertNotNull(anchoredLocation)
        assertEquals(51.75200, anchoredLocation?.latitude ?: 0.0, 0.00001)
        assertTrue(result is GuidanceResult.Failure)
    }

    @Test
    fun `assembles atomic payload with GPS image and cellular`() = runBlocking {
        // Given
        val cell = CellularTelemetry(
            operatorMcc = "234",
            operatorMnc = "15",
            servingCell = CellTowerSample(CellRadioType.NR, "234", "15", 1, 123L, 5, -80)
        )
        var capturedPayload: AtomicLocationPayload? = null
        val delegate = LocalGpsAnchoredEdgeClient()
        val useCase = ResolveGuidanceLocationUseCase(
            locationProvider = FakeLocationProvider { GuidanceResult.Success(validFix()) },
            cellularProvider = FakeCellularProvider(cell),
            edgeClient = RecordingEdgeClient { payload ->
                capturedPayload = payload
                delegate.resolveLocation(payload, null, null, true)
            }
        )

        // When
        val result = useCase.execute(validImage(), consentGranted = true, geminiApiKey = null, what3wordsApiKey = null)

        // Then
        assertTrue(result is GuidanceResult.Success)
        assertNotNull(capturedPayload?.cellular)
        assertEquals(51.75200, (result as GuidanceResult.Success<ResolvedLocation>).value.latitude, 0.00001)
    }

    @Test
    fun `omits cellular when unavailable and still resolves`() = runBlocking {
        // Given
        var capturedPayload: AtomicLocationPayload? = null
        val delegate = LocalGpsAnchoredEdgeClient()
        val useCase = ResolveGuidanceLocationUseCase(
            locationProvider = FakeLocationProvider { GuidanceResult.Success(validFix()) },
            cellularProvider = FakeCellularProvider(null),
            edgeClient = RecordingEdgeClient { payload ->
                capturedPayload = payload
                delegate.resolveLocation(payload, null, null, true)
            }
        )

        // When
        val result = useCase.execute(validImage(), consentGranted = true, geminiApiKey = null, what3wordsApiKey = null)

        // Then
        assertTrue(result is GuidanceResult.Success)
        assertNull(capturedPayload?.cellular)
    }

    @Test
    fun `does not call edge client when GPS fails`() = runBlocking {
        // Given
        var edgeCalled = false
        val useCase = ResolveGuidanceLocationUseCase(
            locationProvider = FakeLocationProvider { GuidanceResult.Failure(GuidanceError.GpsTimeout) },
            cellularProvider = FakeCellularProvider(null),
            edgeClient = RecordingEdgeClient {
                edgeCalled = true
                GuidanceResult.Failure(GuidanceError.GpsTimeout)
            }
        )

        // When
        val result = useCase.execute(validImage(), consentGranted = true, geminiApiKey = null, what3wordsApiKey = null)

        // Then
        assertEquals(GuidanceResult.Failure(GuidanceError.GpsTimeout), result)
        assertFalse(edgeCalled)
    }

    @Test
    fun `does not call edge client when GPS is disabled`() = runBlocking {
        // Given
        var edgeCalled = false
        val useCase = ResolveGuidanceLocationUseCase(
            locationProvider = FakeLocationProvider(enabled = false) { GuidanceResult.Success(validFix()) },
            cellularProvider = FakeCellularProvider(null),
            edgeClient = RecordingEdgeClient {
                edgeCalled = true
                GuidanceResult.Failure(GuidanceError.GpsDisabled)
            }
        )

        // When
        val result = useCase.execute(validImage(), consentGranted = true, geminiApiKey = null, what3wordsApiKey = null)

        // Then
        assertEquals(GuidanceResult.Failure(GuidanceError.GpsDisabled), result)
        assertFalse(edgeCalled)
    }

    @Test
    fun `propagates EdgeQuotaExceeded for HTTP 429 handling`() = runBlocking {
        // Given
        val quotaUrl = "https://aistudio.google.com/apikey"
        val useCase = ResolveGuidanceLocationUseCase(
            locationProvider = FakeLocationProvider { GuidanceResult.Success(validFix()) },
            cellularProvider = FakeCellularProvider(null),
            edgeClient = RecordingEdgeClient {
                GuidanceResult.Failure(GuidanceError.EdgeQuotaExceeded(quotaUrl))
            }
        )

        // When
        val result = useCase.execute(validImage(), consentGranted = true, geminiApiKey = null, what3wordsApiKey = null)

        // Then
        assertEquals(GuidanceResult.Failure(GuidanceError.EdgeQuotaExceeded(quotaUrl)), result)
    }

    private fun validFix() = GpsFix(
        latitude = 51.75200,
        longitude = -1.25770,
        horizontalAccuracyM = 5.0f,
        fixAgeMs = 300L,
        timestampEpochMs = 1_700_000_000_000L
    )

    private fun validImage() = EncodedSpatialImage(
        widthPx = 768,
        heightPx = 576,
        base64Data = "dGVzdA==",
        thumbnailArgbPixels = IntArray(4)
    )

    private class FakeLocationProvider(
        private val enabled: Boolean = true,
        private val handler: suspend () -> GuidanceResult<GpsFix>
    ) : LocationProvider {
        override fun isLocationEnabled(): Boolean = enabled
        override suspend fun getCurrentFix(maxAgeMs: Long, timeoutMs: Long): GuidanceResult<GpsFix> = handler()
    }

    private class FakeCellularProvider(
        private val telemetry: CellularTelemetry?
    ) : CellularTelemetryProvider {
        override suspend fun collectCellularTelemetry(timeoutMs: Long): CellularTelemetry? = telemetry
    }

    private class RecordingEdgeClient(
        private val handler: suspend (AtomicLocationPayload) -> GuidanceResult<ResolvedLocation>
    ) : SpatialEdgeClient {
        override suspend fun resolveLocation(
            payload: AtomicLocationPayload,
            geminiApiKey: String?,
            what3wordsApiKey: String?,
            consentGranted: Boolean
        ): GuidanceResult<ResolvedLocation> = handler(payload)
    }
}

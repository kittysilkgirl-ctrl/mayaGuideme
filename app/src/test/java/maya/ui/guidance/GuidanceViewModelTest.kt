package maya.ui.guidance

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flowOf
import maya.core.storage.InMemorySecurePreferencesStore
import maya.domain.camera.CameraCaptureGateway
import maya.domain.edge.AtomicLocationPayload
import maya.domain.edge.LocalGpsAnchoredEdgeClient
import maya.domain.edge.SpatialEdgeClient
import maya.domain.image.EncodedSpatialImage
import maya.domain.location.CellularTelemetryProvider
import maya.domain.location.CompassSensorProvider
import maya.domain.location.LocationProvider
import maya.domain.location.NetworkConnectivityProvider
import maya.domain.model.CellularTelemetry
import maya.domain.model.CompassAccuracy
import maya.domain.model.CompassHeading
import maya.domain.model.GpsFix
import maya.domain.model.GuidanceError
import maya.domain.model.GuidanceResult
import maya.domain.model.ResolutionSource
import maya.domain.model.ResolvedLocation
import maya.domain.usecase.ResolveGuidanceLocationUseCase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * BDD and TDD tests for [GuidanceViewModel] mapped 1:1 to:
 * - `app-launch-initial-state.yaml` (Scenarios 1-3)
 * - `camerax-and-location-update.yaml` (Scenarios 1-6)
 * - Immediate GPS street-level map centering & non-swallowed diagnostic error reporting.
 */
class GuidanceViewModelTest {

    private lateinit var testScope: CoroutineScope

    @Before
    fun setUp() {
        testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        testScope.cancel()
    }

    /**
     * Requirement: app-launch-initial-state / Scenario 1 (show-map-and-auto-open-camera-on-launch).
     */
    @Test
    fun `consented launch checks BYOK and auto-opens camera`() {
        // Given
        val store = InMemorySecurePreferencesStore(
            initialConsentGranted = true,
            initialGeminiApiKey = "vtx-stub-enterprise-key",
            initialWhat3wordsApiKey = "w3w-key"
        )
        val viewModel = createViewModel(store = store)

        // When
        viewModel.onPermissionsUpdated(
            hasCameraPermission = true,
            hasLocationPermission = true,
            isPermanentlyDenied = false
        )
        val state = viewModel.uiState.value

        // Then
        assertTrue(state.consentGranted)
        assertTrue(state.hasGeminiByok)
        assertTrue(state.hasWhat3wordsByok)
        assertNull(state.resolvedLocation)
        assertNull(state.visibleStreetAddress)
        assertNull(state.secondaryLocationReadout)
        assertTrue(state.isCameraFrameVisible)
        assertNull(state.permissionMessage)
    }

    /**
     * Requirement: app-launch-initial-state / Scenario 2 (permissions-not-granted-on-launch).
     */
    @Test
    fun `consented launch without permissions keeps camera closed and shows denied message`() {
        // Given
        val store = InMemorySecurePreferencesStore(initialConsentGranted = true)
        val viewModel = createViewModel(store = store)

        // When
        viewModel.onPermissionsUpdated(
            hasCameraPermission = false,
            hasLocationPermission = true,
            isPermanentlyDenied = false
        )
        val state = viewModel.uiState.value

        // Then
        assertFalse(state.isCameraFrameVisible)
        assertNull(state.resolvedLocation)
        assertEquals(GuidanceViewModel.PERMISSION_DENIED_MESSAGE, state.permissionMessage)
        assertTrue(state.isFindMeEnabled)
    }

    /**
     * Requirement: app-launch-initial-state / Scenario 3 & camerax-and-location-update / Scenario 1.
     */
    @Test
    fun `Find Me re-opens camera frame after dismissal when permissions are granted`() {
        // Given
        val store = InMemorySecurePreferencesStore(initialConsentGranted = true)
        val viewModel = createViewModel(store = store)
        viewModel.onPermissionsUpdated(
            hasCameraPermission = true,
            hasLocationPermission = true,
            isPermanentlyDenied = false
        )
        viewModel.dismissCameraFrame()
        assertFalse(viewModel.uiState.value.isCameraFrameVisible)

        // When
        viewModel.onFindMeClick()

        // Then
        assertTrue(viewModel.uiState.value.isCameraFrameVisible)
    }

    @Test
    fun `Find Me immediately centers map on GPS fix before taking picture`() {
        // Given: location permission is granted, camera permission is denied
        val store = InMemorySecurePreferencesStore(initialConsentGranted = true)
        val viewModel = createViewModel(store = store)
        viewModel.onPermissionsUpdated(
            hasCameraPermission = false,
            hasLocationPermission = true,
            isPermanentlyDenied = false
        )

        // When: user taps Find Me
        viewModel.onFindMeClick()
        val state = viewModel.uiState.value

        // Then: map centers immediately on GPS fix without exposing raw coordinates by default
        assertNotNull(state.resolvedLocation)
        assertNull(state.secondaryLocationReadout)
        assertNull(state.visibleExactCoordinates)
        assertTrue(state.mapCenterTrigger > 0L)
        assertFalse(state.isCameraFrameVisible)

        // And: deliberate toggle reveals and hides exact coordinates
        viewModel.toggleExactCoordinates()
        assertEquals("51.75200, -1.25770", viewModel.uiState.value.secondaryLocationReadout)
        viewModel.toggleExactCoordinates()
        assertNull(viewModel.uiState.value.secondaryLocationReadout)
    }

    /**
     * Requirement: camerax-and-location-update / Scenario 2 & Scenario 3
     * (capture-a-feature-with-a-picture, update-map-and-dismiss-picture).
     */
    @Test
    fun `taking picture shows thumbnail then updates map`() {
        // Given
        val store = InMemorySecurePreferencesStore(initialConsentGranted = true)
        val edgeGate = CompletableDeferred<GuidanceResult<ResolvedLocation>>()
        val viewModel = createViewModel(
            store = store,
            edgeClient = object : SpatialEdgeClient {
                override suspend fun resolveLocation(
                    payload: AtomicLocationPayload,
                    geminiApiKey: String?,
                    what3wordsApiKey: String?,
                    consentGranted: Boolean
                ): GuidanceResult<ResolvedLocation> = edgeGate.await()
            }
        )
        viewModel.onPermissionsUpdated(true, true, false)

        // When: capture starts and awaits edge resolution
        viewModel.onTakePicture()
        val inFlight = viewModel.uiState.value

        // Then: live camera closed, 100.dp thumbnail visible, spinner locks UI, AND GPS map anchor is set
        assertFalse(inFlight.isCameraFrameVisible)
        assertNotNull(inFlight.capturedThumbnail)
        assertTrue(inFlight.isResolving)
        assertFalse(inFlight.isFindMeEnabled)
        assertNotNull(inFlight.resolvedLocation)
        assertNull(inFlight.secondaryLocationReadout)

        // When: edge responds with resolved landmark street address
        edgeGate.complete(
            GuidanceResult.Success(
                ResolvedLocation(
                    latitude = 51.75200,
                    longitude = -1.25770,
                    confidenceMeters = 4.0,
                    latLonDisplay = "51.75200, -1.25770",
                    streetAddress = "High Street, Oxford",
                    what3words = null,
                    resolutionSource = ResolutionSource.VISUAL_AND_TELEMETRY_FUSION
                )
            )
        )
        val completed = viewModel.uiState.value

        // Then: spinner hidden, map enriched with address, thumbnail persisted (RC3 Scenario 2), coords hidden
        assertFalse(completed.isResolving)
        assertTrue(completed.isFindMeEnabled)
        assertNotNull(completed.capturedThumbnail)
        assertEquals("High Street, Oxford", completed.visibleStreetAddress)
        assertNull(completed.secondaryLocationReadout)
        viewModel.toggleExactCoordinates()
        assertEquals("51.75200, -1.25770", viewModel.uiState.value.secondaryLocationReadout)
    }

    /**
     * Requirement: app-launch-initial-state & camerax-and-location-update (secondary slot what3words).
     */
    @Test
    fun `secondary readout prefers what3words over lat lon fallback`() {
        // Given
        val store = InMemorySecurePreferencesStore(
            initialConsentGranted = true,
            initialWhat3wordsApiKey = "w3w-key"
        )
        val viewModel = createViewModel(
            store = store,
            edgeClient = object : SpatialEdgeClient {
                override suspend fun resolveLocation(
                    payload: AtomicLocationPayload,
                    geminiApiKey: String?,
                    what3wordsApiKey: String?,
                    consentGranted: Boolean
                ): GuidanceResult<ResolvedLocation> = GuidanceResult.Success(
                    ResolvedLocation(
                        latitude = 51.75200,
                        longitude = -1.25770,
                        confidenceMeters = 3.0,
                        latLonDisplay = "51.75200, -1.25770",
                        streetAddress = "",
                        what3words = "///filled.count.soap",
                        resolutionSource = ResolutionSource.VISUAL_AND_TELEMETRY_FUSION
                    )
                )
            }
        )
        viewModel.onPermissionsUpdated(true, true, false)

        // When
        viewModel.onTakePicture()
        val state = viewModel.uiState.value

        // Then: hidden by default (RC4 Scenario 1); prefers what3words over lat/lon once revealed
        assertNull(state.visibleStreetAddress)
        assertNull(state.secondaryLocationReadout)
        viewModel.toggleExactCoordinates()
        assertEquals("///filled.count.soap", viewModel.uiState.value.secondaryLocationReadout)
    }

    /**
     * Requirement: camerax-and-location-update / Scenario 4 (permissions-denied-on-find-me).
     */
    @Test
    fun `Find Me with missing permissions shows denied message and does not open camera`() {
        // Given
        val store = InMemorySecurePreferencesStore(initialConsentGranted = true)
        val viewModel = createViewModel(store = store)
        viewModel.onPermissionsUpdated(false, false, false)

        // When
        viewModel.onFindMeClick()
        val state = viewModel.uiState.value

        // Then
        assertFalse(state.isCameraFrameVisible)
        assertEquals(GuidanceViewModel.PERMISSION_DENIED_MESSAGE, state.permissionMessage)
    }

    /**
     * Requirement: camerax-and-location-update / Scenario 5 + Specific diagnostic message requirement.
     */
    @Test
    fun `capture failure preserves prior fix shows error dialog and OK cleans up thumbnail`() {
        // Given: first capture succeeds so a verified location is already on the map
        val store = InMemorySecurePreferencesStore(initialConsentGranted = true)
        var shouldFailCapture = false
        val viewModel = createViewModel(
            store = store,
            cameraGateway = object : CameraCaptureGateway {
                override suspend fun captureAndProcess(): GuidanceResult<EncodedSpatialImage> =
                    if (shouldFailCapture) {
                        GuidanceResult.Failure(GuidanceError.CameraCaptureFailed("Hardware busy"))
                    } else {
                        GuidanceResult.Success(sampleEncodedImage())
                    }
            }
        )
        viewModel.onPermissionsUpdated(true, true, false)
        viewModel.onTakePicture()
        val priorLocation = viewModel.uiState.value.resolvedLocation
        assertNotNull(priorLocation)

        // When: second capture fails
        shouldFailCapture = true
        viewModel.onFindMeClick()
        viewModel.onTakePicture()
        val failedState = viewModel.uiState.value

        // Then: specific camera diagnostic shown (never generic fallback), prior fix preserved
        assertFalse(failedState.isResolving)
        assertNotNull(failedState.errorDialogMessage)
        assertNotEquals(SWALLOWED_FALLBACK_MESSAGE, failedState.errorDialogMessage)
        assertTrue(failedState.errorDialogMessage.orEmpty().contains("Hardware busy"))
        assertEquals(priorLocation, failedState.resolvedLocation)
        assertNull(failedState.capturedThumbnail)

        // When user taps OK
        viewModel.dismissErrorDialog()
        assertNull(viewModel.uiState.value.errorDialogMessage)
        assertNull(viewModel.uiState.value.capturedThumbnail)
    }

    @Test
    fun `camera bind malfunction closes camera frame and shows capture error dialog`() {
        // Given
        val store = InMemorySecurePreferencesStore(initialConsentGranted = true)
        val viewModel = createViewModel(store = store)
        viewModel.onPermissionsUpdated(true, true, false)
        assertTrue(viewModel.uiState.value.isCameraFrameVisible)

        // When
        viewModel.onCameraBindFailed()
        val state = viewModel.uiState.value

        // Then
        assertFalse(state.isCameraFrameVisible)
        assertNotNull(state.errorDialogMessage)
        assertNotEquals(SWALLOWED_FALLBACK_MESSAGE, state.errorDialogMessage)
        assertTrue(state.errorDialogMessage.orEmpty().contains("Camera is unavailable"))
    }

    @Test
    fun `surfaces specific diagnostic errors for 403 API key rejection and indoor GPS timeout`() {
        // Given: 403 Vertex AI rejection
        val store = InMemorySecurePreferencesStore(
            initialConsentGranted = true,
            initialGeminiApiKey = "vtx-stub-blocked-key"
        )
        val rejectedVm = createViewModel(
            store = store,
            edgeClient = object : SpatialEdgeClient {
                override suspend fun resolveLocation(
                    payload: AtomicLocationPayload,
                    geminiApiKey: String?,
                    what3wordsApiKey: String?,
                    consentGranted: Boolean
                ): GuidanceResult<ResolvedLocation> = GuidanceResult.Failure(
                    GuidanceError.ApiKeyRejected(
                        httpStatus = 403,
                        host = "aiplatform.googleapis.com",
                        googleStatus = "PERMISSION_DENIED",
                        googleReason = "API_KEY_SERVICE_BLOCKED"
                    )
                )
            }
        )
        rejectedVm.onPermissionsUpdated(true, true, false)

        // When
        rejectedVm.onTakePicture()
        val rejectedState = rejectedVm.uiState.value

        // Then: map still received GPS anchor AND dialog shows exact 403 host + reason
        assertNotNull(rejectedState.resolvedLocation)
        assertTrue(rejectedState.errorDialogMessage.orEmpty().contains("403"))
        assertTrue(rejectedState.errorDialogMessage.orEmpty().contains("aiplatform.googleapis.com"))
        assertTrue(rejectedState.errorDialogMessage.orEmpty().contains("API_KEY_SERVICE_BLOCKED"))

        // Given: indoor GPS timeout on Find Me
        val timeoutVm = createViewModel(
            store = store,
            providers = FakeProviders(locationResult = GuidanceResult.Failure(GuidanceError.GpsTimeout))
        )
        timeoutVm.onPermissionsUpdated(true, true, false)

        // When
        timeoutVm.onFindMeClick()
        val timeoutState = timeoutVm.uiState.value

        // Then
        assertTrue(timeoutState.errorDialogMessage.orEmpty().contains("timed out", ignoreCase = true))
        assertNotEquals(SWALLOWED_FALLBACK_MESSAGE, timeoutState.errorDialogMessage)
    }

    /**
     * Requirement: camerax-and-location-update / Scenario 6 (free-tier-quota-exhausted-rate-limited).
     */
    @Test
    fun `HTTP 429 EdgeQuotaExceeded clears thumbnail unlocks UI and opens quota dialog`() {
        // Given
        val store = InMemorySecurePreferencesStore(initialConsentGranted = true)
        val quotaUrl = "https://aistudio.google.com/apikey"
        val viewModel = createViewModel(
            store = store,
            edgeClient = object : SpatialEdgeClient {
                override suspend fun resolveLocation(
                    payload: AtomicLocationPayload,
                    geminiApiKey: String?,
                    what3wordsApiKey: String?,
                    consentGranted: Boolean
                ): GuidanceResult<ResolvedLocation> =
                    GuidanceResult.Failure(
                        GuidanceError.EdgeQuotaExceeded(
                            keySetupUrl = quotaUrl,
                            httpStatus = 429,
                            host = "aiplatform.googleapis.com",
                            googleReason = "RESOURCE_EXHAUSTED"
                        )
                    )
            }
        )
        viewModel.onPermissionsUpdated(true, true, false)

        // When
        viewModel.onTakePicture()
        val state = viewModel.uiState.value

        // Then
        assertFalse(state.isResolving)
        assertTrue(state.isFindMeEnabled)
        assertNull(state.capturedThumbnail)
        assertEquals(quotaUrl, state.quotaDialogUrl)
        assertTrue(state.quotaReasonDetail.orEmpty().contains("429"))

        // When dismissed
        viewModel.dismissQuotaDialog()
        assertNull(viewModel.uiState.value.quotaDialogUrl)
        assertNull(viewModel.uiState.value.quotaReasonDetail)
    }

    @Test
    fun `hard consent gate blocks capture and compass sensors`() {
        // Given
        val store = InMemorySecurePreferencesStore(initialConsentGranted = false)
        var cameraCalled = false
        var compassSubscribed = false
        val compassFlow = MutableSharedFlow<GuidanceResult<CompassHeading>>()
        val viewModel = createViewModel(
            store = store,
            cameraGateway = object : CameraCaptureGateway {
                override suspend fun captureAndProcess(): GuidanceResult<EncodedSpatialImage> {
                    cameraCalled = true
                    return GuidanceResult.Success(sampleEncodedImage())
                }
            },
            providers = FakeProviders(
                compassProvider = object : CompassSensorProvider {
                    override fun observeHeading(): Flow<GuidanceResult<CompassHeading>> {
                        compassSubscribed = true
                        return compassFlow
                    }
                }
            )
        )

        // When
        viewModel.onPermissionsUpdated(true, true, false)
        viewModel.onFindMeClick()
        viewModel.onTakePicture()

        // Then
        assertFalse(viewModel.uiState.value.isCameraFrameVisible)
        assertFalse(cameraCalled)
        assertFalse(compassSubscribed)
    }

    @Test
    fun `compass updates and missing compass sensor hardware are handled cleanly`() {
        // Given
        val store = InMemorySecurePreferencesStore(initialConsentGranted = true)
        val compassFlow = MutableSharedFlow<GuidanceResult<CompassHeading>>(replay = 1)
        compassFlow.tryEmit(GuidanceResult.Success(CompassHeading(90f, CompassAccuracy.HIGH)))
        val viewModel = createViewModel(
            store = store,
            providers = FakeProviders(
                compassProvider = object : CompassSensorProvider {
                    override fun observeHeading(): Flow<GuidanceResult<CompassHeading>> = compassFlow
                }
            )
        )

        // Then: live heading formatted
        assertEquals(90f, viewModel.uiState.value.compassHeadingDegrees ?: -1f, 0.01f)
        assertEquals("E 090°", viewModel.uiState.value.compassHeadingLabel)
        assertFalse(viewModel.uiState.value.isCompassUnavailable)

        // When: sensor reports unavailable
        compassFlow.tryEmit(GuidanceResult.Failure(GuidanceError.SensorUnavailable("Magnetometer")))

        // Then
        assertTrue(viewModel.uiState.value.isCompassUnavailable)
        assertNull(viewModel.uiState.value.compassHeadingLabel)
    }

    @Test
    fun `offline state is reflected without blocking local GPS anchored guidance`() {
        // Given
        val store = InMemorySecurePreferencesStore(initialConsentGranted = true)
        val viewModel = createViewModel(
            store = store,
            providers = FakeProviders(
                networkProvider = object : NetworkConnectivityProvider {
                    override fun isOnline(): Boolean = false
                }
            )
        )
        viewModel.onPermissionsUpdated(true, true, false)

        // When
        viewModel.onTakePicture()
        val state = viewModel.uiState.value

        // Then
        assertTrue(state.isOffline)
        assertNotNull(state.resolvedLocation)
        assertNull(state.secondaryLocationReadout)
        viewModel.toggleExactCoordinates()
        assertEquals("51.75200, -1.25770", viewModel.uiState.value.secondaryLocationReadout)
    }

    @Test
    fun `hosted no-photo Find Me reconciles pin and comparable waypoints`() {
        val store = InMemorySecurePreferencesStore(initialConsentGranted = true)
        var receivedImageBase64: String? = "UNSET"
        val waypoints = listOf(
            maya.domain.reconcile.ComparableWaypoint(
                name = "St Mary's Church",
                category = "place_of_worship",
                latitude = 51.7526,
                longitude = -1.2540,
                distanceMeters = 34f,
                bearingDegrees = 85f
            )
        )
        val viewModel = createHostedViewModel(
            store = store,
            repository = maya.domain.reconcile.SpatialReconciliationRepository { snapshot ->
                receivedImageBase64 = snapshot.image768HighpassBase64
                Result.success(
                    maya.domain.reconcile.ReconciledFix(
                        latitude = 51.75240,
                        longitude = -1.25450,
                        accuracyMeters = 4.0f,
                        confidenceScore = 0.88f,
                        locationSource = maya.domain.reconcile.LocationSource.HOSTED_RECONCILED,
                        comparableWaypoints = waypoints,
                        headingToDestinationDeg = null,
                        distanceToDestinationMeters = null
                    )
                )
            }
        )
        viewModel.onPermissionsUpdated(true, true, false)
        viewModel.dismissCameraFrame()

        // When: user taps Find Me without taking a photo
        viewModel.onFindMeClick()
        val state = viewModel.uiState.value

        // Then: no-photo snapshot sent, camera stays closed, pin + waypoints updated, raw coords hidden
        assertNull(receivedImageBase64)
        assertFalse(state.isCameraFrameVisible)
        assertFalse(state.isReconciling)
        assertEquals(maya.domain.reconcile.LocationSource.HOSTED_RECONCILED, state.locationSource)
        assertNull(state.secondaryLocationReadout)
        assertEquals(1, state.comparableWaypoints.size)
        assertEquals("St Mary's Church", state.comparableWaypoints.first().name)
        assertEquals("St Mary's Church", state.matchedLandmarkName)
        assertNull(state.errorDialogMessage)
    }

    @Test
    fun `hosted with-photo Take Picture reconciles multimodal fix and unlocks UI`() {
        val store = InMemorySecurePreferencesStore(initialConsentGranted = true)
        var receivedImageBase64: String? = null
        val viewModel = createHostedViewModel(
            store = store,
            repository = maya.domain.reconcile.SpatialReconciliationRepository { snapshot ->
                receivedImageBase64 = snapshot.image768HighpassBase64
                Result.success(
                    maya.domain.reconcile.ReconciledFix(
                        latitude = 51.75300,
                        longitude = -1.25500,
                        accuracyMeters = 3.2f,
                        confidenceScore = 0.94f,
                        locationSource = maya.domain.reconcile.LocationSource.HOSTED_RECONCILED,
                        comparableWaypoints = emptyList(),
                        headingToDestinationDeg = null,
                        distanceToDestinationMeters = null
                    )
                )
            }
        )
        viewModel.onPermissionsUpdated(true, true, false)
        viewModel.dismissCameraFrame()
        viewModel.openCameraFrame()
        assertTrue(viewModel.uiState.value.isCameraFrameVisible)

        // When: user captures CameraX frame
        viewModel.onTakePicture()
        val state = viewModel.uiState.value

        // Then: base64 image sent, UI unlocked, thumbnail retained (RC3 Scenario 2), reconciled location rendered
        assertEquals("dGVzdA==", receivedImageBase64)
        assertFalse(state.isResolving)
        assertFalse(state.isReconciling)
        assertNotNull(state.capturedThumbnail)
        assertEquals(maya.domain.reconcile.LocationSource.HOSTED_RECONCILED, state.locationSource)
        assertNull(state.secondaryLocationReadout)
        viewModel.toggleExactCoordinates()
        assertEquals("51.75300, -1.25500", viewModel.uiState.value.secondaryLocationReadout)
        viewModel.onFindMeClick()
        assertNull(viewModel.uiState.value.capturedThumbnail)
    }

    @Test
    fun `hosted reconciliation offline fallback keeps RAW_GPS_FALLBACK without error dialog`() {
        val store = InMemorySecurePreferencesStore(initialConsentGranted = true)
        val viewModel = createHostedViewModel(
            store = store,
            isOnline = false,
            repository = maya.domain.reconcile.SpatialReconciliationRepository {
                Result.failure(java.io.IOException("Airplane mode"))
            }
        )
        viewModel.onPermissionsUpdated(true, true, false)
        viewModel.dismissCameraFrame()

        // When
        viewModel.onFindMeClick()
        val state = viewModel.uiState.value

        // Then: falls back to RAW_GPS_FALLBACK cleanly with zero crash, zero fabricated fields, hidden coords
        assertEquals(maya.domain.reconcile.LocationSource.RAW_GPS_FALLBACK, state.locationSource)
        assertNull(state.secondaryLocationReadout)
        assertNull(state.matchedLandmarkName)
        assertNull(state.confidencePercent)
        assertNull(state.groundingSentence)
        assertNull(state.errorDialogMessage)
        assertTrue(state.isOffline)
    }

    @Test
    fun `Take Picture keeps CameraX frame bound during shutter capture before closing overlay`() {
        val store = InMemorySecurePreferencesStore(initialConsentGranted = true)
        val shutterGate = CompletableDeferred<GuidanceResult<EncodedSpatialImage>>()
        val viewModel = createViewModel(
            store = store,
            cameraGateway = object : CameraCaptureGateway {
                override suspend fun captureAndProcess(): GuidanceResult<EncodedSpatialImage> =
                    shutterGate.await()
            }
        )
        viewModel.onPermissionsUpdated(true, true, false)
        assertTrue(viewModel.uiState.value.isCameraFrameVisible)

        // When: hardware shutter capture is still in flight
        viewModel.onTakePicture()

        // Then: CameraX overlay stays bound so DisposableEffect does not close CameraDevice mid-shutter
        assertTrue(viewModel.uiState.value.isCameraFrameVisible)
        assertTrue(viewModel.uiState.value.isResolving)

        // When: shutter capture finishes
        shutterGate.complete(GuidanceResult.Success(sampleEncodedImage()))

        // Then: overlay closes cleanly and resolution completes
        assertFalse(viewModel.uiState.value.isCameraFrameVisible)
        assertFalse(viewModel.uiState.value.isResolving)
    }

    @Test
    fun `hosted no-photo Find Me populates w3w activates OSM and W3W and expires stale methodology tiles`() {
        val store = InMemorySecurePreferencesStore(
            initialConsentGranted = true,
            initialWhat3wordsApiKey = "w3w-live-key"
        )
        val viewModel = createHostedViewModel(
            store = store,
            what3WordsResolver = maya.domain.location.What3WordsResolver { _, _, _ ->
                "///index.home.raft"
            },
            repository = maya.domain.reconcile.SpatialReconciliationRepository {
                Result.success(
                    maya.domain.reconcile.ReconciledFix(
                        latitude = 51.75340,
                        longitude = -1.25400,
                        accuracyMeters = 4.0f,
                        confidenceScore = 0.89f,
                        locationSource = maya.domain.reconcile.LocationSource.HOSTED_RECONCILED
                    )
                )
            }
        )
        viewModel.onPermissionsUpdated(hasCameraPermission = true, hasLocationPermission = true, false)
        viewModel.dismissCameraFrame()

        // When: hosted no-photo Find Me executes
        viewModel.onFindMeClick()
        val state = viewModel.uiState.value

        // Then: ///index.home.raft hidden by default until revealed, TELEMETRY_REFINED recorded, W3W ACTIVE
        assertNull(state.secondaryLocationReadout)
        viewModel.toggleExactCoordinates()
        assertEquals("///index.home.raft", viewModel.uiState.value.secondaryLocationReadout)
        assertEquals(ResolutionSource.TELEMETRY_REFINED, state.resolvedLocation?.resolutionSource)
        val fixTs = requireNotNull(state.lastFixRecordedEpochMs)
        val freshTiles = state.methodologyTilesAt(fixTs + 10_000L).associate { it.id to it.health }
        assertEquals(MethodologyHealth.ACTIVE, freshTiles[MethodologyTileId.GPS])
        assertEquals(MethodologyHealth.ACTIVE, freshTiles[MethodologyTileId.IMU])
        assertEquals(MethodologyHealth.ACTIVE, freshTiles[MethodologyTileId.OSM])
        assertEquals(MethodologyHealth.STANDBY_OR_FALLBACK, freshTiles[MethodologyTileId.VIS])
        assertEquals(MethodologyHealth.ACTIVE, freshTiles[MethodologyTileId.W3W])

        // When: 180s elapses past fix timestamp (> 120s freshness window)
        val staleTiles = state.methodologyTilesAt(fixTs + 180_000L).associate { it.id to it.health }
        assertEquals(MethodologyHealth.STANDBY_OR_FALLBACK, staleTiles[MethodologyTileId.GPS])
        assertEquals(MethodologyHealth.STANDBY_OR_FALLBACK, staleTiles[MethodologyTileId.OSM])
        assertEquals(MethodologyHealth.STANDBY_OR_FALLBACK, staleTiles[MethodologyTileId.W3W])
    }

    @Test
    fun `hosted photo Take Picture activates VIS tile and About sheet toggles cleanly`() {
        val store = InMemorySecurePreferencesStore(initialConsentGranted = true)
        val viewModel = createHostedViewModel(
            store = store,
            repository = maya.domain.reconcile.SpatialReconciliationRepository {
                Result.success(
                    maya.domain.reconcile.ReconciledFix(
                        latitude = 51.75340,
                        longitude = -1.25400,
                        accuracyMeters = 3.5f,
                        confidenceScore = 0.93f,
                        locationSource = maya.domain.reconcile.LocationSource.HOSTED_RECONCILED,
                        visualFrameUsed = true
                    )
                )
            }
        )
        viewModel.onPermissionsUpdated(true, true, false)

        // When: user captures photo and toggles About sheet
        viewModel.onTakePicture()
        val state = viewModel.uiState.value
        val fixTs = requireNotNull(state.lastFixRecordedEpochMs)
        val tiles = state.methodologyTilesAt(fixTs).associate { it.id to it.health }

        assertEquals(ResolutionSource.VISUAL_AND_TELEMETRY_FUSION, state.resolvedLocation?.resolutionSource)
        assertEquals(MethodologyHealth.ACTIVE, tiles[MethodologyTileId.VIS])
        assertTrue(buildTalkBackDescription(state.methodologyTilesAt(fixTs)).contains("visual frame submitted"))

        assertFalse(viewModel.uiState.value.isAboutSheetVisible)
        viewModel.openAboutSheet()
        assertTrue(viewModel.uiState.value.isAboutSheetVisible)
        viewModel.dismissAboutSheet()
        assertFalse(viewModel.uiState.value.isAboutSheetVisible)
    }

    private fun createHostedViewModel(
        store: InMemorySecurePreferencesStore,
        repository: maya.domain.reconcile.SpatialReconciliationRepository,
        isOnline: Boolean = true,
        what3WordsResolver: maya.domain.location.What3WordsResolver =
            maya.domain.location.NoOpWhat3WordsResolver
    ): GuidanceViewModel = buildHostedTestViewModel(
        store = store,
        repository = repository,
        isOnline = isOnline,
        what3WordsResolver = what3WordsResolver,
        scope = testScope
    )

    private fun createViewModel(
        store: InMemorySecurePreferencesStore,
        cameraGateway: CameraCaptureGateway = object : CameraCaptureGateway {
            override suspend fun captureAndProcess(): GuidanceResult<EncodedSpatialImage> =
                GuidanceResult.Success(sampleEncodedImage())
        },
        edgeClient: SpatialEdgeClient = LocalGpsAnchoredEdgeClient(),
        providers: FakeProviders = FakeProviders()
    ): GuidanceViewModel = buildLegacyTestViewModel(
        store = store,
        cameraGateway = cameraGateway,
        edgeClient = edgeClient,
        providers = providers,
        scope = testScope
    )

    private companion object {
        const val SWALLOWED_FALLBACK_MESSAGE = "Something went wrong, please try again"
    }
}

private data class FakeProviders(
    val locationResult: GuidanceResult<GpsFix> = GuidanceResult.Success(
        GpsFix(51.75200, -1.25770, null, 5f, null, 200L, 1_700_000_000_000L)
    ),
    val compassProvider: CompassSensorProvider = object : CompassSensorProvider {
        override fun observeHeading(): Flow<GuidanceResult<CompassHeading>> =
            flowOf(GuidanceResult.Success(CompassHeading(0f, CompassAccuracy.HIGH)))
    },
    val networkProvider: NetworkConnectivityProvider = object : NetworkConnectivityProvider {
        override fun isOnline(): Boolean = true
    }
)

private fun buildHostedTestViewModel(
    store: InMemorySecurePreferencesStore,
    repository: maya.domain.reconcile.SpatialReconciliationRepository,
    isOnline: Boolean,
    what3WordsResolver: maya.domain.location.What3WordsResolver,
    scope: CoroutineScope
): GuidanceViewModel {
    val locationProvider = object : LocationProvider {
        override fun isLocationEnabled(): Boolean = true
        override suspend fun getCurrentFix(maxAgeMs: Long, timeoutMs: Long): GuidanceResult<GpsFix> =
            GuidanceResult.Success(
                GpsFix(51.75200, -1.25770, null, 5f, null, 200L, 1_700_000_000_000L)
            )
    }
    val cellularProvider = object : CellularTelemetryProvider {
        override suspend fun collectCellularTelemetry(timeoutMs: Long): CellularTelemetry? = null
    }
    val networkProvider = object : NetworkConnectivityProvider {
        override fun isOnline(): Boolean = isOnline
    }
    val resolveUseCase = ResolveGuidanceLocationUseCase(
        locationProvider = locationProvider,
        cellularProvider = cellularProvider,
        edgeClient = LocalGpsAnchoredEdgeClient()
    )
    val reconcileUseCase = maya.domain.usecase.ReconcileLocationUseCase(
        repository = repository,
        locationProvider = locationProvider,
        cellularProvider = cellularProvider,
        networkProvider = networkProvider,
        options = maya.domain.usecase.ReconcileRuntimeOptions(
            what3WordsResolver = what3WordsResolver
        )
    )
    return GuidanceViewModel(
        preferencesStore = store,
        cameraCaptureGateway = object : CameraCaptureGateway {
            override suspend fun captureAndProcess(): GuidanceResult<EncodedSpatialImage> =
                GuidanceResult.Success(sampleEncodedImage())
        },
        interactors = GuidanceInteractors(
            resolveLocationUseCase = resolveUseCase,
            reconcileLocationUseCase = reconcileUseCase
        ),
        compassSensorProvider = object : CompassSensorProvider {
            override fun observeHeading(): Flow<GuidanceResult<CompassHeading>> =
                flowOf(GuidanceResult.Success(CompassHeading(45f, CompassAccuracy.HIGH)))
        },
        networkConnectivityProvider = networkProvider,
        externalScope = scope
    )
}

private fun buildLegacyTestViewModel(
    store: InMemorySecurePreferencesStore,
    cameraGateway: CameraCaptureGateway,
    edgeClient: SpatialEdgeClient,
    providers: FakeProviders,
    scope: CoroutineScope
): GuidanceViewModel {
    val useCase = ResolveGuidanceLocationUseCase(
        locationProvider = object : LocationProvider {
            override fun isLocationEnabled(): Boolean = true
            override suspend fun getCurrentFix(maxAgeMs: Long, timeoutMs: Long): GuidanceResult<GpsFix> =
                providers.locationResult
        },
        cellularProvider = object : CellularTelemetryProvider {
            override suspend fun collectCellularTelemetry(timeoutMs: Long): CellularTelemetry? = null
        },
        edgeClient = edgeClient
    )
    return GuidanceViewModel(
        preferencesStore = store,
        cameraCaptureGateway = cameraGateway,
        resolveLocationUseCase = useCase,
        compassSensorProvider = providers.compassProvider,
        networkConnectivityProvider = providers.networkProvider,
        externalScope = scope
    )
}

private fun sampleEncodedImage() = EncodedSpatialImage(
    widthPx = 4,
    heightPx = 4,
    base64Data = "dGVzdA==",
    thumbnailArgbPixels = IntArray(16) { 0xFF808080.toInt() }
)

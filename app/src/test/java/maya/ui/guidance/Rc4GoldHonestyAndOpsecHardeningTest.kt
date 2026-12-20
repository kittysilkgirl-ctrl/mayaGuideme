package maya.ui.guidance

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import maya.BuildConfig
import maya.core.storage.InMemorySecurePreferencesStore
import maya.domain.camera.CameraCaptureGateway
import maya.domain.edge.LocalGpsAnchoredEdgeClient
import maya.domain.image.EncodedSpatialImage
import maya.domain.location.CellularTelemetryProvider
import maya.domain.location.CompassSensorProvider
import maya.domain.location.LocationProvider
import maya.domain.location.NetworkConnectivityProvider
import maya.domain.model.CellularTelemetry
import maya.domain.model.CompassAccuracy
import maya.domain.model.CompassHeading
import maya.domain.model.GpsFix
import maya.domain.model.GuidanceResult
import maya.domain.model.ResolutionSource
import maya.domain.quota.QuotaChannel
import maya.domain.quota.QuotaScope
import maya.domain.reconcile.LocationSource
import maya.domain.reconcile.ReconciledFix
import maya.domain.reconcile.ReconciliationMode
import maya.domain.reconcile.SpatialQuotaErrorCode
import maya.domain.reconcile.SpatialQuotaException
import maya.domain.reconcile.SpatialQuotaFailure
import maya.domain.usecase.ReconcileLocationUseCase
import maya.domain.usecase.ResolveGuidanceLocationUseCase
import maya.ui.onboarding.ByokDialogCopy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * End-to-end JUnit regression suite mapped 1:1 to
 * `okf/.okf/requirements/rc4-gold-honesty-and-opsec-hardening.yaml` (`0.1.0-rc4` / `DEC-006`).
 */
class Rc4GoldHonestyAndOpsecHardeningTest {

    private lateinit var testScope: CoroutineScope

    @Before
    fun setUp() {
        testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        testScope.cancel()
    }

    @Test
    fun `versionName is 0_1_0 and ByokDialogCopy exposes zero plaintext Show reveal copy`() {
        assertEquals("0.1.0", BuildConfig.VERSION_NAME)
        assertEquals("Saved (masked) — leave blank to keep", ByokDialogCopy.SAVED_MASKED_STATUS)
        assertEquals("Clear", ByokDialogCopy.CLEAR_KEY_LABEL)
        val combinedCopy = listOf(
            ByokDialogCopy.TITLE,
            ByokDialogCopy.MANAGED_EDGE_EXPLANATION,
            ByokDialogCopy.GEMINI_LABEL,
            ByokDialogCopy.WHAT3WORDS_LABEL,
            ByokDialogCopy.SAVED_MASKED_STATUS,
            ByokDialogCopy.CLEAR_KEY_LABEL
        ).joinToString(" ")
        assertFalse(combinedCopy.contains("Show key", ignoreCase = true))
    }

    /**
     * Scenario 1 updated by `DEC-007` / `DEC-008` (`maya-send-me.yaml` Scenario 3):
     * exact location text defaults to visible and manual toggle hides BOTH `lat/lon` and `what3words`.
     */
    @Test
    fun `Scenario 1 manual toggle hides both lat lon and what3words together`() =
        runBlocking {
            val store = InMemorySecurePreferencesStore(initialConsentGranted = true)
            val vm = createRc4Vm(store = store, onReconcile = ::outdoorReconciledResult)
            vm.onPermissionsUpdated(hasCameraPermission = true, hasLocationPermission = true, false)
            vm.dismissCameraFrame()

            // When: Find Me resolves both lat/lon and ///filled.count.soap
            vm.onFindMeClick()
            val defaultVisible = vm.uiState.value

            // Then: BOTH raw coordinates AND what3words are visible by default (DEC-008)
            assertTrue(defaultVisible.showExactCoordinates)
            assertEquals("Hide exact location text", defaultVisible.exactCoordinatesToggleLabel)
            assertEquals("51.75340, -1.25400", defaultVisible.visibleExactCoordinates)
            assertEquals("///filled.count.soap", defaultVisible.secondaryLocationReadout)
            assertEquals("Catte Street, Oxford", defaultVisible.visibleStreetAddress)

            // When: user manually hides exact location text
            vm.toggleExactCoordinates()
            val hidden = vm.uiState.value
            assertFalse(hidden.showExactCoordinates)
            assertNull(hidden.visibleExactCoordinates)
            assertNull(hidden.secondaryLocationReadout)
            assertEquals("Show exact location text", hidden.exactCoordinatesToggleLabel)
            assertFalse(store.showExactCoordinatesFlow.first())
        }

    /**
     * `maya-send-me.yaml` Scenario 3 (`default-visible-exact-coordinates-without-auto-rehide`).
     */
    @Test
    fun `maya-send-me Scenario 3 showExactCoordinates stays true across captures and foreground exit`() =
        runBlocking {
            val store = InMemorySecurePreferencesStore(initialConsentGranted = true)
            val vm = createRc4Vm(store = store, onReconcile = ::outdoorReconciledResult)
            vm.onPermissionsUpdated(hasCameraPermission = true, hasLocationPermission = true, false)
            vm.dismissCameraFrame()

            // Default true on fresh install
            assertTrue(vm.uiState.value.showExactCoordinates)
            assertTrue(store.showExactCoordinatesFlow.first())

            // Stays true across Find Me, openCameraFrame, onTakePicture, and foreground exit
            vm.onFindMeClick()
            assertTrue(vm.uiState.value.showExactCoordinates)
            vm.openCameraFrame()
            assertTrue(vm.uiState.value.showExactCoordinates)
            vm.onTakePicture()
            assertTrue(vm.uiState.value.showExactCoordinates)
            vm.onForegroundSessionStopped()
            assertTrue(vm.uiState.value.showExactCoordinates)
            assertTrue(store.showExactCoordinatesFlow.first())

            // Manual toggle still hides and re-enables exact location text cleanly
            vm.toggleExactCoordinates()
            assertFalse(vm.uiState.value.showExactCoordinates)
            assertFalse(store.showExactCoordinatesFlow.first())
            vm.toggleExactCoordinates()
            assertTrue(vm.uiState.value.showExactCoordinates)
            assertTrue(store.showExactCoordinatesFlow.first())
        }

    private fun outdoorReconciledResult(
        @Suppress("UNUSED_PARAMETER") snapshot: maya.domain.reconcile.SpatialSnapshot
    ): Result<ReconciledFix> = Result.success(
        ReconciledFix(
            latitude = 51.75340,
            longitude = -1.25400,
            accuracyMeters = 4.2f,
            confidenceScore = 0.92f,
            locationSource = LocationSource.HOSTED_RECONCILED,
            streetAddress = "Catte Street, Oxford",
            what3words = "///filled.count.soap",
            visualFrameUsed = false,
            reconciliationMode = ReconciliationMode.GPS_AND_OSM_ONLY
        )
    )

    /**
     * Scenario 2 (`accuracy-gated-what3words-precision-and-drift-hysteresis`).
     */
    @Test
    fun `Scenario 2 GuidanceUiState gates what3words across 10m 25m and 30m and holds drift hysteresis`() {
        val base = GuidanceUiState(
            consentGranted = true,
            hasCameraPermission = true,
            hasLocationPermission = true,
            showExactCoordinates = true
        )

        // Tier 1 (<= 10m): exact 3-word address, W3W tile ACTIVE
        val exactState = base.withReconciledFix(
            fix = ReconciledFix(
                latitude = 51.75200,
                longitude = -1.25770,
                accuracyMeters = 8.0f,
                confidenceScore = 0.91f,
                locationSource = LocationSource.HOSTED_RECONCILED,
                what3words = "///filled.count.soap"
            ),
            recordedAtEpochMs = 1_000L,
            isExplicitUserCapture = true
        )
        assertEquals("///filled.count.soap", exactState.secondaryLocationReadout)
        val exactTiles = exactState.methodologyTilesAt(1_500L).associate { it.id to it.health }
        assertEquals(MethodologyHealth.ACTIVE, exactTiles[MethodologyTileId.W3W])

        // Passive drift of ~3m (< 8m hysteresis floor) -> keeps ///filled.count.soap without churn
        val passiveDriftState = exactState.withReconciledFix(
            fix = ReconciledFix(
                latitude = 51.75202,
                longitude = -1.25770,
                accuracyMeters = 14.0f,
                confidenceScore = 0.85f,
                locationSource = LocationSource.HOSTED_RECONCILED,
                what3words = "///jittered.adjacent.square"
            ),
            recordedAtEpochMs = 2_000L,
            isExplicitUserCapture = false
        )
        assertEquals(
            "Approx. area centre (±14 m): ///filled.count.soap",
            passiveDriftState.secondaryLocationReadout
        )

        // Tier 3 (> 25m): withholds 3-word address completely and keeps W3W tile STANDBY_OR_FALLBACK
        val wideIndoorState = passiveDriftState.withReconciledFix(
            fix = ReconciledFix(
                latitude = 51.75200,
                longitude = -1.25770,
                accuracyMeters = 29.6f,
                confidenceScore = 0.25f,
                locationSource = LocationSource.RAW_GPS_FALLBACK,
                what3words = "///indoor.false.precision"
            ),
            recordedAtEpochMs = 3_000L,
            isExplicitUserCapture = true
        )
        assertEquals(
            "3-word address withheld — GPS accuracy too wide (±30 m)",
            wideIndoorState.secondaryLocationReadout
        )
        assertFalse(wideIndoorState.secondaryLocationReadout.orEmpty().contains("indoor.false.precision"))
        val wideTiles = wideIndoorState.methodologyTilesAt(3_500L).associate { it.id to it.health }
        assertEquals(MethodologyHealth.STANDBY_OR_FALLBACK, wideTiles[MethodologyTileId.W3W])
    }

    /**
     * Scenario 5a (`server-attested-visual-frame-provenance`).
     */
    @Test
    fun `Scenario 5a VIS turns green strictly on server VISUAL_AND_OSM attestation`() {
        val store = InMemorySecurePreferencesStore(initialConsentGranted = true)
        var currentOutcome: Result<ReconciledFix> = Result.success(
            ReconciledFix(
                latitude = 51.75340,
                longitude = -1.25400,
                accuracyMeters = 4.0f,
                confidenceScore = 0.90f,
                locationSource = LocationSource.HOSTED_RECONCILED,
                streetAddress = "Catte Street",
                visualFrameUsed = false,
                reconciliationMode = ReconciliationMode.GPS_AND_OSM_ONLY
            )
        )
        val vm = createRc4Vm(store = store, onReconcile = { currentOutcome })
        vm.onPermissionsUpdated(hasCameraPermission = true, hasLocationPermission = true, false)

        // (1) Client takes a picture, but server attests GPS_AND_OSM_ONLY -> VIS stays STANDBY_OR_FALLBACK
        vm.onTakePicture()
        val unattestedTiles = vm.uiState.value
            .methodologyTilesAt(requireNotNull(vm.uiState.value.lastFixRecordedEpochMs))
            .associate { it.id to it.health }
        assertEquals(MethodologyHealth.STANDBY_OR_FALLBACK, unattestedTiles[MethodologyTileId.VIS])
        assertEquals(ResolutionSource.TELEMETRY_REFINED, vm.uiState.value.resolvedLocation?.resolutionSource)

        // (2) Server attests visualFrameUsed = true & VISUAL_AND_OSM -> VIS turns ACTIVE green
        currentOutcome = Result.success(
            ReconciledFix(
                latitude = 51.75340,
                longitude = -1.25400,
                accuracyMeters = 3.8f,
                confidenceScore = 0.94f,
                locationSource = LocationSource.HOSTED_RECONCILED,
                streetAddress = "Radcliffe Square",
                visualFrameUsed = true,
                reconciliationMode = ReconciliationMode.VISUAL_AND_OSM
            )
        )
        vm.openCameraFrame()
        vm.onTakePicture()
        val attestedTiles = vm.uiState.value
            .methodologyTilesAt(requireNotNull(vm.uiState.value.lastFixRecordedEpochMs))
            .associate { it.id to it.health }
        assertEquals(MethodologyHealth.ACTIVE, attestedTiles[MethodologyTileId.VIS])
        assertEquals(
            ResolutionSource.VISUAL_AND_TELEMETRY_FUSION,
            vm.uiState.value.resolvedLocation?.resolutionSource
        )
    }

    /**
     * Scenario 5b (`indoor-non-landmark-fallback-and-byok-error-honesty`).
     */
    @Test
    fun `Scenario 5b indoor non-landmark fallback stays clean and AQ BYOK 401 surfaces warning`() {
        val store = InMemorySecurePreferencesStore(
            initialConsentGranted = true,
            initialGeminiApiKey = "AQ.personal-vertex-key"
        )
        var currentOutcome: Result<ReconciledFix> = Result.success(
            ReconciledFix(
                latitude = 51.75200,
                longitude = -1.25770,
                accuracyMeters = 28.0f,
                confidenceScore = 0.20f,
                locationSource = LocationSource.RAW_GPS_FALLBACK,
                streetAddress = null,
                visualFrameUsed = false,
                reconciliationMode = ReconciliationMode.RAW_GPS_FALLBACK
            )
        )
        val vm = createRc4Vm(store = store, onReconcile = { currentOutcome })
        vm.onPermissionsUpdated(hasCameraPermission = true, hasLocationPermission = true, false)

        // (1) Indoor non-landmark shot returns RAW_GPS_FALLBACK -> zero street or landmark fabricated
        vm.onTakePicture()
        val indoorState = vm.uiState.value
        assertEquals(LocationSource.RAW_GPS_FALLBACK, indoorState.locationSource)
        assertNull(indoorState.visibleStreetAddress)
        assertNull(indoorState.matchedLandmarkName)
        assertNull(indoorState.groundingSentence)

        // (2) Invalid personal BYOK Gemini key (Vertex AQ. key) returns HTTP 401 USER_BYOK_INVALID ->
        // surfaces USER_BYOK warning dialog rather than degrading silently
        currentOutcome = Result.failure(
            SpatialQuotaException(
                SpatialQuotaFailure(
                    httpStatus = 401,
                    errorCode = SpatialQuotaErrorCode.USER_BYOK_INVALID,
                    exhaustedService = QuotaChannel.GEMINI_SPATIAL,
                    exhaustedScope = QuotaScope.USER_BYOK,
                    retryable = false,
                    resupplyWindowHours = null
                )
            )
        )
        vm.onFindMeClick()
        val byokInvalidDialog = vm.uiState.value.activeQuotaWarningDialog
        assertNotNull(byokInvalidDialog)
        assertEquals(QuotaChannel.GEMINI_SPATIAL, byokInvalidDialog?.channel)
        assertEquals(QuotaScope.USER_BYOK, byokInvalidDialog?.scope)
    }

    private fun createRc4Vm(
        store: InMemorySecurePreferencesStore,
        onReconcile: (maya.domain.reconcile.SpatialSnapshot) -> Result<ReconciledFix>
    ): GuidanceViewModel {
        val locationProvider = object : LocationProvider {
            override fun isLocationEnabled(): Boolean = true
            override suspend fun getCurrentFix(maxAgeMs: Long, timeoutMs: Long): GuidanceResult<GpsFix> =
                GuidanceResult.Success(
                    GpsFix(51.75200, -1.25770, null, 28f, null, 150L, 1_700_000_000_000L)
                )
        }
        val cellularProvider = object : CellularTelemetryProvider {
            override suspend fun collectCellularTelemetry(timeoutMs: Long): CellularTelemetry? = null
        }
        val networkProvider = object : NetworkConnectivityProvider {
            override fun isOnline(): Boolean = true
        }
        val resolveUseCase = ResolveGuidanceLocationUseCase(
            locationProvider = locationProvider,
            cellularProvider = cellularProvider,
            edgeClient = LocalGpsAnchoredEdgeClient()
        )
        val reconcileUseCase = ReconcileLocationUseCase(
            repository = { snapshot -> onReconcile(snapshot) },
            locationProvider = locationProvider,
            cellularProvider = cellularProvider,
            networkProvider = networkProvider
        )
        return GuidanceViewModel(
            preferencesStore = store,
            cameraCaptureGateway = object : CameraCaptureGateway {
                override suspend fun captureAndProcess(): GuidanceResult<EncodedSpatialImage> =
                    GuidanceResult.Success(
                        EncodedSpatialImage(
                            widthPx = 100,
                            heightPx = 100,
                            base64Data = "dGVzdA==",
                            thumbnailArgbPixels = IntArray(10_000) { 0xFF808080.toInt() }
                        )
                    )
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
            externalScope = testScope
        )
    }
}

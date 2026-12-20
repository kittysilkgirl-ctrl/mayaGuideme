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
import maya.domain.quota.QuotaChannel
import maya.domain.quota.QuotaScope
import maya.domain.reconcile.ComparableWaypoint
import maya.domain.reconcile.LocationSource
import maya.domain.reconcile.ReconciledFix
import maya.domain.reconcile.SpatialReconciliationRepository
import maya.domain.usecase.ReconcileLocationUseCase
import maya.domain.usecase.ResolveGuidanceLocationUseCase
import maya.ui.onboarding.ByokDialogCopy
import maya.ui.onboarding.OnboardingStep
import maya.ui.onboarding.OnboardingViewModel
import maya.ui.onboarding.TelemetryConsentCopy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 1:1 BDD JUnit test suite mapped directly to `.okf/requirements/rc2-gold-review-hardening.yaml`
 * Scenarios 1 through 8 (`0.1.0-rc2` Gold-review hardening gate).
 */
class Rc2GoldReviewHardeningTest {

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
     * Scenario 1 (`calm-sequential-first-run-without-byok-interruption`).
     */
    @Test
    fun `Scenario 1 first-run consent closes cleanly skips BYOK and suppresses premature denied banner`() =
        runBlocking {
            // Given: first launch with consentGranted == false
            val store = InMemorySecurePreferencesStore(initialConsentGranted = false)
            val onboardingVm = OnboardingViewModel(store, testScope)
            val guidanceVm = createGuidanceVm(store)
            assertEquals(OnboardingStep.ConsentRequired, onboardingVm.uiState.value.step)
            assertNull(guidanceVm.uiState.value.permissionMessage)

            // When: user reads and agrees to the mandatory telemetry consent dialog
            onboardingVm.acceptConsent()
            guidanceVm.onPermissionPromptStarted(hasCameraPermission = false, hasLocationPermission = false)

            // Then: consent persisted, consent dialog closed, no BYOK shown, no premature denied banner
            assertTrue(store.consentGrantedFlow.first())
            assertFalse(onboardingVm.uiState.value.showConsentDialog)
            assertFalse(onboardingVm.uiState.value.showByokSetup)
            assertEquals(OnboardingStep.PermissionRequest, onboardingVm.uiState.value.step)
            assertNull(guidanceVm.uiState.value.permissionMessage)

            // And only after an explicit permission decline does the calm permission notice appear
            onboardingVm.onRuntimePermissionsResolved()
            guidanceVm.onPermissionsUpdated(false, false, isPermanentlyDenied = false)
            assertEquals(OnboardingStep.Ready, onboardingVm.uiState.value.step)
            assertEquals(GuidanceViewModel.PERMISSION_DENIED_MESSAGE, guidanceVm.uiState.value.permissionMessage)
        }

    /**
     * Scenario 2 (`byok-api-keys-configured-exclusively-in-settings`).
     */
    @Test
    fun `Scenario 2 BYOK lives in Settings with managed maya-spatial-edge copy and zero Shared free keys`() =
        runBlocking {
            // Given: user completed first-run consent and is on the main screen
            val store = InMemorySecurePreferencesStore(initialConsentGranted = true)
            val onboardingVm = OnboardingViewModel(store, testScope)
            onboardingVm.onRuntimePermissionsResolved()
            assertFalse(onboardingVm.uiState.value.showByokSetup)

            // When: user opens Settings -> Personal API Keys (Optional) and saves/clears keys
            onboardingVm.openByokSettings()
            assertTrue(onboardingVm.uiState.value.showByokSetup)
            assertFalse(onboardingVm.uiState.value.showConsentDialog)

            val allByokCopy = listOf(
                ByokDialogCopy.TITLE,
                ByokDialogCopy.MANAGED_EDGE_EXPLANATION,
                ByokDialogCopy.GEMINI_SUPPORTING,
                ByokDialogCopy.WHAT3WORDS_SUPPORTING,
                QuotaWarningDialogUiModel.SHARED_GEMINI_BODY,
                QuotaWarningDialogUiModel.SHARED_W3W_BODY
            ).joinToString(" ")

            // Then: zero "Shared free keys", explains managed maya-spatial-edge + Tink AES-256 + TLS headers
            assertFalse(allByokCopy.contains("Shared free keys", ignoreCase = true))
            assertTrue(ByokDialogCopy.MANAGED_EDGE_EXPLANATION.contains("maya-spatial-edge"))
            assertTrue(ByokDialogCopy.MANAGED_EDGE_EXPLANATION.contains("Tink AES-256"))
            assertTrue(ByokDialogCopy.MANAGED_EDGE_EXPLANATION.contains("TLS request headers"))

            onboardingVm.saveByokKeys("  user-gem-key  ", "  user-w3w-key  ")
            assertFalse(onboardingVm.uiState.value.showByokSetup)
            assertEquals("user-gem-key", store.geminiApiKeyFlow.first())
            assertEquals("user-w3w-key", store.what3wordsApiKeyFlow.first())
        }

    /**
     * Scenario 3 (`zero-embedded-secrets-in-apk-release-gate`).
     */
    @Test
    fun `Scenario 3 BuildConfig exposes 0_1_0-rc2 and public HTTPS endpoint with zero secret fields`() {
        // Given / When: inspecting compiled BuildConfig metadata
        val fieldNames = BuildConfig::class.java.declaredFields.map { it.name }

        // Then: version is on 0.1.0*, only public HTTPS edge base URL exists, zero key/token fields
        assertTrue(BuildConfig.VERSION_NAME.startsWith("0.1.0"))
        assertTrue(BuildConfig.MAYA_EDGE_BASE_URL.startsWith("https://"))
        assertFalse(fieldNames.any { it.contains("API_KEY", ignoreCase = true) })
        assertFalse(fieldNames.any { it.contains("BEARER", ignoreCase = true) })
        assertFalse(fieldNames.any { it.contains("GEMINI", ignoreCase = true) })
        assertFalse(fieldNames.any { it.contains("WHAT3WORDS", ignoreCase = true) })
    }

    /**
     * Scenario 4 (`accurate-privacy-and-storage-disclosure`).
     */
    @Test
    fun `Scenario 4 Consent and About disclosures avoid never-stored absolutes and list logs and caches`() {
        // Given / When: inspecting Consent and About privacy & storage summaries
        val disclosures = listOf(
            TelemetryConsentCopy.BODY,
            MayaAboutCopy.PRIVACY_AND_STORAGE_DISCLOSURE
        )

        // Then: each disclosure satisfies Scenario 4's exact truthfulness contract
        for (copy in disclosures) {
            assertFalse(copy.contains("All data is never stored", ignoreCase = true))
            assertFalse(copy.contains("is never stored.", ignoreCase = true))
            assertTrue(copy.contains("Raw colour photos are never stored or uploaded"))
            assertTrue(copy.contains("768px"))
            assertTrue(copy.contains("maya-spatial-edge does not write user frames or coordinates to a database"))
            assertTrue(copy.contains("infrastructure request logs"))
            assertTrue(copy.contains("Gemini"))
            assertTrue(copy.contains("what3words"))
            assertTrue(copy.contains("Overpass"))
            assertTrue(copy.contains("OS crash telemetry"))
            assertTrue(copy.contains("OpenStreetMap tile caches"))
        }
    }

    /**
     * Scenario 5 (`honest-grounding-copy-replaces-safety-claim`).
     */
    @Test
    fun `Scenario 5 grounding copy uses Take your time and non-emergency notice without You are safe`() {
        // Given / When: inspecting all onboarding, main screen, quota, and About copy
        val allUiCopy = listOf(
            TelemetryConsentCopy.BODY,
            MayaAboutCopy.METHODOLOGY_SUMMARY,
            MayaAboutCopy.PRIVACY_AND_STORAGE_DISCLOSURE,
            MayaAboutCopy.SAFETY_BOUNDARY,
            GuidanceScreenCopy.CALM_GROUNDING_BOUNDARY,
            QuotaWarningDialogUiModel.forTransition(
                QuotaChannel.GEMINI_SPATIAL,
                QuotaScope.SHARED_FREE_TIER,
                isInvalidKey = false
            ).body
        ).joinToString("\n")

        // Then: "You are safe" never appears; "Take your time" and non-emergency notice are present
        assertFalse(allUiCopy.contains("You are safe", ignoreCase = true))
        assertTrue(TelemetryConsentCopy.BODY.contains("Take your time"))
        assertTrue(MayaAboutCopy.METHODOLOGY_SUMMARY.contains("Take your time"))
        assertTrue(GuidanceScreenCopy.CALM_GROUNDING_BOUNDARY.contains("Take your time"))
        assertTrue(GuidanceScreenCopy.CALM_GROUNDING_BOUNDARY.contains("not for emergency use"))
    }

    /**
     * Scenario 6 (`exact-coordinates-hidden-by-default`).
     */
    @Test
    fun `Scenario 6 exact latitude and longitude default visible and hide or reveal on manual toggle`() =
        runBlocking {
            // Given: live GPS fix with unset show_exact_coordinates (DEC-007 / DEC-008 default true)
            val store = InMemorySecurePreferencesStore(initialConsentGranted = true)
            val vm = createGuidanceVm(store)
            vm.onPermissionsUpdated(hasCameraPermission = false, hasLocationPermission = true, false)

            // When: main map screen resolves a location fix
            vm.onFindMeClick()
            val defaultState = vm.uiState.value

            // Then: exact location text is visible by default and calm toggle offers manual hide
            assertTrue(defaultState.showExactCoordinates)
            assertEquals("51.75200, -1.25770", defaultState.visibleExactCoordinates)
            assertEquals("51.75200, -1.25770", defaultState.secondaryLocationReadout)
            assertEquals("Hide exact location text", defaultState.exactCoordinatesToggleLabel)

            // When: user manually taps "Hide exact location text", then shows them again
            vm.toggleExactCoordinates()
            assertFalse(store.showExactCoordinatesFlow.first())
            assertNull(vm.uiState.value.visibleExactCoordinates)
            assertNull(vm.uiState.value.secondaryLocationReadout)
            assertEquals("Show exact location text", vm.uiState.value.exactCoordinatesToggleLabel)

            vm.toggleExactCoordinates()
            assertTrue(store.showExactCoordinatesFlow.first())
            assertEquals("51.75200, -1.25770", vm.uiState.value.visibleExactCoordinates)
        }

    /**
     * Scenario 7 (`reconciled-spatial-result-displays-full-grounding-contract`).
     */
    @Test
    fun `Scenario 7 reconciled outdoor result surfaces accuracy confidence landmark and grounding sentence`() {
        // Given: consented outdoor scene where maya-spatial-edge returns HTTP 200 reconciled LocationProof
        val store = InMemorySecurePreferencesStore(initialConsentGranted = true)
        val waypoint = ComparableWaypoint(
            name = "Radcliffe Camera",
            category = "historic",
            latitude = 51.7534,
            longitude = -1.2540,
            distanceMeters = 18f,
            bearingDegrees = 90f
        )
        val vm = createGuidanceVm(
            store = store,
            repository = {
                Result.success(
                    ReconciledFix(
                        latitude = 51.75330,
                        longitude = -1.25410,
                        accuracyMeters = 4.2f,
                        confidenceScore = 0.91f,
                        locationSource = LocationSource.HOSTED_RECONCILED,
                        comparableWaypoints = listOf(waypoint),
                        streetAddress = "Radcliffe Square, Oxford"
                    )
                )
            }
        )
        vm.onPermissionsUpdated(true, true, false)

        // When: user captures outdoor scene and ViewModel updates GuidanceUiState
        vm.onTakePicture()
        val state = vm.uiState.value

        // Then: accuracy radius, confidence %, OSM landmark, grounding sentence, and exact coords render
        assertEquals(4, state.accuracyRadiusMeters)
        assertEquals(91, state.confidencePercent)
        assertEquals("Radcliffe Camera", state.matchedLandmarkName)
        assertTrue(state.groundingSentence.orEmpty().contains("Radcliffe Camera"))
        assertTrue(state.groundingSentence.orEmpty().contains("Take your time"))
        assertEquals("51.75330, -1.25410", state.visibleExactCoordinates)
    }

    /**
     * Scenario 8 (`indoor-or-offline-fallback-remains-honest-without-fabricated-matches`).
     */
    @Test
    fun `Scenario 8 indoor or offline fallback shows Local GPS fallback with heading and zero fabrication`() {
        // Given: indoor capture where edge cannot verify visual landmarks and returns RAW_GPS_FALLBACK
        val store = InMemorySecurePreferencesStore(initialConsentGranted = true)
        val vm = createGuidanceVm(
            store = store,
            isOnline = true,
            repository = {
                Result.success(
                    ReconciledFix(
                        latitude = 51.75200,
                        longitude = -1.25770,
                        accuracyMeters = 11.6f,
                        confidenceScore = 0.75f,
                        locationSource = LocationSource.RAW_GPS_FALLBACK,
                        comparableWaypoints = listOf(
                            ComparableWaypoint("Unverified Guess", "building", 51.75, -1.25, 10f, 90f)
                        ),
                        streetAddress = "Unverified Street",
                        matchedLandmarkName = "Unverified Landmark",
                        groundingSentence = "Unverified sentence"
                    )
                )
            }
        )
        vm.onPermissionsUpdated(true, true, false)

        // When: user captures frame indoors
        vm.onTakePicture()
        val state = vm.uiState.value

        // Then: "Local GPS fallback" + live heading + local hardware GPS accuracy (6m); zero fabrication
        assertTrue(state.isLocalGpsFallback)
        assertTrue(state.reconciliationStatusText.orEmpty().contains("Local GPS fallback"))
        assertTrue(state.reconciliationStatusText.orEmpty().contains("E 090°"))
        assertEquals(6, state.accuracyRadiusMeters)
        assertNull(state.confidencePercent)
        assertNull(state.matchedLandmarkName)
        assertNull(state.groundingSentence)
        assertNull(state.visibleStreetAddress)
        assertTrue(state.comparableWaypoints.isEmpty())
        assertEquals("51.75200, -1.25770", state.visibleExactCoordinates)
    }

    private fun createGuidanceVm(
        store: InMemorySecurePreferencesStore,
        isOnline: Boolean = true,
        repository: SpatialReconciliationRepository? = null
    ): GuidanceViewModel {
        val locationProvider = object : LocationProvider {
            override fun isLocationEnabled(): Boolean = true
            override suspend fun getCurrentFix(maxAgeMs: Long, timeoutMs: Long): GuidanceResult<GpsFix> =
                GuidanceResult.Success(GpsFix(51.75200, -1.25770, 62.0, 6.0f, 0f, 50L, 1_797_373_200_000L))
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
        val reconcileUseCase = repository?.let {
            ReconcileLocationUseCase(it, locationProvider, cellularProvider, networkProvider)
        }
        return GuidanceViewModel(
            preferencesStore = store,
            cameraCaptureGateway = object : CameraCaptureGateway {
                override suspend fun captureAndProcess(): GuidanceResult<EncodedSpatialImage> =
                    GuidanceResult.Success(
                        EncodedSpatialImage(
                            widthPx = 4,
                            heightPx = 4,
                            base64Data = "dGVzdA==",
                            thumbnailArgbPixels = IntArray(16) { 0xFF808080.toInt() }
                        )
                    )
            },
            interactors = GuidanceInteractors(resolveUseCase, reconcileUseCase),
            compassSensorProvider = object : CompassSensorProvider {
                override fun observeHeading(): Flow<GuidanceResult<CompassHeading>> =
                    flowOf(GuidanceResult.Success(CompassHeading(90f, CompassAccuracy.HIGH)))
            },
            networkConnectivityProvider = networkProvider,
            externalScope = testScope
        )
    }
}

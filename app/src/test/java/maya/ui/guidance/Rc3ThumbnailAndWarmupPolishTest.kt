package maya.ui.guidance

import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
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
import maya.domain.model.GuidanceError
import maya.domain.model.GuidanceResult
import maya.domain.reconcile.ComparableWaypoint
import maya.domain.reconcile.LocationSource
import maya.domain.reconcile.ReconciledFix
import maya.domain.reconcile.SpatialReconciliationRepository
import maya.domain.reconcile.SpatialSnapshot
import maya.domain.usecase.ReconcileLocationUseCase
import maya.domain.usecase.ResolveGuidanceLocationUseCase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 1:1 BDD JUnit suite mapped directly to `.okf/requirements/rc3-thumbnail-and-warmup-polish.yaml`
 * Scenarios 2 & 3 (`0.1.0-rc3` thumbnail persistence and zero-cost Cloud Run pre-warm).
 */
class Rc3ThumbnailAndWarmupPolishTest {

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
    fun `release versionName has 0_1_0-rc prefix and MAYA_EDGE_BASE_URL uses HTTPS`() {
        assertTrue(BuildConfig.VERSION_NAME.startsWith("0.1.0-rc"))
        assertTrue(BuildConfig.MAYA_EDGE_BASE_URL.startsWith("https://"))
    }

    /**
     * Scenario 2 (`thumbnail-persists-across-reconciliation-and-fallback`) — retention paths.
     */
    @Test
    fun `Scenario 2a capturedThumbnail stays visible after HOSTED_RECONCILED and RAW_GPS_FALLBACK settle`() =
        runBlocking {
            val store = InMemorySecurePreferencesStore(initialConsentGranted = true)
            var nextSource = LocationSource.HOSTED_RECONCILED
            val repo = FakeWarmUpAndReconcileRepo(
                onReconcile = { Result.success(sampleFix(source = nextSource)) }
            )
            val vm = createRc3GuidanceVm(store = store, repo = repo, isOnlineProvider = { true })
            vm.onPermissionsUpdated(
                hasCameraPermission = true,
                hasLocationPermission = true,
                isPermanentlyDenied = false
            )

            // When (1): user captures a scene that settles as HOSTED_RECONCILED
            vm.onTakePicture()
            val hostedState = vm.uiState.value

            // Then (1): 100.dp B&W thumbnail remains non-null alongside HOSTED_RECONCILED readout
            assertEquals(LocationSource.HOSTED_RECONCILED, hostedState.locationSource)
            assertFalse(hostedState.isResolving)
            assertFalse(hostedState.isReconciling)
            assertNotNull(hostedState.capturedThumbnail)
            assertEquals(100, hostedState.capturedThumbnail?.widthPx)

            // When (2): user captures another scene that settles as Local GPS fallback (RAW_GPS_FALLBACK)
            nextSource = LocationSource.RAW_GPS_FALLBACK
            vm.openCameraFrame()
            vm.onTakePicture()
            val fallbackState = vm.uiState.value

            // Then (2): 100.dp B&W thumbnail also stays visible alongside Local GPS fallback
            assertEquals(LocationSource.RAW_GPS_FALLBACK, fallbackState.locationSource)
            assertTrue(fallbackState.isLocalGpsFallback)
            assertTrue(fallbackState.reconciliationStatusText.orEmpty().contains("Local GPS fallback"))
            assertNotNull(fallbackState.capturedThumbnail)
        }

    /**
     * Scenario 2 (`thumbnail-persists-across-reconciliation-and-fallback`) — explicit clear triggers.
     */
    @Test
    fun `Scenario 2b capturedThumbnail clears on FindMe bind or capture error and error or quota dismissal`() =
        runBlocking {
            val store = InMemorySecurePreferencesStore(initialConsentGranted = true)
            var captureSucceeds = true
            val repo = FakeWarmUpAndReconcileRepo(
                onReconcile = { Result.success(sampleFix(LocationSource.HOSTED_RECONCILED)) }
            )
            val vm = createRc3GuidanceVm(
                store = store,
                repo = repo,
                isOnlineProvider = { true },
                captureProvider = {
                    if (captureSucceeds) {
                        GuidanceResult.Success(sampleEncodedImage())
                    } else {
                        GuidanceResult.Failure(GuidanceError.CameraUnavailable("Shutter busy"))
                    }
                }
            )
            vm.onPermissionsUpdated(true, true, false)

            // 1. Capture -> thumbnail visible -> fresh photo-less Find Me clears thumbnail
            vm.onTakePicture()
            assertNotNull(vm.uiState.value.capturedThumbnail)
            vm.onFindMeClick()
            assertNull(vm.uiState.value.capturedThumbnail)

            // 2. Capture -> thumbnail visible -> camera bind failure clears thumbnail
            vm.openCameraFrame()
            vm.onTakePicture()
            assertNotNull(vm.uiState.value.capturedThumbnail)
            vm.onCameraBindFailed()
            assertNull(vm.uiState.value.capturedThumbnail)
            vm.dismissErrorDialog()

            // 3. Capture -> thumbnail visible -> capture failure clears thumbnail via withResolutionFailure
            vm.openCameraFrame()
            vm.onTakePicture()
            assertNotNull(vm.uiState.value.capturedThumbnail)
            captureSucceeds = false
            vm.openCameraFrame()
            vm.onTakePicture()
            assertNull(vm.uiState.value.capturedThumbnail)
            assertNotNull(vm.uiState.value.errorDialogMessage)
            vm.dismissErrorDialog()
            assertNull(vm.uiState.value.errorDialogMessage)

            // 4. Legacy quota dialog dismissal clears any active thumbnail
            captureSucceeds = true
            vm.openCameraFrame()
            vm.onTakePicture()
            assertNotNull(vm.uiState.value.capturedThumbnail)
            vm.mutableUiState.update { it.copy(quotaDialogUrl = "https://aistudio.google.com/apikey") }
            vm.dismissQuotaDialog()
            assertNull(vm.uiState.value.capturedThumbnail)
            assertNull(vm.uiState.value.quotaDialogUrl)
        }

    /**
     * Scenario 3 (`consent-gated-online-cloud-run-health-prewarm`) — privacy & offline gates.
     */
    @Test
    fun `Scenario 3a warmUp never runs when consentGranted is false or device is offline`() =
        runBlocking {
            var isOnline = true
            val unconsentedStore = InMemorySecurePreferencesStore(initialConsentGranted = false)
            val repo1 = FakeWarmUpAndReconcileRepo()
            val vmUnconsented = createRc3GuidanceVm(
                store = unconsentedStore,
                repo = repo1,
                isOnlineProvider = { isOnline }
            )
            vmUnconsented.onPermissionsUpdated(true, true, false)
            vmUnconsented.onForegroundSessionStarted()
            vmUnconsented.openCameraFrame()
            assertEquals(0, repo1.warmUpCalls)

            // Offline even WITH consentGranted == true -> 0 warmUp calls
            isOnline = false
            val consentedStore = InMemorySecurePreferencesStore(initialConsentGranted = true)
            val repo2 = FakeWarmUpAndReconcileRepo()
            val vmOffline = createRc3GuidanceVm(
                store = consentedStore,
                repo = repo2,
                isOnlineProvider = { isOnline }
            )
            vmOffline.onPermissionsUpdated(true, true, false)
            vmOffline.onForegroundSessionStarted()
            vmOffline.openCameraFrame()
            assertEquals(0, repo2.warmUpCalls)
        }

    /**
     * Scenario 3 (`consent-gated-online-cloud-run-health-prewarm`) — once-per-session & silent error handling.
     */
    @Test
    fun `Scenario 3b warmUp runs once per foreground session wakes on camera open if deferred and swallows errors`() =
        runBlocking {
            var isOnline = false
            var shouldThrow = true
            val store = InMemorySecurePreferencesStore(initialConsentGranted = true)
            val repo = FakeWarmUpAndReconcileRepo(
                onWarmUp = {
                    if (shouldThrow) throw IOException("Cold start network hiccup")
                    true
                }
            )
            val vm = createRc3GuidanceVm(
                store = store,
                repo = repo,
                isOnlineProvider = { isOnline }
            )
            vm.onPermissionsUpdated(true, true, false)
            assertEquals(0, repo.warmUpCalls)

            // Device comes online and user opens live camera frame -> warms once & swallows IOException
            isOnline = true
            vm.dismissCameraFrame()
            vm.openCameraFrame()
            assertEquals(1, repo.warmUpCalls)
            assertNull(vm.uiState.value.errorDialogMessage)
            assertNull(vm.uiState.value.activeQuotaWarningDialog)

            // Repeated camera opens within the same foreground session do NOT spam /health
            vm.dismissCameraFrame()
            vm.openCameraFrame()
            assertEquals(1, repo.warmUpCalls)

            // Returning from background starts a new foreground session -> warms once again
            shouldThrow = false
            vm.onForegroundSessionStarted()
            assertEquals(2, repo.warmUpCalls)
            vm.openCameraFrame()
            assertEquals(2, repo.warmUpCalls)
        }

    private fun createRc3GuidanceVm(
        store: InMemorySecurePreferencesStore,
        repo: SpatialReconciliationRepository,
        isOnlineProvider: () -> Boolean,
        captureProvider: suspend () -> GuidanceResult<EncodedSpatialImage> = {
            GuidanceResult.Success(sampleEncodedImage())
        }
    ): GuidanceViewModel {
        val locationProvider = object : LocationProvider {
            override fun isLocationEnabled(): Boolean = true
            override suspend fun getCurrentFix(maxAgeMs: Long, timeoutMs: Long): GuidanceResult<GpsFix> =
                GuidanceResult.Success(
                    GpsFix(51.75200, -1.25770, 65.0, 6.4f, 0f, 90L, 1_797_373_200_000L)
                )
        }
        val cellularProvider = object : CellularTelemetryProvider {
            override suspend fun collectCellularTelemetry(timeoutMs: Long): CellularTelemetry? = null
        }
        val networkProvider = object : NetworkConnectivityProvider {
            override fun isOnline(): Boolean = isOnlineProvider()
        }
        val resolveUseCase = ResolveGuidanceLocationUseCase(
            locationProvider = locationProvider,
            cellularProvider = cellularProvider,
            edgeClient = LocalGpsAnchoredEdgeClient()
        )
        val reconcileUseCase = ReconcileLocationUseCase(
            repository = repo,
            locationProvider = locationProvider,
            cellularProvider = cellularProvider,
            networkProvider = networkProvider
        )
        return GuidanceViewModel(
            preferencesStore = store,
            cameraCaptureGateway = object : CameraCaptureGateway {
                override suspend fun captureAndProcess(): GuidanceResult<EncodedSpatialImage> =
                    captureProvider()
            },
            interactors = GuidanceInteractors(
                resolveLocationUseCase = resolveUseCase,
                reconcileLocationUseCase = reconcileUseCase
            ),
            compassSensorProvider = object : CompassSensorProvider {
                override fun observeHeading(): Flow<GuidanceResult<CompassHeading>> =
                    flowOf(GuidanceResult.Success(CompassHeading(128f, CompassAccuracy.HIGH)))
            },
            networkConnectivityProvider = networkProvider,
            externalScope = testScope
        )
    }
}

private class FakeWarmUpAndReconcileRepo(
    private val onWarmUp: suspend () -> Boolean = { true },
    private val onReconcile: suspend (SpatialSnapshot) -> Result<ReconciledFix> = {
        Result.success(sampleFix(LocationSource.HOSTED_RECONCILED))
    }
) : SpatialReconciliationRepository {
    var warmUpCalls: Int = 0
        private set

    override suspend fun reconcile(snapshot: SpatialSnapshot): Result<ReconciledFix> =
        onReconcile(snapshot)

    override suspend fun warmUp(): Boolean {
        warmUpCalls += 1
        return onWarmUp()
    }
}

private fun sampleEncodedImage(): EncodedSpatialImage = EncodedSpatialImage(
    widthPx = 100,
    heightPx = 100,
    base64Data = "dGVzdA==",
    thumbnailArgbPixels = IntArray(100 * 100) { 0xFF808080.toInt() }
)

private fun sampleFix(source: LocationSource): ReconciledFix = ReconciledFix(
    latitude = 51.75340,
    longitude = -1.25400,
    accuracyMeters = 4.2f,
    confidenceScore = if (source == LocationSource.HOSTED_RECONCILED) 0.92f else 0.0f,
    locationSource = source,
    comparableWaypoints = if (source == LocationSource.HOSTED_RECONCILED) {
        listOf(
            ComparableWaypoint("Radcliffe Camera", "historic", 51.7534, -1.2540, 18f, 128f)
        )
    } else {
        emptyList()
    },
    headingToDestinationDeg = null,
    distanceToDestinationMeters = null,
    streetAddress = if (source == LocationSource.HOSTED_RECONCILED) "Radcliffe Square, Oxford" else null,
    what3words = if (source == LocationSource.HOSTED_RECONCILED) "///filled.count.soap" else null
)

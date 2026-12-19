package maya.ui.guidance

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import maya.core.storage.InMemorySecurePreferencesStore
import maya.domain.camera.CameraCaptureGateway
import maya.domain.edge.LocalGpsAnchoredEdgeClient
import maya.domain.image.EncodedSpatialImage
import maya.domain.location.CellularTelemetryProvider
import maya.domain.location.CompassSensorProvider
import maya.domain.location.LocationProvider
import maya.domain.location.NetworkConnectivityProvider
import maya.domain.location.NoOpWhat3WordsResolver
import maya.domain.location.What3WordsResolver
import maya.domain.model.CellularTelemetry
import maya.domain.model.CompassAccuracy
import maya.domain.model.CompassHeading
import maya.domain.model.GpsFix
import maya.domain.model.GuidanceResult
import maya.domain.model.ResolutionSource
import maya.domain.quota.QUOTA_RESUPPLY_WINDOW_MS
import maya.domain.quota.QuotaChannel
import maya.domain.quota.QuotaLatchStatus
import maya.domain.quota.QuotaScope
import maya.domain.reconcile.LocationSource
import maya.domain.reconcile.ReconciledFix
import maya.domain.reconcile.SpatialQuotaErrorCode
import maya.domain.reconcile.SpatialQuotaException
import maya.domain.reconcile.SpatialQuotaFailure
import maya.domain.reconcile.SpatialQuotaStatus
import maya.domain.reconcile.SpatialReconciliationRepository
import maya.domain.reconcile.What3WordsErrorReason
import maya.domain.time.QuotaClock
import maya.domain.usecase.ReconcileLocationUseCase
import maya.domain.usecase.ReconcileRuntimeOptions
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
 * 1:1 BDD JUnit test suite for [GuidanceViewModel] 24-hour edge-triggered quota latches,
 * `FakeQuotaClock` resupply re-arming, independent per-channel degradation, and FIFO dialog queue.
 *
 * Mapped directly to `pre-launch-free-keys-byok-and-release-branch.yaml` Scenarios 1 through 11.
 */
class GuidanceViewModelQuotaLatchTest {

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
     * Requirement: pre-launch-free-keys-byok-and-release-branch / Scenario 1
     * (out-of-the-box-free-tier-reconcile-zero-apk-secrets).
     */
    @Test
    fun `Scenario 1 out of the box reconciles all 5 green signals with AVAILABLE latches`() =
        runBlocking {
            // Given
            val clock = FakeQuotaClock(T0_EPOCH_MS)
            val store = InMemorySecurePreferencesStore(
                initialConsentGranted = true,
                initialGeminiApiKey = null,
                initialWhat3wordsApiKey = null
            )
            val vm = buildViewModel(
                store = store,
                clock = clock,
                repository = SpatialReconciliationRepository {
                    Result.success(healthyHostedFix(what3words = "///filled.count.soap"))
                }
            )
            vm.onPermissionsUpdated(hasCameraPermission = true, hasLocationPermission = true, false)

            // When
            vm.onTakePicture()
            val state = vm.uiState.value

            // Then
            assertNull(state.activeQuotaWarningDialog)
            assertEquals("Broad Street, Oxford", state.visibleStreetAddress)
            assertNull(state.secondaryLocationReadout)
            vm.toggleExactCoordinates()
            assertEquals("///filled.count.soap", vm.uiState.value.secondaryLocationReadout)
            assertEquals(
                QuotaLatchStatus.AVAILABLE,
                store.getQuotaWarningLatch(QuotaChannel.GEMINI_SPATIAL).status
            )
            assertEquals(
                QuotaLatchStatus.AVAILABLE,
                store.getQuotaWarningLatch(QuotaChannel.WHAT3WORDS).status
            )
            val tiles = state.methodologyTilesAt(clock.nowEpochMs()).associate { it.id to it.health }
            assertEquals(MethodologyHealth.ACTIVE, tiles[MethodologyTileId.GPS])
            assertEquals(MethodologyHealth.ACTIVE, tiles[MethodologyTileId.IMU])
            assertEquals(MethodologyHealth.ACTIVE, tiles[MethodologyTileId.OSM])
            assertEquals(MethodologyHealth.ACTIVE, tiles[MethodologyTileId.VIS])
            assertEquals(MethodologyHealth.ACTIVE, tiles[MethodologyTileId.W3W])
        }

    /**
     * Requirement: pre-launch-free-keys-byok-and-release-branch / Scenarios 4 & 5
     * (what3words-shared-quota-exceeded-first-transition-pops-once & repeat-requests-suppressed).
     */
    @Test
    fun `Scenarios 4 and 5 shared what3words exhaustion pops once and suppresses repeats`() =
        runBlocking {
            // Given: what3wordsApiKey == null, QuotaWarningLatch(WHAT3WORDS) == AVAILABLE
            val clock = FakeQuotaClock(T0_EPOCH_MS)
            val store = InMemorySecurePreferencesStore(initialConsentGranted = true)
            val w3wExhaustedRepo = sharedW3wExhaustedRepository()
            val vm1 = buildViewModel(store = store, clock = clock, repository = w3wExhaustedRepo)
            vm1.onPermissionsUpdated(true, true, false)

            // When: Request 1 returns HTTP 200 with what3words_exhausted = true
            vm1.onTakePicture()
            val firstState = vm1.uiState.value

            // Then (Scenario 4 + RC2 Scenario 6): GPS, IMU, OSM, VIS green; W3W amber; raw coords hidden
            val tiles1 = firstState.methodologyTilesAt(clock.nowEpochMs())
                .associate { it.id to it.health }
            assertEquals(MethodologyHealth.ACTIVE, tiles1[MethodologyTileId.GPS])
            assertEquals(MethodologyHealth.ACTIVE, tiles1[MethodologyTileId.IMU])
            assertEquals(MethodologyHealth.ACTIVE, tiles1[MethodologyTileId.OSM])
            assertEquals(MethodologyHealth.ACTIVE, tiles1[MethodologyTileId.VIS])
            assertEquals(MethodologyHealth.STANDBY_OR_FALLBACK, tiles1[MethodologyTileId.W3W])
            assertNull(firstState.secondaryLocationReadout)
            vm1.toggleExactCoordinates()
            assertEquals("51.75480, -1.25440", vm1.uiState.value.secondaryLocationReadout)
            vm1.toggleExactCoordinates()
            assertNull(vm1.uiState.value.secondaryLocationReadout)
            assertEquals(
                QuotaLatchStatus.EXHAUSTED_NOTIFIED,
                store.getQuotaWarningLatch(QuotaChannel.WHAT3WORDS).status
            )
            assertEquals(
                QuotaWarningDialogUiModel(
                    channel = QuotaChannel.WHAT3WORDS,
                    scope = QuotaScope.SHARED_FREE_TIER,
                    title = "3-word addresses paused for up to 24 hours",
                    primaryActionLabel = "Add Key in Settings",
                    dismissActionLabel = "OK"
                ),
                firstState.activeQuotaWarningDialog
            )

            // Given (Scenario 5): user tapped OK and clock advances +6 hours (within 24h window)
            vm1.onQuotaWarningDismissed()
            clock.advanceBy(SIX_HOURS_MS)

            // When: Request 2, ViewModel restart from SecurePreferencesStore, and Request 3 execute
            vm1.onTakePicture()
            assertNull(vm1.uiState.value.activeQuotaWarningDialog)

            val restartedVm = buildViewModel(store = store, clock = clock, repository = w3wExhaustedRepo)
            restartedVm.onPermissionsUpdated(true, true, false)
            restartedVm.onTakePicture()

            // Then (Scenario 5): activeQuotaWarningDialog remains null; W3W stays amber
            assertNull(restartedVm.uiState.value.activeQuotaWarningDialog)
            val tiles3 = restartedVm.uiState.value.methodologyTilesAt(clock.nowEpochMs())
                .associate { it.id to it.health }
            assertEquals(MethodologyHealth.STANDBY_OR_FALLBACK, tiles3[MethodologyTileId.W3W])
        }

    /**
     * Requirement: pre-launch-free-keys-byok-and-release-branch / Scenario 6
     * (gemini-shared-quota-exceeded-first-transition-pops-once-and-anchors-gps).
     */
    @Test
    fun `Scenario 6 shared Gemini 429 pops once anchors GPS clears thumbnail and resolves BYOK w3w`() =
        runBlocking {
            // Given: geminiApiKey == null, personal what3wordsApiKey saved locally, clock at T0
            val clock = FakeQuotaClock(T0_EPOCH_MS)
            val store = InMemorySecurePreferencesStore(
                initialConsentGranted = true,
                initialGeminiApiKey = null,
                initialWhat3wordsApiKey = "w3wUserKey456"
            )
            val vm = buildViewModel(
                store = store,
                clock = clock,
                repository = sharedGemini429Repository(),
                localW3wResolver = What3WordsResolver { _, _, _ -> "///local.byok.words" }
            )
            vm.onPermissionsUpdated(true, true, false)

            // When: Request 1 hits HTTP 429 SHARED_QUOTA_EXHAUSTED on GEMINI_SPATIAL
            vm.onTakePicture()
            val state1 = vm.uiState.value

            // Then: lock cleared, thumbnail persisted on Local GPS fallback (RC3 Scenario 2); GPS/IMU/W3W green
            assertFalse(state1.isResolving)
            assertFalse(state1.isReconciling)
            assertTrue(state1.isFindMeEnabled)
            assertNotNull(state1.capturedThumbnail)
            assertEquals(ResolutionSource.GPS_ANCHORED, state1.resolvedLocation?.resolutionSource)
            assertEquals(LOCAL_GPS_LAT, state1.resolvedLocation?.latitude ?: 0.0, 1e-6)
            assertNull(state1.secondaryLocationReadout)
            vm.toggleExactCoordinates()
            assertEquals("///local.byok.words", vm.uiState.value.secondaryLocationReadout)

            val tiles = state1.methodologyTilesAt(clock.nowEpochMs())
                .associate { it.id to it.health }
            assertEquals(MethodologyHealth.ACTIVE, tiles[MethodologyTileId.GPS])
            assertEquals(MethodologyHealth.ACTIVE, tiles[MethodologyTileId.IMU])
            assertEquals(MethodologyHealth.STANDBY_OR_FALLBACK, tiles[MethodologyTileId.VIS])
            assertEquals(MethodologyHealth.STANDBY_OR_FALLBACK, tiles[MethodologyTileId.OSM])
            assertEquals(MethodologyHealth.ACTIVE, tiles[MethodologyTileId.W3W])
            assertEquals(
                QuotaWarningDialogUiModel(
                    channel = QuotaChannel.GEMINI_SPATIAL,
                    scope = QuotaScope.SHARED_FREE_TIER,
                    title = "Cloud landmark checks paused for up to 24 hours",
                    helpUrl = "https://aistudio.google.com/apikey",
                    primaryActionLabel = "Add Key in Settings",
                    dismissActionLabel = "OK"
                ),
                state1.activeQuotaWarningDialog
            )
        }

    /**
     * Requirement: pre-launch-free-keys-byok-and-release-branch / Scenario 7
     * (gemini-shared-quota-exceeded-repeat-requests-suppressed).
     */
    @Test
    fun `Scenario 7 repeat shared Gemini 429 requests within 24h suppress modal warning`() =
        runBlocking {
            // Given: Request 1 latched GEMINI_SPATIAL at T0 and user dismissed the warning
            val clock = FakeQuotaClock(T0_EPOCH_MS)
            val store = InMemorySecurePreferencesStore(initialConsentGranted = true)
            val vm = buildViewModel(
                store = store,
                clock = clock,
                repository = sharedGemini429Repository()
            )
            vm.onPermissionsUpdated(true, true, false)
            vm.onTakePicture()
            assertNotNull(vm.uiState.value.activeQuotaWarningDialog)
            vm.onQuotaWarningDismissed()
            clock.advanceBy(TWO_HOURS_MS)

            // When: Requests 2 and 3 both return HTTP 429 SHARED_QUOTA_EXHAUSTED
            vm.onFindMeClick()
            assertNull(vm.uiState.value.activeQuotaWarningDialog)
            vm.onTakePicture()

            // Then: activeQuotaWarningDialog remains null; GPS & IMU green; VIS & OSM amber
            assertNull(vm.uiState.value.activeQuotaWarningDialog)
            val repeatTiles = vm.uiState.value.methodologyTilesAt(clock.nowEpochMs())
                .associate { it.id to it.health }
            assertEquals(MethodologyHealth.ACTIVE, repeatTiles[MethodologyTileId.GPS])
            assertEquals(MethodologyHealth.STANDBY_OR_FALLBACK, repeatTiles[MethodologyTileId.OSM])
        }

    /**
     * Requirement: pre-launch-free-keys-byok-and-release-branch / Scenario 8
     * (independent-per-channel-fifo-warning-queue).
     */
    @Test
    fun `Scenario 8 independent channel transitions display once in FIFO order without clobbering`() =
        runBlocking {
            // Given: both WHAT3WORDS and GEMINI_SPATIAL start AVAILABLE
            val clock = FakeQuotaClock(T0_EPOCH_MS)
            val store = InMemorySecurePreferencesStore(initialConsentGranted = true)
            var requestIndex = 0
            val w3wRepo = sharedW3wExhaustedRepository()
            val geminiRepo = sharedGemini429Repository()
            val vm = buildViewModel(
                store = store,
                clock = clock,
                repository = SpatialReconciliationRepository { req ->
                    requestIndex++
                    if (requestIndex == 1) w3wRepo.reconcile(req) else geminiRepo.reconcile(req)
                }
            )
            vm.onPermissionsUpdated(true, true, false)

            // When: Request 1 exhausts WHAT3WORDS (pop-up A), and before dismissing pop-up A,
            // Request 2 exhausts GEMINI_SPATIAL (pop-up B queued)
            vm.onFindMeClick()
            assertEquals(QuotaChannel.WHAT3WORDS, vm.uiState.value.activeQuotaWarningDialog?.channel)

            vm.onFindMeClick()
            assertEquals(QuotaChannel.WHAT3WORDS, vm.uiState.value.activeQuotaWarningDialog?.channel)

            // Then: dismissing pop-up A reveals queued pop-up B (GEMINI_SPATIAL) in FIFO order
            vm.onQuotaWarningDismissed()
            assertEquals(
                QuotaChannel.GEMINI_SPATIAL,
                vm.uiState.value.activeQuotaWarningDialog?.channel
            )

            // Dismissing pop-up B clears the queue; Request 3 enqueues zero dialogs
            vm.onQuotaWarningDismissed()
            assertNull(vm.uiState.value.activeQuotaWarningDialog)
            vm.onFindMeClick()
            assertNull(vm.uiState.value.activeQuotaWarningDialog)
        }

    /**
     * Requirement: pre-launch-free-keys-byok-and-release-branch / Scenario 9
     * (channel-recovery-or-24h-clock-expiry-rearms-latch).
     */
    @Test
    fun `Scenario 9 HTTP 200 recovery OR 24h clock expiry re-arms the one-time warning latch`() =
        runBlocking {
            // Given: GEMINI_SPATIAL transitions to EXHAUSTED_NOTIFIED at T0 and is dismissed
            val clock = FakeQuotaClock(T0_EPOCH_MS)
            val store = InMemorySecurePreferencesStore(initialConsentGranted = true)
            var geminiHealthy = false
            val gemini429Repo = sharedGemini429Repository()
            val vm = buildViewModel(
                store = store,
                clock = clock,
                repository = SpatialReconciliationRepository { req ->
                    if (geminiHealthy) {
                        Result.success(healthyHostedFix(what3words = "///filled.count.soap"))
                    } else {
                        gemini429Repo.reconcile(req)
                    }
                }
            )
            vm.onPermissionsUpdated(true, true, false)
            vm.onTakePicture()
            vm.onQuotaWarningDismissed()

            // When (Case a): subsequent request returns HTTP 200 with gemini_exhausted == false
            geminiHealthy = true
            vm.onTakePicture()

            // Then (Case a): latch resets immediately to AVAILABLE and VIS/OSM return to green
            assertEquals(
                QuotaLatchStatus.AVAILABLE,
                store.getQuotaWarningLatch(QuotaChannel.GEMINI_SPATIAL).status
            )
            val recoveredTiles = vm.uiState.value.methodologyTilesAt(clock.nowEpochMs())
                .associate { it.id to it.health }
            assertEquals(MethodologyHealth.ACTIVE, recoveredTiles[MethodologyTileId.VIS])
            assertEquals(MethodologyHealth.ACTIVE, recoveredTiles[MethodologyTileId.OSM])

            // Trigger a fresh outage at T0 + 1h, dismiss it, and test Case (b) +24h clock expiry
            clock.advanceBy(ONE_HOUR_MS)
            val outageStart = clock.nowEpochMs()
            geminiHealthy = false
            vm.onTakePicture()
            vm.onQuotaWarningDismissed()

            // When (Case b): QuotaClock advances by 24 hours and a new request hits HTTP 429
            clock.advanceBy(QUOTA_RESUPPLY_WINDOW_MS)
            vm.onTakePicture()

            // Then (Case b): expired 24h latch re-arms and pops warning once
            assertEquals(
                QuotaChannel.GEMINI_SPATIAL,
                vm.uiState.value.activeQuotaWarningDialog?.channel
            )
            assertEquals(
                outageStart + QUOTA_RESUPPLY_WINDOW_MS,
                store.getQuotaWarningLatch(QuotaChannel.GEMINI_SPATIAL).exhaustedAtEpochMs
            )
        }

    /**
     * Requirement: pre-launch-free-keys-byok-and-release-branch / Scenario 10
     * (transient-rpm-burst-does-not-latch-24h-channel-outage).
     */
    @Test
    fun `Scenario 10 TRANSIENT_RATE_BURST falls back to local GPS without 24h latch`() =
        runBlocking {
            // Given
            val clock = FakeQuotaClock(T0_EPOCH_MS)
            val store = InMemorySecurePreferencesStore(initialConsentGranted = true)
            val vm = buildViewModel(
                store = store,
                clock = clock,
                repository = SpatialReconciliationRepository {
                    Result.failure(
                        SpatialQuotaException(
                            SpatialQuotaFailure(
                                httpStatus = 429,
                                errorCode = SpatialQuotaErrorCode.TRANSIENT_RATE_BURST,
                                exhaustedService = QuotaChannel.GEMINI_SPATIAL,
                                exhaustedScope = QuotaScope.SHARED_FREE_TIER,
                                retryable = true,
                                resupplyWindowHours = null
                            )
                        )
                    )
                }
            )
            vm.onPermissionsUpdated(true, true, false)

            // When
            vm.onFindMeClick()
            val state = vm.uiState.value

            // Then: falls back to GPS for that tap, no 24h modal warning, latch remains AVAILABLE
            assertEquals(ResolutionSource.GPS_ANCHORED, state.resolvedLocation?.resolutionSource)
            assertNull(state.activeQuotaWarningDialog)
            assertEquals(
                QuotaLatchStatus.AVAILABLE,
                store.getQuotaWarningLatch(QuotaChannel.GEMINI_SPATIAL).status
            )
        }

    /**
     * Requirement: pre-launch-free-keys-byok-and-release-branch / Scenarios 2, 3, & 11
     * (personal-byok-invalid-or-exceeded-warns-once-with-user-scope & Settings edit resets).
     */
    @Test
    fun `Scenario 11 personal BYOK invalid or exceeded warns once and Settings save resets latch`() =
        runBlocking {
            // Given: user saved personal Gemini key and USER_BYOK latch is AVAILABLE
            val clock = FakeQuotaClock(T0_EPOCH_MS)
            val store = InMemorySecurePreferencesStore(
                initialConsentGranted = true,
                initialGeminiApiKey = "AIzaStubUserKey123"
            )
            var currentCode = SpatialQuotaErrorCode.USER_BYOK_INVALID
            val vm = buildViewModel(
                store = store,
                clock = clock,
                repository = SpatialReconciliationRepository {
                    val isInvalid = currentCode == SpatialQuotaErrorCode.USER_BYOK_INVALID
                    Result.failure(
                        SpatialQuotaException(
                            SpatialQuotaFailure(
                                httpStatus = if (isInvalid) 401 else 429,
                                errorCode = currentCode,
                                exhaustedService = QuotaChannel.GEMINI_SPATIAL,
                                exhaustedScope = QuotaScope.USER_BYOK,
                                retryable = false,
                                resupplyWindowHours = if (isInvalid) null else 24
                            )
                        )
                    )
                }
            )
            vm.onPermissionsUpdated(true, true, false)

            // When: maya-spatial-edge returns HTTP 401 USER_BYOK_INVALID
            vm.onFindMeClick()
            val invalidDialog = requireNotNull(vm.uiState.value.activeQuotaWarningDialog)

            // Then: names personal API key (never blaming shared free pool) and latches USER_BYOK
            assertEquals(QuotaScope.USER_BYOK, invalidDialog.scope)
            assertEquals(QuotaWarningDialogUiModel.USER_BYOK_INVALID_TITLE, invalidDialog.title)
            assertEquals(QuotaWarningDialogUiModel.USER_BYOK_INVALID_BODY, invalidDialog.body)
            assertFalse(invalidDialog.body.contains("shared free Gemini key has reached"))

            // Tapping "Add Key in Settings" clears dialog and sets isByokSettingsDialogVisible
            vm.onQuotaWarningOpenSettings()
            assertNull(vm.uiState.value.activeQuotaWarningDialog)
            assertTrue(vm.uiState.value.isByokSettingsDialogVisible)
            vm.onByokSettingsClosed()

            // Repeat request with unchanged personal key suppresses duplicate pop-up
            clock.advanceBy(ONE_HOUR_MS)
            vm.onFindMeClick()
            assertNull(vm.uiState.value.activeQuotaWarningDialog)

            // Updating personal key in Settings resets latch so USER_BYOK_QUOTA_EXHAUSTED pops once
            store.setGeminiApiKey("AIzaStubUpdated999")
            currentCode = SpatialQuotaErrorCode.USER_BYOK_QUOTA_EXHAUSTED
            vm.onFindMeClick()
            val quotaDialog = requireNotNull(vm.uiState.value.activeQuotaWarningDialog)
            assertEquals(QuotaScope.USER_BYOK, quotaDialog.scope)
            assertEquals(QuotaWarningDialogUiModel.USER_BYOK_QUOTA_TITLE, quotaDialog.title)
            assertEquals(QuotaWarningDialogUiModel.USER_BYOK_QUOTA_BODY, quotaDialog.body)
        }

    private fun sharedW3wExhaustedRepository() = SpatialReconciliationRepository {
        Result.success(
            healthyHostedFix(
                what3words = null,
                quotaStatus = SpatialQuotaStatus(
                    geminiExhausted = false,
                    what3wordsExhausted = true,
                    exhaustedScope = QuotaScope.SHARED_FREE_TIER,
                    what3wordsErrorReason = What3WordsErrorReason.QUOTA_EXCEEDED,
                    resupplyWindowHours = 24
                )
            )
        )
    }

    private fun sharedGemini429Repository() = SpatialReconciliationRepository {
        Result.failure(
            SpatialQuotaException(
                SpatialQuotaFailure(
                    httpStatus = 429,
                    errorCode = SpatialQuotaErrorCode.SHARED_QUOTA_EXHAUSTED,
                    exhaustedService = QuotaChannel.GEMINI_SPATIAL,
                    exhaustedScope = QuotaScope.SHARED_FREE_TIER,
                    retryable = false,
                    resupplyWindowHours = 24
                )
            )
        )
    }

    private fun buildViewModel(
        store: InMemorySecurePreferencesStore,
        clock: FakeQuotaClock,
        repository: SpatialReconciliationRepository,
        localW3wResolver: What3WordsResolver = NoOpWhat3WordsResolver
    ): GuidanceViewModel {
        val locationProvider = object : LocationProvider {
            override fun isLocationEnabled(): Boolean = true
            override suspend fun getCurrentFix(
                maxAgeMs: Long,
                timeoutMs: Long
            ): GuidanceResult<GpsFix> = GuidanceResult.Success(
                GpsFix(LOCAL_GPS_LAT, LOCAL_GPS_LON, 62.0, 5.0f, 0f, 50L, clock.nowEpochMs())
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
            repository = repository,
            locationProvider = locationProvider,
            cellularProvider = cellularProvider,
            networkProvider = networkProvider,
            options = ReconcileRuntimeOptions(
                what3WordsResolver = localW3wResolver,
                quotaClock = clock
            )
        )
        return GuidanceViewModel(
            preferencesStore = store,
            cameraCaptureGateway = FakeCameraGateway(),
            interactors = GuidanceInteractors(
                resolveLocationUseCase = resolveUseCase,
                reconcileLocationUseCase = reconcileUseCase,
                quotaClock = clock
            ),
            compassSensorProvider = StaticCompassSensorProvider(),
            networkConnectivityProvider = networkProvider,
            externalScope = testScope
        )
    }

    private fun healthyHostedFix(
        what3words: String?,
        quotaStatus: SpatialQuotaStatus = SpatialQuotaStatus(
            geminiExhausted = false,
            what3wordsExhausted = false,
            exhaustedScope = null,
            what3wordsErrorReason = null,
            resupplyWindowHours = 24
        )
    ) = ReconciledFix(
        latitude = RECONCILED_LAT,
        longitude = RECONCILED_LON,
        accuracyMeters = 3.8f,
        confidenceScore = 0.94f,
        locationSource = LocationSource.HOSTED_RECONCILED,
        streetAddress = "Broad Street, Oxford",
        what3words = what3words,
        quotaStatus = quotaStatus,
        visualFrameUsed = true
    )

    private class FakeCameraGateway : CameraCaptureGateway {
        override suspend fun captureAndProcess(): GuidanceResult<EncodedSpatialImage> =
            GuidanceResult.Success(
                EncodedSpatialImage(
                    widthPx = 4,
                    heightPx = 4,
                    base64Data = "dGVzdA==",
                    thumbnailArgbPixels = IntArray(16) { 0xFF808080.toInt() }
                )
            )
    }

    private class StaticCompassSensorProvider : CompassSensorProvider {
        override fun observeHeading(): Flow<GuidanceResult<CompassHeading>> =
            flowOf(GuidanceResult.Success(CompassHeading(90f, CompassAccuracy.HIGH)))
    }

    private class FakeQuotaClock(private var currentMs: Long) : QuotaClock {
        override fun nowEpochMs(): Long = currentMs
        fun advanceBy(deltaMs: Long) {
            currentMs += deltaMs
        }
    }

    private companion object {
        const val T0_EPOCH_MS = 1_797_373_200_000L
        const val ONE_HOUR_MS = 3_600_000L
        const val TWO_HOURS_MS = 7_200_000L
        const val SIX_HOURS_MS = 21_600_000L
        const val LOCAL_GPS_LAT = 51.75200
        const val LOCAL_GPS_LON = -1.25770
        const val RECONCILED_LAT = 51.75480
        const val RECONCILED_LON = -1.25440
    }
}

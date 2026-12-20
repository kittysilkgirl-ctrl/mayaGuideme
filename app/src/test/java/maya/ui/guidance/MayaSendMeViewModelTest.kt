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
import maya.domain.model.CellularTelemetry
import maya.domain.model.CompassAccuracy
import maya.domain.model.CompassHeading
import maya.domain.model.GpsFix
import maya.domain.model.GuidanceResult
import maya.domain.reconcile.ComparableWaypoint
import maya.domain.reconcile.LocationSource
import maya.domain.reconcile.ReconciledFix
import maya.domain.reconcile.ReconciliationMode
import maya.domain.reconcile.SpatialReconciliationRepository
import maya.domain.reconcile.SpatialSnapshot
import maya.domain.sendme.FrontCameraCaptureResult
import maya.domain.sendme.MayaSendMeChannel
import maya.domain.sendme.MayaSendMeImageAttachment
import maya.domain.sendme.MayaSendMeShareOutcome
import maya.domain.sendme.MayaSendMeShareRequest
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
 * 1:1 JUnit BDD test suite covering all 7 scenarios of `okf/.okf/requirements/maya-send-me.yaml`
 * (`0.1.0` / `DEC-007` & `DEC-008`).
 */
class MayaSendMeViewModelTest {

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
     * Scenario 1 (`top-right-sms-captures-map-and-front-bw-opens-composer-and-sends`).
     */
    @Test
    fun `Scenario 1 SMS button captures B and W map and front photo picks contact and sends`() =
        runBlocking {
            val sharedRequests = mutableListOf<MayaSendMeShareRequest>()
            val harness = createHarness(
                HarnessConfig(
                    consentGranted = true,
                    onShare = { req ->
                        sharedRequests += req
                        MayaSendMeShareOutcome.Launched(usedTextOnlySmsFallback = false)
                    }
                )
            )
            harness.vm.onPermissionsUpdated(hasCameraPermission = true, hasLocationPermission = true, false)
            harness.vm.dismissCameraFrame()
            harness.vm.onFindMeClick()

            // When: user presses top-right SMS button
            harness.vm.onMayaSendMeClick(MayaSendMeChannel.SMS)

            // Then: composer opens with both B&W attachments and multi-coordinate message body
            val composer = harness.vm.uiState.value.mayaSendMeState
            assertNotNull(composer)
            assertEquals(MayaSendMeChannel.SMS, composer?.channel)
            assertFalse(composer?.isCapturing ?: true)
            assertNotNull(composer?.mapSnapshot)
            assertNotNull(composer?.frontPhoto)
            assertTrue(composer?.messageBody?.startsWith("This is where I am.") == true)
            assertTrue(composer?.messageBody?.contains("what3words: ///filled.count.soap") == true)
            assertTrue(composer?.messageBody?.contains("GPS (WGS84): 51.75340, -1.25400 (±4 m)") == true)
            assertTrue(composer?.messageBody?.contains("Compass Heading: 45° (NE)") == true)
            assertTrue(composer?.messageBody?.contains("Landmark / Street: Radcliffe Camera") == true)
            assertTrue(composer?.messageBody?.contains("https://www.openstreetmap.org/") == true)

            // When: user picks phone contact and appends custom text, then taps Send
            harness.vm.onMayaSendMeContactPicked("Alex Helper", "+44 7700 900123")
            val customBody = "${harness.vm.uiState.value.mayaSendMeState?.messageBody}\nWaiting by the south gate."
            harness.vm.onMayaSendMeMessageChanged(customBody)
            harness.vm.onMayaSendMeSend()

            // Then: share gateway receives SMS payload + both B&W JPEGs and modal closes cleanly
            assertEquals(1, sharedRequests.size)
            val sent = sharedRequests.single()
            assertEquals(MayaSendMeChannel.SMS, sent.channel)
            assertEquals("+44 7700 900123", sent.recipient)
            assertTrue(sent.messageBody.endsWith("Waiting by the south gate."))
            assertNotNull(sent.mapSnapshot)
            assertNotNull(sent.frontPhoto)
            assertNull(harness.vm.uiState.value.mayaSendMeState)
        }

    /**
     * Scenario 2 (`top-right-email-captures-map-and-front-bw-opens-composer-and-sends`).
     */
    @Test
    fun `Scenario 2 Email button captures B and W map and front photo picks contact and sends`() =
        runBlocking {
            val sharedRequests = mutableListOf<MayaSendMeShareRequest>()
            val harness = createHarness(
                HarnessConfig(
                    consentGranted = true,
                    onShare = { req ->
                        sharedRequests += req
                        MayaSendMeShareOutcome.Launched()
                    }
                )
            )
            harness.vm.onPermissionsUpdated(hasCameraPermission = true, hasLocationPermission = true, false)
            harness.vm.dismissCameraFrame()
            harness.vm.onFindMeClick()

            harness.vm.onMayaSendMeClick(MayaSendMeChannel.EMAIL)
            harness.vm.onMayaSendMeContactPicked("Sam Guide", "sam@codebabe.dev")
            val edited = "${harness.vm.uiState.value.mayaSendMeState?.messageBody}\nBattery at 25%."
            harness.vm.onMayaSendMeMessageChanged(edited)
            harness.vm.onMayaSendMeSend()

            assertEquals(1, sharedRequests.size)
            val sent = sharedRequests.single()
            assertEquals(MayaSendMeChannel.EMAIL, sent.channel)
            assertEquals("sam@codebabe.dev", sent.recipient)
            assertTrue(sent.messageBody.contains("This is where I am."))
            assertTrue(sent.messageBody.contains("Battery at 25%."))
            assertNotNull(sent.mapSnapshot)
            assertNotNull(sent.frontPhoto)
            assertNull(harness.vm.uiState.value.mayaSendMeState)
        }

    /**
     * Scenario 3 (`default-visible-exact-coordinates-without-auto-rehide`).
     */
    @Test
    fun `Scenario 3 showExactCoordinates defaults to true and does not auto-rehide`() =
        runBlocking {
            val harness = createHarness(HarnessConfig(consentGranted = true))
            assertTrue(harness.vm.uiState.value.showExactCoordinates)

            harness.vm.onPermissionsUpdated(hasCameraPermission = true, hasLocationPermission = true, false)
            harness.vm.onFindMeClick()
            assertTrue(harness.vm.uiState.value.showExactCoordinates)

            harness.vm.openCameraFrame()
            assertTrue(harness.vm.uiState.value.showExactCoordinates)
            harness.vm.onTakePicture()
            assertTrue(harness.vm.uiState.value.showExactCoordinates)
            harness.vm.onForegroundSessionStopped()
            assertTrue(harness.vm.uiState.value.showExactCoordinates)

            harness.vm.onMayaSendMeClick(MayaSendMeChannel.SMS)
            harness.vm.onMayaSendMeDismiss()
            assertTrue(harness.vm.uiState.value.showExactCoordinates)

            harness.vm.toggleExactCoordinates()
            assertFalse(harness.vm.uiState.value.showExactCoordinates)
        }

    /**
     * Scenario 4 (`acquires-fresh-gps-and-enforces-honest-coordinate-formatting`).
     */
    @Test
    fun `Scenario 4 acquires fresh local GPS fix and centers map before snapshotting`() =
        runBlocking {
            var mapTriggerAtSnapshotTime = -1L
            lateinit var harnessRef: Harness
            val harness = createHarness(
                HarnessConfig(
                    consentGranted = true,
                    gpsAccuracyMeters = 16.0f,
                    onCaptureMap = {
                        mapTriggerAtSnapshotTime = harnessRef.vm.uiState.value.mapCenterTrigger
                        sampleAttachment("maya_map.jpg", 2048, 1024)
                    }
                )
            )
            harnessRef = harness
            harness.vm.onPermissionsUpdated(hasCameraPermission = true, hasLocationPermission = true, false)
            harness.vm.dismissCameraFrame()
            assertNull(harness.vm.uiState.value.resolvedLocation)

            harness.vm.onMayaSendMeClick(MayaSendMeChannel.SMS)

            assertNotNull(harness.vm.uiState.value.resolvedLocation)
            assertTrue(mapTriggerAtSnapshotTime >= 1L)
            val body = harness.vm.uiState.value.mayaSendMeState?.messageBody.orEmpty()
            assertTrue(body.contains("GPS (WGS84): 51.75340, -1.25400 (±16 m)"))
            assertTrue(body.contains("https://www.openstreetmap.org/?mlat=51.75340&mlon=-1.25400"))
        }

    /**
     * Scenario 5 (`front-camera-unavailable-or-denied-still-opens-composer-with-map-snapshot`).
     */
    @Test
    fun `Scenario 5 denied camera permission or missing front camera still shares map and coords`() =
        runBlocking {
            val sharedRequests = mutableListOf<MayaSendMeShareRequest>()
            val harness = createHarness(
                HarnessConfig(
                    consentGranted = true,
                    onCaptureFront = {
                        FrontCameraCaptureResult(
                            attachment = null,
                            notice = "Front-camera photo unavailable — sharing map and coordinates."
                        )
                    },
                    onShare = { req ->
                        sharedRequests += req
                        MayaSendMeShareOutcome.Launched()
                    }
                )
            )
            harness.vm.onPermissionsUpdated(hasCameraPermission = false, hasLocationPermission = true, false)
            harness.vm.onFindMeClick()

            harness.vm.onMayaSendMeClick(MayaSendMeChannel.SMS)

            val composer = harness.vm.uiState.value.mayaSendMeState
            assertNotNull(composer)
            assertNotNull(composer?.mapSnapshot)
            assertNull(composer?.frontPhoto)
            assertNotNull(composer?.frontCameraNotice)

            harness.vm.onMayaSendMeRecipientChanged("+447700900999")
            harness.vm.onMayaSendMeSend()
            assertEquals(1, sharedRequests.size)
            assertNotNull(sharedRequests.single().mapSnapshot)
            assertNull(sharedRequests.single().frontPhoto)
        }

    /**
     * Scenario 6 (`contact-picker-cancelled-or-mms-unavailable-fallback`).
     */
    @Test
    fun `Scenario 6 cancelled contact picker preserves attachments and non-MMS fallback shows notice`() =
        runBlocking {
            val sharedRequests = mutableListOf<MayaSendMeShareRequest>()
            val fallbackNotice =
                "MMS image attachment handler unavailable — opened SMS with your full coordinates."
            val harness = createHarness(
                HarnessConfig(
                    consentGranted = true,
                    onShare = { req ->
                        sharedRequests += req
                        MayaSendMeShareOutcome.Launched(
                            usedTextOnlySmsFallback = true,
                            statusNotice = fallbackNotice
                        )
                    }
                )
            )
            harness.vm.onPermissionsUpdated(hasCameraPermission = true, hasLocationPermission = true, false)
            harness.vm.dismissCameraFrame()
            harness.vm.onFindMeClick()

            harness.vm.onMayaSendMeClick(MayaSendMeChannel.SMS)
            val editedText = "${harness.vm.uiState.value.mayaSendMeState?.messageBody}\nMeet at library entrance."
            harness.vm.onMayaSendMeMessageChanged(editedText)

            harness.vm.onMayaSendMeContactPicked(displayName = null, recipientValue = null)
            val afterCancel = harness.vm.uiState.value.mayaSendMeState
            assertEquals(editedText, afterCancel?.messageBody)
            assertNotNull(afterCancel?.mapSnapshot)
            assertNotNull(afterCancel?.frontPhoto)

            harness.vm.onMayaSendMeRecipientChanged("+447700900555")
            harness.vm.onMayaSendMeSend()

            assertEquals(1, sharedRequests.size)
            assertEquals("+447700900555", sharedRequests.single().recipient)
            assertEquals(editedText, sharedRequests.single().messageBody)
            assertEquals(fallbackNotice, harness.vm.uiState.value.mayaSendMeState?.statusNotice)
        }

    /**
     * Scenario 7 (`maya-send-me-blocked-before-consent`).
     */
    @Test
    fun `Scenario 7 SMS and Email triggers execute zero operations before consent`() =
        runBlocking {
            var gpsCalls = 0
            var mapCalls = 0
            var frontCalls = 0
            var shareCalls = 0
            val harness = createHarness(
                HarnessConfig(
                    consentGranted = false,
                    onGpsCall = { gpsCalls++ },
                    onCaptureMap = {
                        mapCalls++
                        sampleAttachment("map.jpg", 800, 600)
                    },
                    onCaptureFront = {
                        frontCalls++
                        FrontCameraCaptureResult(sampleAttachment("front.jpg", 800, 600))
                    },
                    onShare = {
                        shareCalls++
                        MayaSendMeShareOutcome.Launched()
                    }
                )
            )

            harness.vm.onMayaSendMeClick(MayaSendMeChannel.SMS)
            harness.vm.onMayaSendMeClick(MayaSendMeChannel.EMAIL)
            harness.vm.onMayaSendMeSend()

            assertNull(harness.vm.uiState.value.mayaSendMeState)
            assertEquals(0, gpsCalls)
            assertEquals(0, mapCalls)
            assertEquals(0, frontCalls)
            assertEquals(0, shareCalls)
        }

    private data class Harness(
        val vm: GuidanceViewModel,
        val store: InMemorySecurePreferencesStore
    )

    private data class HarnessConfig(
        val consentGranted: Boolean,
        val gpsAccuracyMeters: Float = 4.2f,
        val onGpsCall: () -> Unit = {},
        val onCaptureMap: () -> MayaSendMeImageAttachment? = {
            sampleAttachment("maya_map.jpg", 2048, 1024)
        },
        val onCaptureFront: () -> FrontCameraCaptureResult = {
            FrontCameraCaptureResult(sampleAttachment("maya_front.jpg", 1920, 1080))
        },
        val onShare: (MayaSendMeShareRequest) -> MayaSendMeShareOutcome = {
            MayaSendMeShareOutcome.Launched()
        }
    )

    private fun createHarness(config: HarnessConfig): Harness {
        val store = InMemorySecurePreferencesStore(initialConsentGranted = config.consentGranted)
        val locationProvider = buildFakeLocationProvider(config)
        val cellularProvider = object : CellularTelemetryProvider {
            override suspend fun collectCellularTelemetry(timeoutMs: Long): CellularTelemetry? = null
        }
        val compassProvider = object : CompassSensorProvider {
            override fun observeHeading(): Flow<GuidanceResult<CompassHeading>> =
                flowOf(GuidanceResult.Success(CompassHeading(45f, CompassAccuracy.HIGH)))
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
            repository = buildFakeReconcileRepository(config.gpsAccuracyMeters),
            locationProvider = locationProvider,
            cellularProvider = cellularProvider,
            networkProvider = networkProvider
        )
        val vm = GuidanceViewModel(
            preferencesStore = store,
            cameraCaptureGateway = buildFakeCameraGateway(),
            interactors = GuidanceInteractors(
                resolveLocationUseCase = resolveUseCase,
                reconcileLocationUseCase = reconcileUseCase,
                sendMeGateways = MayaSendMeGateways(
                    mapSnapshotGateway = { config.onCaptureMap() },
                    frontCameraGateway = { config.onCaptureFront() },
                    shareGateway = { req -> config.onShare(req) }
                )
            ),
            compassSensorProvider = compassProvider,
            networkConnectivityProvider = networkProvider,
            externalScope = testScope
        )
        return Harness(vm = vm, store = store)
    }

    private fun buildFakeLocationProvider(config: HarnessConfig): LocationProvider =
        object : LocationProvider {
            override fun isLocationEnabled(): Boolean = true
            override suspend fun getCurrentFix(
                maxAgeMs: Long,
                timeoutMs: Long
            ): GuidanceResult<GpsFix> {
                config.onGpsCall()
                return GuidanceResult.Success(
                    GpsFix(
                        51.75340,
                        -1.25400,
                        null,
                        config.gpsAccuracyMeters,
                        null,
                        150L,
                        1_700_000_000_000L
                    )
                )
            }
        }

    private fun buildFakeReconcileRepository(
        accuracyMeters: Float
    ): SpatialReconciliationRepository = SpatialReconciliationRepository { snapshot: SpatialSnapshot ->
        Result.success(
            ReconciledFix(
                latitude = 51.75340,
                longitude = -1.25400,
                accuracyMeters = accuracyMeters,
                confidenceScore = 0.93f,
                locationSource = LocationSource.HOSTED_RECONCILED,
                comparableWaypoints = listOf(
                    ComparableWaypoint("Radcliffe Camera", "historic", 51.7534, -1.2540, 12f, 45f)
                ),
                streetAddress = "Radcliffe Square, Oxford",
                what3words = "///filled.count.soap",
                matchedLandmarkName = "Radcliffe Camera",
                visualFrameUsed = snapshot.image768HighpassBase64 != null,
                reconciliationMode = if (snapshot.image768HighpassBase64 != null) {
                    ReconciliationMode.VISUAL_AND_OSM
                } else {
                    ReconciliationMode.GPS_AND_OSM_ONLY
                }
            )
        )
    }

    private fun buildFakeCameraGateway(): CameraCaptureGateway =
        object : CameraCaptureGateway {
            override suspend fun captureAndProcess(): GuidanceResult<EncodedSpatialImage> =
                GuidanceResult.Success(
                    EncodedSpatialImage(
                        mimeType = "image/jpeg",
                        widthPx = 100,
                        heightPx = 100,
                        preprocessing = "rec709_highpass_768",
                        base64Data = "ZmFrZQ==",
                        thumbnailArgbPixels = IntArray(100 * 100) { 0xFF808080.toInt() }
                    )
                )
        }

    companion object {
        internal fun sampleAttachment(
            name: String,
            width: Int,
            height: Int
        ): MayaSendMeImageAttachment =
            MayaSendMeImageAttachment(
                bytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02),
                widthPx = width,
                heightPx = height,
                previewArgbPixels = IntArray(16 * 16) { 0xFF606060.toInt() },
                fileName = name,
                previewWidthPx = 16,
                previewHeightPx = 16
            )
    }
}

package maya.ui.guidance

import java.io.File
import kotlinx.coroutines.CompletableDeferred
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
import maya.domain.model.GuidanceError
import maya.domain.model.GuidanceResult
import maya.domain.share.BuildLocationSharePayloadUseCase
import maya.domain.share.CaptureHighPassShareBundleUseCase
import maya.domain.share.CapturedShareBundle
import maya.domain.share.ShareChannel
import maya.domain.share.ShareDispatchOutcome
import maya.domain.share.ShareDispatchRequest
import maya.domain.share.ShareImageProfile
import maya.domain.usecase.ResolveGuidanceLocationUseCase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 1:1 BDD JUnit test suite covering every positive and negative scenario across:
 * - `okf/.okf/requirements/share-location-sms.yaml` (Scenarios 1–7)
 * - `okf/.okf/requirements/share-location-mms.yaml` (Scenarios 1–5)
 * - `okf/.okf/requirements/share-location-email.yaml` (Scenarios 1–5)
 */
class HudShareLocationViewModelTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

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
    fun `SMS happy path dispatches text-only smsto payload with zero snapshot capture`() = runBlocking {
        val harness = createShareHarness()
        harness.vm.onPermissionsUpdated(hasCameraPermission = true, hasLocationPermission = true, false)

        harness.vm.onHudShareClick(ShareChannel.SMS)
        assertEquals(ShareChannel.SMS, harness.vm.uiState.value.pendingContactPickChannel)
        assertEquals(1L, harness.vm.uiState.value.contactPickerRequestNonce)

        harness.vm.onHudShareContactPicked(displayName = "Alex Helper", destination = "+44 7700 900123")
        val dialog = requireNotNull(harness.vm.uiState.value.shareRecipientDialog)
        assertEquals(ShareChannel.SMS, dialog.channel)
        assertEquals("Alex Helper", dialog.displayName)
        assertTrue(dialog.isSendEnabled)

        harness.vm.onHudShareConfirmSend()

        assertEquals(0, harness.capturedProfiles.size)
        assertEquals(1, harness.dispatchedRequests.size)
        val dispatched = harness.dispatchedRequests.single()
        assertEquals(ShareChannel.SMS, dispatched.channel)
        assertEquals("+44 7700 900123", dispatched.recipient.destination)
        assertTrue(dispatched.attachmentFiles.isEmpty())
        assertTrue(dispatched.payloadText.contains("GPS: 51.753400, -1.254000 (±4.2 m)"))
        assertTrue(dispatched.payloadText.contains("Compass: 90° E"))
        assertTrue(dispatched.payloadText.contains("https://www.openstreetmap.org/"))
    }

    @Test
    fun `MMS happy path captures 768px high-pass bundle within 300 KB and dispatches 2 attachments`() =
        runBlocking {
            val mapFile = createTempJpeg("share_map.jpg", sizeBytes = 120 * 1024)
            val frontFile = createTempJpeg("share_front.jpg", sizeBytes = 140 * 1024)
            val harness = createShareHarness(
                captureHandler = { profile, _ ->
                    CapturedShareBundle(
                        mapImageFile = mapFile,
                        frontCameraFile = frontFile,
                        combinedBytes = (mapFile.length() + frontFile.length())
                    ).also { assertEquals(ShareImageProfile.MMS_768P, profile) }
                }
            )
            harness.vm.onPermissionsUpdated(hasCameraPermission = true, hasLocationPermission = true, false)

            harness.vm.onHudShareClick(ShareChannel.MMS)
            harness.vm.onHudShareContactPicked("Sam Rescue", "+447700900456")
            harness.vm.onHudShareConfirmSend()

            assertEquals(listOf(ShareImageProfile.MMS_768P), harness.capturedProfiles)
            val dispatched = harness.dispatchedRequests.single()
            assertEquals(ShareChannel.MMS, dispatched.channel)
            assertEquals(2, dispatched.attachmentFiles.size)
            assertTrue(dispatched.attachmentFiles.sumOf(File::length) <= 300 * 1024L)
        }

    @Test
    fun `Email happy path captures 1080p Q88 high-pass bundle and dispatches 2 attachments`() = runBlocking {
        val mapFile = createTempJpeg("email_map.jpg", sizeBytes = 210 * 1024)
        val frontFile = createTempJpeg("email_front.jpg", sizeBytes = 240 * 1024)
        val harness = createShareHarness(
            captureHandler = { profile, _ ->
                CapturedShareBundle(
                    mapImageFile = mapFile,
                    frontCameraFile = frontFile,
                    combinedBytes = mapFile.length() + frontFile.length()
                ).also { assertEquals(ShareImageProfile.EMAIL_1080P, profile) }
            }
        )
        harness.vm.onPermissionsUpdated(hasCameraPermission = true, hasLocationPermission = true, false)

        harness.vm.onHudShareClick(ShareChannel.EMAIL)
        harness.vm.onHudShareContactPicked("Maya Support", "guide@codebabe.dev")
        harness.vm.onHudShareConfirmSend()

        assertEquals(listOf(ShareImageProfile.EMAIL_1080P), harness.capturedProfiles)
        val dispatched = harness.dispatchedRequests.single()
        assertEquals(ShareChannel.EMAIL, dispatched.channel)
        assertEquals("guide@codebabe.dev", dispatched.recipient.destination)
        assertEquals(listOf(mapFile, frontFile), dispatched.attachmentFiles)
    }

    @Test
    fun `consent gate blocks all SMS MMS and Email triggers when consentGranted is false`() = runBlocking {
        val harness = createShareHarness(initialConsent = false)

        assertFalse(harness.vm.uiState.value.isHudShareEnabled)
        harness.vm.onHudShareClick(ShareChannel.SMS)
        harness.vm.onHudShareClick(ShareChannel.MMS)
        harness.vm.onHudShareClick(ShareChannel.EMAIL)
        harness.vm.onHudShareConfirmSend()

        assertNull(harness.vm.uiState.value.pendingContactPickChannel)
        assertEquals(0L, harness.vm.uiState.value.contactPickerRequestNonce)
        assertNull(harness.vm.uiState.value.shareRecipientDialog)
        assertTrue(harness.capturedProfiles.isEmpty())
        assertTrue(harness.dispatchedRequests.isEmpty())

        // Granting then revoking consent immediately cancels any open recipient dialog
        harness.store.setConsentGranted(true)
        harness.vm.onHudShareClick(ShareChannel.SMS)
        harness.vm.onHudShareContactPicked("Alex", "+447700900123")
        assertNotNull(harness.vm.uiState.value.shareRecipientDialog)
        harness.store.setConsentGranted(false)
        assertNull(harness.vm.uiState.value.shareRecipientDialog)
    }

    @Test
    fun `contact picker cancellation returns cleanly to map with zero error dialog and zero capture`() =
        runBlocking {
            val harness = createShareHarness()

            harness.vm.onHudShareClick(ShareChannel.MMS)
            assertEquals(ShareChannel.MMS, harness.vm.uiState.value.pendingContactPickChannel)

            harness.vm.onHudShareContactPickerCancelled()

            val state = harness.vm.uiState.value
            assertNull(state.pendingContactPickChannel)
            assertNull(state.shareRecipientDialog)
            assertNull(state.errorDialogMessage)
            assertNull(state.shareStatusNotice)
            assertTrue(harness.capturedProfiles.isEmpty())
            assertTrue(harness.dispatchedRequests.isEmpty())
        }

    @Test
    fun `blank or invalid phone and email disable Send with inline prompt until corrected or repicked`() =
        runBlocking {
            val harness = createShareHarness()

            harness.vm.onHudShareClick(ShareChannel.SMS)
            harness.vm.onHudShareContactPicked(displayName = "No Phone", destination = "not-a-phone")
            val invalidPhoneDialog = requireNotNull(harness.vm.uiState.value.shareRecipientDialog)
            assertFalse(invalidPhoneDialog.isSendEnabled)
            assertNotNull(invalidPhoneDialog.validationPrompt)

            harness.vm.onHudShareConfirmSend()
            assertTrue(harness.dispatchedRequests.isEmpty())

            harness.vm.onHudShareRepickContact()
            assertEquals(ShareChannel.SMS, harness.vm.uiState.value.pendingContactPickChannel)
            assertEquals(2L, harness.vm.uiState.value.contactPickerRequestNonce)
            harness.vm.onHudShareContactPickerCancelled()

            harness.vm.onHudShareClick(ShareChannel.EMAIL)
            harness.vm.onHudShareContactPicked(displayName = "Bad Email", destination = "bad@@domain")
            val invalidEmailDialog = requireNotNull(harness.vm.uiState.value.shareRecipientDialog)
            assertFalse(invalidEmailDialog.isSendEnabled)
            assertNotNull(invalidEmailDialog.validationPrompt)

            harness.vm.onHudShareRecipientChanged("valid.person@example.org")
            assertTrue(requireNotNull(harness.vm.uiState.value.shareRecipientDialog).isSendEnabled)
        }

    @Test
    fun `re-entrancy lock ignores rapid duplicate taps while picker dialog or share job is active`() =
        runBlocking {
            val captureGate = CompletableDeferred<CapturedShareBundle>()
            val harness = createShareHarness(
                captureHandler = { _, _ -> captureGate.await() }
            )
            harness.vm.onPermissionsUpdated(hasCameraPermission = true, hasLocationPermission = true, false)

            harness.vm.onHudShareClick(ShareChannel.MMS)
            harness.vm.onHudShareClick(ShareChannel.SMS)
            harness.vm.onHudShareClick(ShareChannel.EMAIL)
            assertEquals(1L, harness.vm.uiState.value.contactPickerRequestNonce)
            assertEquals(ShareChannel.MMS, harness.vm.uiState.value.pendingContactPickChannel)

            harness.vm.onHudShareContactPicked("Alex", "+447700900111")
            harness.vm.onHudShareConfirmSend()
            assertTrue(harness.vm.uiState.value.isShareInFlight)
            assertFalse(harness.vm.uiState.value.isHudShareEnabled)

            // Duplicate taps while capture job is suspended must be ignored
            harness.vm.onHudShareClick(ShareChannel.SMS)
            harness.vm.onHudShareConfirmSend()
            assertEquals(1, harness.capturedProfiles.size)

            val mapOnly = createTempJpeg("locked_map.jpg", 32 * 1024)
            captureGate.complete(CapturedShareBundle(mapImageFile = mapOnly, combinedBytes = mapOnly.length()))
            assertFalse(harness.vm.uiState.value.isShareInFlight)
            assertEquals(1, harness.dispatchedRequests.size)
        }

    @Test
    fun `camera denied or front lens missing still dispatches B and W map snapshot with calm notice`() =
        runBlocking {
            val mapFile = createTempJpeg("map_only.jpg", 90 * 1024)
            val cameraNotice = "Camera permission not granted — sharing B&W map snapshot and location text."
            val harness = createShareHarness(
                captureHandler = { _, hasCamera ->
                    assertFalse(hasCamera)
                    CapturedShareBundle(
                        mapImageFile = mapFile,
                        frontCameraFile = null,
                        combinedBytes = mapFile.length(),
                        statusNotice = cameraNotice
                    )
                }
            )
            harness.vm.onPermissionsUpdated(hasCameraPermission = false, hasLocationPermission = true, false)

            harness.vm.onHudShareClick(ShareChannel.MMS)
            harness.vm.onHudShareContactPicked("Helper", "+447700900222")
            harness.vm.onHudShareConfirmSend()

            val dispatched = harness.dispatchedRequests.single()
            assertEquals(listOf(mapFile), dispatched.attachmentFiles)
            assertEquals(cameraNotice, harness.vm.uiState.value.shareStatusNotice)
            assertNull(harness.vm.uiState.value.errorDialogMessage)
        }

    @Test
    fun `IOException or OutOfMemoryError degrades cleanly to text-only share with non-blocking notice`() =
        runBlocking {
            val oomNotice = "Low memory while processing snapshots — sharing location telemetry text."
            val harness = createShareHarness(
                captureHandler = { _, _ ->
                    CapturedShareBundle(
                        degradedToTextOnly = true,
                        statusNotice = oomNotice
                    )
                },
                dispatchHandler = {
                    ShareDispatchOutcome.Launched(
                        statusNotice = "No email client found — opened mailto fallback.",
                        usedFallback = true
                    )
                }
            )
            harness.vm.onPermissionsUpdated(hasCameraPermission = true, hasLocationPermission = true, false)

            harness.vm.onHudShareClick(ShareChannel.EMAIL)
            harness.vm.onHudShareContactPicked("Ops", "ops@example.com")
            harness.vm.onHudShareConfirmSend()

            val dispatched = harness.dispatchedRequests.single()
            assertTrue(dispatched.attachmentFiles.isEmpty())
            val notice = requireNotNull(harness.vm.uiState.value.shareStatusNotice)
            assertTrue(notice.contains(oomNotice))
            assertTrue(notice.contains("mailto fallback"))
            assertNull(harness.vm.uiState.value.errorDialogMessage)
        }

    private fun createTempJpeg(name: String, sizeBytes: Int): File {
        val file = tempFolder.newFile(name)
        file.writeBytes(ByteArray(sizeBytes) { 0x33 })
        return file
    }

    private fun createShareHarness(
        initialConsent: Boolean = true,
        captureHandler: suspend (ShareImageProfile, Boolean) -> CapturedShareBundle = { _, _ ->
            CapturedShareBundle()
        },
        dispatchHandler: suspend (ShareDispatchRequest) -> ShareDispatchOutcome = {
            ShareDispatchOutcome.Launched()
        }
    ): ShareTestHarness {
        val store = InMemorySecurePreferencesStore(initialConsentGranted = initialConsent)
        val capturedProfiles = mutableListOf<ShareImageProfile>()
        val dispatchedRequests = mutableListOf<ShareDispatchRequest>()
        val locationProvider = object : LocationProvider {
            override fun isLocationEnabled(): Boolean = true
            override suspend fun getCurrentFix(maxAgeMs: Long, timeoutMs: Long): GuidanceResult<GpsFix> =
                GuidanceResult.Success(
                    GpsFix(51.7534, -1.2540, null, 4.2f, null, 120L, 1_700_000_000_000L)
                )
        }
        val resolveUseCase = ResolveGuidanceLocationUseCase(
            locationProvider = locationProvider,
            cellularProvider = object : CellularTelemetryProvider {
                override suspend fun collectCellularTelemetry(timeoutMs: Long): CellularTelemetry? = null
            },
            edgeClient = LocalGpsAnchoredEdgeClient()
        )
        val vm = GuidanceViewModel(
            preferencesStore = store,
            cameraCaptureGateway = object : CameraCaptureGateway {
                override suspend fun captureAndProcess(): GuidanceResult<EncodedSpatialImage> =
                    GuidanceResult.Failure(GuidanceError.CameraUnavailable("unused"))
            },
            interactors = GuidanceInteractors(
                resolveLocationUseCase = resolveUseCase,
                hudShare = HudShareDependencies(
                    buildPayloadUseCase = BuildLocationSharePayloadUseCase(locationProvider),
                    captureBundleUseCase = CaptureHighPassShareBundleUseCase { profile, hasCam ->
                        capturedProfiles.add(profile)
                        captureHandler(profile, hasCam)
                    },
                    intentDispatcher = { req ->
                        dispatchedRequests.add(req)
                        dispatchHandler(req)
                    }
                )
            ),
            compassSensorProvider = object : CompassSensorProvider {
                override fun observeHeading(): Flow<GuidanceResult<CompassHeading>> =
                    flowOf(GuidanceResult.Success(CompassHeading(90f, CompassAccuracy.HIGH)))
            },
            networkConnectivityProvider = object : NetworkConnectivityProvider {
                override fun isOnline(): Boolean = true
            },
            externalScope = testScope
        )
        return ShareTestHarness(vm, store, capturedProfiles, dispatchedRequests)
    }

    private class ShareTestHarness(
        val vm: GuidanceViewModel,
        val store: InMemorySecurePreferencesStore,
        val capturedProfiles: MutableList<ShareImageProfile>,
        val dispatchedRequests: MutableList<ShareDispatchRequest>
    )
}

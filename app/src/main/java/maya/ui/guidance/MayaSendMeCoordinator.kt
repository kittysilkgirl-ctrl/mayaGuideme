package maya.ui.guidance

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import maya.domain.model.GuidanceResult
import maya.domain.sendme.FrontCameraCaptureResult
import maya.domain.sendme.FrontCameraSnapshotGateway
import maya.domain.sendme.MapSnapshotGateway
import maya.domain.sendme.MayaSendMeChannel
import maya.domain.sendme.MayaSendMeComposerUiState
import maya.domain.sendme.MayaSendMeCoordinateInput
import maya.domain.sendme.MayaSendMeMessageFormatter
import maya.domain.sendme.MayaSendMeShareGateway
import maya.domain.sendme.MayaSendMeShareOutcome
import maya.domain.sendme.MayaSendMeShareRequest
import maya.domain.time.QuotaClock
import maya.domain.usecase.ResolveGuidanceLocationUseCase

/**
 * Optional `MayaSendMe` gateway bundle injected into [GuidanceInteractors].
 */
data class MayaSendMeGateways(
    val mapSnapshotGateway: MapSnapshotGateway? = null,
    val frontCameraGateway: FrontCameraSnapshotGateway? = null,
    val shareGateway: MayaSendMeShareGateway? = null
)

/**
 * Coordinates the `MayaSendMe` capture-compose-share workflow (`maya-send-me.yaml` Scenarios 1–7):
 * - Enforces mandatory first-run consent (`Scenario 7`).
 * - Acquires a fresh local GPS fix and centers the map before snapshotting when no resolved fix is
 *   present yet (`Scenario 4`).
 * - Captures both the hi-res Rec. 709 B&W OSMDroid map snapshot (`<= 2048px`) and front-camera
 *   photo (`<= 1920px`), degrading gracefully when `CAMERA` is denied or front hardware fails (`Scenario 5`).
 * - Preserves captured B&W attachments and user-edited text across Contact Picker cancellation and
 *   non-MMS `smsto:` fallback (`Scenario 6`).
 */
internal class MayaSendMeCoordinator(
    private val scope: CoroutineScope,
    private val resolveLocationUseCase: ResolveGuidanceLocationUseCase,
    private val gateways: MayaSendMeGateways,
    private val quotaClock: QuotaClock,
    private val stateFlow: MutableStateFlow<GuidanceUiState>
) {

    private var captureOrSendJob: Job? = null

    fun startFlow(channel: MayaSendMeChannel) {
        val current = stateFlow.value
        if (!current.consentGranted || current.mayaSendMeState?.isCapturing == true) return

        val initialBody = MayaSendMeBodyBuilder.build(current)
        stateFlow.update { state ->
            state.copy(
                isCameraFrameVisible = false,
                mayaSendMeState = MayaSendMeComposerUiState(
                    channel = channel,
                    messageBody = initialBody,
                    isCapturing = true
                )
            )
        }

        captureOrSendJob?.cancel()
        captureOrSendJob = scope.launch {
            ensureFreshGpsIfMissing()
            if (!stateFlow.value.consentGranted) return@launch

            val refreshedBody = MayaSendMeBodyBuilder.build(stateFlow.value)
            val mapSnapshot = gateways.mapSnapshotGateway?.captureMapSnapshot()
            val frontCapture = captureFrontSafely(stateFlow.value.hasCameraPermission)

            stateFlow.update { latest ->
                val activeComposer = latest.mayaSendMeState ?: return@update latest
                val bodyToApply = if (activeComposer.messageBody == initialBody) {
                    refreshedBody
                } else {
                    activeComposer.messageBody
                }
                latest.copy(
                    mayaSendMeState = activeComposer.copy(
                        messageBody = bodyToApply,
                        mapSnapshot = mapSnapshot,
                        frontPhoto = frontCapture.attachment,
                        frontCameraNotice = frontCapture.notice,
                        isCapturing = false
                    )
                )
            }
        }
    }

    fun updateRecipient(recipient: String) {
        stateFlow.update { current ->
            val composer = current.mayaSendMeState ?: return@update current
            current.copy(
                mayaSendMeState = composer.copy(
                    recipient = recipient,
                    recipientDisplayName = null,
                    statusNotice = null
                )
            )
        }
    }

    fun applyPickedContact(displayName: String?, recipientValue: String?) {
        val cleanedRecipient = recipientValue?.trim().orEmpty()
        if (cleanedRecipient.isEmpty()) return

        stateFlow.update { current ->
            val composer = current.mayaSendMeState ?: return@update current
            current.copy(
                mayaSendMeState = composer.copy(
                    recipient = cleanedRecipient,
                    recipientDisplayName = displayName?.trim()?.takeIf { it.isNotEmpty() },
                    statusNotice = null
                )
            )
        }
    }

    fun updateMessageBody(messageBody: String) {
        stateFlow.update { current ->
            val composer = current.mayaSendMeState ?: return@update current
            current.copy(
                mayaSendMeState = composer.copy(
                    messageBody = messageBody,
                    statusNotice = null
                )
            )
        }
    }

    fun sendCurrent() {
        val current = stateFlow.value
        val composer = current.mayaSendMeState
        if (!current.consentGranted || composer == null || composer.isCapturing) return

        val shareGateway = gateways.shareGateway
        if (shareGateway == null) {
            stateFlow.update {
                it.copy(
                    mayaSendMeState = composer.copy(
                        statusNotice = "Sharing service is unavailable right now."
                    )
                )
            }
        } else {
            dispatchShareRequest(shareGateway, composer)
        }
    }

    private fun dispatchShareRequest(
        shareGateway: MayaSendMeShareGateway,
        composer: MayaSendMeComposerUiState
    ) {
        val request = MayaSendMeShareRequest(
            channel = composer.channel,
            recipient = composer.recipient.trim(),
            messageBody = composer.messageBody,
            mapSnapshot = composer.mapSnapshot,
            frontPhoto = composer.frontPhoto
        )
        captureOrSendJob?.cancel()
        captureOrSendJob = scope.launch {
            when (val outcome = shareGateway.share(request)) {
                is MayaSendMeShareOutcome.Launched -> stateFlow.update { latest ->
                    if (outcome.statusNotice != null) {
                        val openComposer = latest.mayaSendMeState ?: composer
                        latest.copy(
                            mayaSendMeState = openComposer.copy(statusNotice = outcome.statusNotice)
                        )
                    } else {
                        latest.copy(mayaSendMeState = null)
                    }
                }
                is MayaSendMeShareOutcome.Failed -> stateFlow.update { latest ->
                    val openComposer = latest.mayaSendMeState ?: composer
                    latest.copy(
                        mayaSendMeState = openComposer.copy(statusNotice = outcome.reason)
                    )
                }
            }
        }
    }

    fun cancelAndReset() {
        captureOrSendJob?.cancel()
        captureOrSendJob = null
        stateFlow.update { it.copy(mayaSendMeState = null) }
    }

    private suspend fun ensureFreshGpsIfMissing() {
        val snapshot = stateFlow.value
        if (snapshot.resolvedLocation != null || !snapshot.hasLocationPermission) return

        when (val anchor = resolveLocationUseCase.acquireGpsAnchor(snapshot.consentGranted)) {
            is GuidanceResult.Success -> stateFlow.update { current ->
                if (!current.consentGranted) {
                    current
                } else {
                    current.withLocationCentered(anchor.value, quotaClock.nowEpochMs())
                }
            }
            is GuidanceResult.Failure ->
                resolveLocationUseCase.diagnosticsLogger.logFailure("maya_send_me_gps", anchor.error)
        }
    }

    private suspend fun captureFrontSafely(hasCameraPermission: Boolean): FrontCameraCaptureResult {
        val gateway = gateways.frontCameraGateway
        return when {
            !hasCameraPermission -> FrontCameraCaptureResult(
                attachment = null,
                notice = CAMERA_DENIED_FALLBACK_NOTICE
            )
            gateway == null -> FrontCameraCaptureResult(
                attachment = null,
                notice = FRONT_UNAVAILABLE_FALLBACK_NOTICE
            )
            else -> gateway.captureFrontPhoto(hasCameraPermission = true)
        }
    }

    companion object {
        const val CAMERA_DENIED_FALLBACK_NOTICE =
            "Front-camera photo unavailable (Camera permission not granted) — sharing map and coordinates."
        const val FRONT_UNAVAILABLE_FALLBACK_NOTICE =
            "Front-camera photo unavailable — sharing map and coordinates."
    }
}

private object MayaSendMeBodyBuilder {
    fun build(state: GuidanceUiState): String {
        val loc = state.resolvedLocation
        val accuracyFloat = state.reconciledFix?.accuracyMeters
            ?: loc?.confidenceMeters?.toFloat()
        return MayaSendMeMessageFormatter.format(
            MayaSendMeCoordinateInput(
                latitude = loc?.latitude,
                longitude = loc?.longitude,
                accuracyMeters = accuracyFloat,
                what3words = loc?.what3words,
                compassHeadingDegrees = state.compassHeadingDegrees,
                locationSource = state.locationSource,
                matchedLandmarkName = state.matchedLandmarkName,
                streetAddress = state.visibleStreetAddress
            )
        )
    }
}

/**
 * Starts the `MayaSendMe` capture-and-compose flow for [channel] (`SMS` or `EMAIL`).
 * Ignored before mandatory first-run consent (`Scenario 7`).
 */
fun GuidanceViewModel.onMayaSendMeClick(channel: MayaSendMeChannel) {
    mayaSendMeCoordinator.startFlow(channel)
}

/**
 * Updates the editable recipient phone number or email address inside `MayaSendMeComposerDialog`.
 */
fun GuidanceViewModel.onMayaSendMeRecipientChanged(recipient: String) {
    mayaSendMeCoordinator.updateRecipient(recipient)
}

/**
 * Populates the recipient field from Android's zero-permission system Contact Picker.
 * Preserves existing attachments and edited text if the picker was cancelled (`Scenario 6`).
 */
fun GuidanceViewModel.onMayaSendMeContactPicked(
    displayName: String?,
    recipientValue: String?
) {
    mayaSendMeCoordinator.applyPickedContact(displayName, recipientValue)
}

/**
 * Updates the editable `"This is where I am."` multi-coordinate message body.
 */
fun GuidanceViewModel.onMayaSendMeMessageChanged(messageBody: String) {
    mayaSendMeCoordinator.updateMessageBody(messageBody)
}

/**
 * Cancels and closes the `MayaSendMeComposerDialog` modal.
 */
fun GuidanceViewModel.onMayaSendMeDismiss() {
    mayaSendMeCoordinator.cancelAndReset()
}

/**
 * Writes hi-res B&W attachments to `cacheDir/maya_send_me/` and launches the user's messaging
 * or email client via `FileProvider` read URIs.
 */
fun GuidanceViewModel.onMayaSendMeSend() {
    mayaSendMeCoordinator.sendCurrent()
}

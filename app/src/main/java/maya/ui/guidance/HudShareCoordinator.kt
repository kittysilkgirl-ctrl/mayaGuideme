package maya.ui.guidance

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import maya.domain.share.BuildLocationSharePayloadUseCase
import maya.domain.share.CapturedShareBundle
import maya.domain.share.LocationShareTelemetrySnapshot
import maya.domain.share.ShareChannel
import maya.domain.share.ShareDispatchOutcome
import maya.domain.share.ShareDispatchRequest
import maya.domain.share.ShareImageProfile
import maya.domain.share.ShareIntentDispatcher
import maya.domain.share.ShareRecipient
import maya.domain.share.ShareRecipientDialogUiState
import maya.domain.share.ShareRecipientValidator
import maya.domain.share.ShareSnapshotCapturer

/**
 * Optional dependency bundle for the 3-channel top-right HUD share workflow (`SMS`, `MMS`, `Email`).
 */
data class HudShareDependencies(
    val buildPayloadUseCase: BuildLocationSharePayloadUseCase? = null,
    val snapshotCapturer: ShareSnapshotCapturer? = null,
    val intentDispatcher: ShareIntentDispatcher? = null
)

/**
 * Coordinates the consent-gated, re-entrancy-locked top-right HUD share flow (`DEC-009` / Spec `DEC-005`):
 * - Blocks all share triggers before `consentGranted == true` and ignores rapid duplicate taps.
 * - Launches the zero-permission Contact Picker first and returns cleanly on cancellation with
 *   zero error dialog, zero capture, and zero temp file writes.
 * - Validates dialable phone numbers (`SMS`/`MMS`) and email addresses (`EMAIL`) inside
 *   `ShareRecipientConfirmDialog`.
 * - Bypasses snapshot capture completely for `SMS`, while capturing `MMS_768P` (`<= 300 KB`) or
 *   `EMAIL_1080P` (`Q88`) B&W high-pass bundles for `MMS` and `Email`.
 */
internal class HudShareCoordinator(
    private val scope: CoroutineScope,
    private val dependencies: HudShareDependencies,
    private val stateFlow: MutableStateFlow<GuidanceUiState>
) {

    private var activeShareJob: Job? = null

    fun requestShareChannel(channel: ShareChannel) {
        stateFlow.update { current ->
            val locked = !current.consentGranted ||
                current.isShareInFlight ||
                current.pendingContactPickChannel != null ||
                current.shareRecipientDialog != null
            if (locked) {
                current
            } else {
                current.copy(
                    isCameraFrameVisible = false,
                    pendingContactPickChannel = channel,
                    contactPickerRequestNonce = current.contactPickerRequestNonce + 1L,
                    shareStatusNotice = null
                )
            }
        }
    }

    fun onContactPickerCancelled() {
        stateFlow.update { current ->
            current.copy(pendingContactPickChannel = null)
        }
    }

    fun onContactPicked(displayName: String?, rawDestination: String?) {
        stateFlow.update { current ->
            val channel = current.pendingContactPickChannel
            when {
                channel == null -> current
                !current.consentGranted -> current.copy(pendingContactPickChannel = null)
                else -> {
                    val cleaned = rawDestination?.trim().orEmpty()
                    val cleanedName = displayName?.trim()?.takeIf(String::isNotEmpty)
                    current.copy(
                        pendingContactPickChannel = null,
                        shareRecipientDialog = ShareRecipientDialogUiState(
                            channel = channel,
                            displayName = cleanedName,
                            destination = cleaned,
                            validationPrompt = ShareRecipientValidator.validate(channel, cleaned)
                        )
                    )
                }
            }
        }
    }

    fun updateRecipientInput(destination: String) {
        stateFlow.update { current ->
            val dialog = current.shareRecipientDialog
            if (dialog == null) {
                current
            } else {
                current.copy(
                    shareRecipientDialog = dialog.copy(
                        destination = destination,
                        validationPrompt = ShareRecipientValidator.validate(dialog.channel, destination)
                    )
                )
            }
        }
    }

    fun repickContact() {
        stateFlow.update { current ->
            val dialog = current.shareRecipientDialog
            if (!current.consentGranted || current.isShareInFlight || dialog == null) {
                current
            } else {
                current.copy(
                    shareRecipientDialog = null,
                    pendingContactPickChannel = dialog.channel,
                    contactPickerRequestNonce = current.contactPickerRequestNonce + 1L
                )
            }
        }
    }

    fun dismissRecipientDialog() {
        stateFlow.update { current ->
            current.copy(
                pendingContactPickChannel = null,
                shareRecipientDialog = null
            )
        }
    }

    fun confirmSend() {
        val current = stateFlow.value
        val dialog = current.shareRecipientDialog
        val canProceed = current.consentGranted &&
            !current.isShareInFlight &&
            dialog != null &&
            dialog.isSendEnabled
        if (!canProceed || dialog == null) return

        val confirmedRecipient = ShareRecipient(
            channel = dialog.channel,
            displayName = dialog.displayName,
            destination = dialog.destination.trim()
        )
        stateFlow.update {
            it.copy(
                shareRecipientDialog = null,
                isShareInFlight = true,
                shareStatusNotice = null
            )
        }

        activeShareJob?.cancel()
        activeShareJob = scope.launch {
            try {
                executeConfirmedShare(confirmedRecipient)
            } finally {
                stateFlow.update { it.copy(isShareInFlight = false) }
            }
        }
    }

    private suspend fun executeConfirmedShare(recipient: ShareRecipient) {
        val stateSnapshot = stateFlow.value
        if (!stateSnapshot.consentGranted) return

        val payloadText = HudShareExecutionSupport.buildPayloadText(dependencies, stateSnapshot)
        val bundle = HudShareExecutionSupport.captureSnapshotsIfRequired(
            dependencies = dependencies,
            channel = recipient.channel,
            hasCameraPermission = stateFlow.value.hasCameraPermission
        )
        if (!stateFlow.value.consentGranted) return

        val dispatcher = dependencies.intentDispatcher
        val outcome = dispatcher?.dispatchShare(
            ShareDispatchRequest(
                channel = recipient.channel,
                recipient = recipient,
                payloadText = payloadText,
                attachmentFiles = bundle.attachmentFiles
            )
        ) ?: ShareDispatchOutcome.Failed("Sharing service is unavailable.")

        val finalNotice = HudShareExecutionSupport.resolveNotice(bundle.statusNotice, outcome)
        stateFlow.update { it.copy(shareStatusNotice = finalNotice) }
    }

    fun cancelAndReset() {
        activeShareJob?.cancel()
        activeShareJob = null
        stateFlow.update {
            it.copy(
                pendingContactPickChannel = null,
                shareRecipientDialog = null,
                isShareInFlight = false,
                shareStatusNotice = null
            )
        }
    }
}

private object HudShareExecutionSupport {

    suspend fun buildPayloadText(
        dependencies: HudShareDependencies,
        state: GuidanceUiState
    ): String {
        val telemetry = toTelemetrySnapshot(state)
        val useCase = dependencies.buildPayloadUseCase
        return useCase?.execute(telemetry) ?: formatFallbackText(telemetry)
    }

    suspend fun captureSnapshotsIfRequired(
        dependencies: HudShareDependencies,
        channel: ShareChannel,
        hasCameraPermission: Boolean
    ): CapturedShareBundle = when (channel) {
        ShareChannel.SMS -> CapturedShareBundle()
        ShareChannel.MMS -> captureWithProfile(
            dependencies = dependencies,
            profile = ShareImageProfile.MMS_768P,
            hasCameraPermission = hasCameraPermission
        )
        ShareChannel.EMAIL -> captureWithProfile(
            dependencies = dependencies,
            profile = ShareImageProfile.EMAIL_1080P,
            hasCameraPermission = hasCameraPermission
        )
    }

    private suspend fun captureWithProfile(
        dependencies: HudShareDependencies,
        profile: ShareImageProfile,
        hasCameraPermission: Boolean
    ): CapturedShareBundle = dependencies.snapshotCapturer?.captureShareBundle(
        profile = profile,
        hasCameraPermission = hasCameraPermission
    ) ?: CapturedShareBundle(
        degradedToTextOnly = true,
        statusNotice = "Snapshot service unavailable — sharing location telemetry text."
    )

    fun toTelemetrySnapshot(state: GuidanceUiState): LocationShareTelemetrySnapshot {
        val loc = state.resolvedLocation
        val accuracy = state.reconciledFix?.accuracyMeters ?: loc?.confidenceMeters?.toFloat()
        return LocationShareTelemetrySnapshot(
            hasLocationPermission = state.hasLocationPermission,
            isOffline = state.isOffline,
            cachedLatitude = loc?.latitude,
            cachedLongitude = loc?.longitude,
            cachedAccuracyMeters = accuracy,
            compassHeadingDegrees = state.compassHeadingDegrees,
            what3words = loc?.what3words,
            matchedLandmarkName = state.matchedLandmarkName,
            streetAddress = state.visibleStreetAddress,
            nearbyWaypoints = if (state.isHostedReconciled) state.comparableWaypoints else emptyList()
        )
    }

    fun resolveNotice(captureNotice: String?, outcome: ShareDispatchOutcome): String? {
        val dispatchNotice = when (outcome) {
            is ShareDispatchOutcome.Launched -> outcome.statusNotice
            is ShareDispatchOutcome.Failed -> outcome.reason
        }
        return listOfNotNull(captureNotice, dispatchNotice)
            .distinct()
            .takeIf { it.isNotEmpty() }
            ?.joinToString(" ")
    }

    private fun formatFallbackText(snapshot: LocationShareTelemetrySnapshot): String {
        val gpsLine = if (snapshot.cachedLatitude != null && snapshot.cachedLongitude != null) {
            "GPS: ${snapshot.cachedLatitude}, ${snapshot.cachedLongitude}"
        } else {
            "GPS: unavailable"
        }
        return "${BuildLocationSharePayloadUseCase.SHARE_HEADER}\n$gpsLine"
    }
}

/**
 * Initiates the consent-gated top-right HUD share flow (`SMS`, `MMS`, or `EMAIL`).
 */
fun GuidanceViewModel.onHudShareClick(channel: ShareChannel) {
    hudShareCoordinator.requestShareChannel(channel)
}

/**
 * Handles system Contact Picker cancellation cleanly with zero error dialog and zero capture.
 */
fun GuidanceViewModel.onHudShareContactPickerCancelled() {
    hudShareCoordinator.onContactPickerCancelled()
}

/**
 * Opens `ShareRecipientConfirmDialog` with the one-shot contact data extracted by the picker callback.
 */
fun GuidanceViewModel.onHudShareContactPicked(displayName: String?, destination: String?) {
    hudShareCoordinator.onContactPicked(displayName, destination)
}

/**
 * Updates the editable recipient phone number or email address in `ShareRecipientConfirmDialog`.
 */
fun GuidanceViewModel.onHudShareRecipientChanged(destination: String) {
    hudShareCoordinator.updateRecipientInput(destination)
}

/**
 * Re-opens the system Contact Picker from `ShareRecipientConfirmDialog`.
 */
fun GuidanceViewModel.onHudShareRepickContact() {
    hudShareCoordinator.repickContact()
}

/**
 * Cancels `ShareRecipientConfirmDialog` cleanly without capturing snapshots or writing temp files.
 */
fun GuidanceViewModel.onHudShareDismiss() {
    hudShareCoordinator.dismissRecipientDialog()
}

/**
 * Confirms recipient and dispatches text-only SMS or B&W high-pass MMS / Email share bundle.
 */
fun GuidanceViewModel.onHudShareConfirmSend() {
    hudShareCoordinator.confirmSend()
}

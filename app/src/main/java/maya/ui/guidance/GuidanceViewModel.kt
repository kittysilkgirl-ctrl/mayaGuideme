package maya.ui.guidance

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import maya.core.storage.SecurePreferencesStore
import maya.domain.camera.CameraCaptureGateway
import maya.domain.image.EncodedSpatialImage
import maya.domain.location.CompassSensorProvider
import maya.domain.location.NetworkConnectivityProvider
import maya.domain.model.CompassAccuracy
import maya.domain.model.CompassHeading
import maya.domain.model.GuidanceError
import maya.domain.model.GuidanceErrorFormatter
import maya.domain.model.GuidanceResult
import maya.domain.model.TelemetryValidators
import maya.domain.time.QuotaClock
import maya.domain.usecase.MotionSample
import maya.domain.usecase.ReconcileInput
import maya.domain.usecase.ReconcileLocationUseCase
import maya.domain.usecase.ResolveGuidanceLocationUseCase

/**
 * Domain interactor and clock bundle for [GuidanceViewModel] keeping constructor arity compact.
 */
data class GuidanceInteractors(
    val resolveLocationUseCase: ResolveGuidanceLocationUseCase,
    val reconcileLocationUseCase: ReconcileLocationUseCase? = null,
    val quotaClock: QuotaClock = QuotaClock { System.currentTimeMillis() }
)

private data class ObservedPreferences(
    val consentGranted: Boolean,
    val geminiKey: String?,
    val what3wordsKey: String?,
    val showExactCoordinates: Boolean
)

/**
 * ViewModel for spatial guidance, hosted `maya-spatial-edge` reconciliation (both no-photo
 * and CameraX with-photo), immediate GPS map centering, compass heading HUD, privacy-first
 * coordinate visibility toggle, and 24-hour edge-triggered quota warning latches.
 */
class GuidanceViewModel(
    internal val preferencesStore: SecurePreferencesStore,
    private val cameraCaptureGateway: CameraCaptureGateway,
    private val interactors: GuidanceInteractors,
    private val compassSensorProvider: CompassSensorProvider,
    private val networkConnectivityProvider: NetworkConnectivityProvider,
    externalScope: CoroutineScope? = null
) : ViewModel() {

    constructor(
        preferencesStore: SecurePreferencesStore,
        cameraCaptureGateway: CameraCaptureGateway,
        resolveLocationUseCase: ResolveGuidanceLocationUseCase,
        compassSensorProvider: CompassSensorProvider,
        networkConnectivityProvider: NetworkConnectivityProvider,
        externalScope: CoroutineScope? = null
    ) : this(
        preferencesStore = preferencesStore,
        cameraCaptureGateway = cameraCaptureGateway,
        interactors = GuidanceInteractors(resolveLocationUseCase = resolveLocationUseCase),
        compassSensorProvider = compassSensorProvider,
        networkConnectivityProvider = networkConnectivityProvider,
        externalScope = externalScope
    )

    private val resolveLocationUseCase: ResolveGuidanceLocationUseCase
        get() = interactors.resolveLocationUseCase

    private val quotaCoordinator = QuotaLatchCoordinator(
        preferencesStore = preferencesStore,
        quotaClock = interactors.quotaClock
    )

    internal val scope: CoroutineScope = externalScope ?: viewModelScope

    internal val mutableUiState = MutableStateFlow(GuidanceUiState())
    val uiState: StateFlow<GuidanceUiState> = mutableUiState.asStateFlow()

    private var cachedGeminiKey: String? = null
    private var cachedWhat3wordsKey: String? = null
    private var latestCompassHeading: CompassHeading = CompassHeading(0f, CompassAccuracy.MEDIUM)
    internal var hasAutoOpenedCameraOnLaunch: Boolean = false
    private var compassJob: Job? = null
    private var gpsAnchorJob: Job? = null
    private var captureJob: Job? = null

    private val flowContext: GuidanceFlowContext by lazy {
        GuidanceFlowContext(
            interactors = interactors,
            quotaCoordinator = quotaCoordinator,
            orientationProvider = { latestCompassHeading },
            isOnlineProvider = networkConnectivityProvider::isOnline,
            stateFlow = mutableUiState
        )
    }

    init {
        scope.launch {
            combine(
                preferencesStore.consentGrantedFlow,
                preferencesStore.geminiApiKeyFlow,
                preferencesStore.what3wordsApiKeyFlow,
                preferencesStore.showExactCoordinatesFlow
            ) { consentGranted, geminiKey, what3wordsKey, showExactCoords ->
                ObservedPreferences(consentGranted, geminiKey, what3wordsKey, showExactCoords)
            }.collect { prefs ->
                cachedGeminiKey = prefs.geminiKey
                cachedWhat3wordsKey = prefs.what3wordsKey
                mutableUiState.update { current ->
                    current.copy(
                        consentGranted = prefs.consentGranted,
                        hasGeminiByok = !prefs.geminiKey.isNullOrBlank(),
                        hasWhat3wordsByok = !prefs.what3wordsKey.isNullOrBlank(),
                        showExactCoordinates = prefs.showExactCoordinates,
                        isOffline = !networkConnectivityProvider.isOnline(),
                        isCameraFrameVisible = if (prefs.consentGranted) {
                            current.isCameraFrameVisible
                        } else {
                            false
                        }
                    )
                }
                if (prefs.consentGranted) {
                    if (compassJob == null) {
                        compassJob = scope.launch {
                            collectCompassHeadings(
                                compassSensorProvider = compassSensorProvider,
                                onHeadingAccepted = { latestCompassHeading = it },
                                stateFlow = mutableUiState
                            )
                        }
                    }
                } else {
                    compassJob?.cancel()
                    compassJob = null
                    gpsAnchorJob?.cancel()
                    gpsAnchorJob = null
                    captureJob?.cancel()
                    captureJob = null
                }
            }
        }
    }

    /**
     * Updates runtime permission state after user evaluation/result from the host Activity.
     */
    fun onPermissionsUpdated(
        hasCameraPermission: Boolean,
        hasLocationPermission: Boolean,
        isPermanentlyDenied: Boolean
    ) {
        val allGranted = hasCameraPermission && hasLocationPermission
        val current = mutableUiState.value
        val isBusy = current.isResolving || current.isReconciling
        val canAutoOpen = current.consentGranted && allGranted && !hasAutoOpenedCameraOnLaunch
        val shouldAutoOpen = canAutoOpen && !isBusy

        if (shouldAutoOpen) {
            hasAutoOpenedCameraOnLaunch = true
        }

        mutableUiState.update { state ->
            state.copy(
                hasCameraPermission = hasCameraPermission,
                hasLocationPermission = hasLocationPermission,
                isPermissionPromptInFlight = false,
                isPermissionPermanentlyDenied = !allGranted && isPermanentlyDenied,
                permissionMessage = if (allGranted) null else PERMISSION_DENIED_MESSAGE,
                isCameraFrameVisible = when {
                    !state.consentGranted || !allGranted -> false
                    shouldAutoOpen -> true
                    else -> state.isCameraFrameVisible
                },
                isOffline = !networkConnectivityProvider.isOnline()
            )
        }
    }

    /**
     * Handles `'Find Me'` button taps. Ignored while resolving/reconciling or without consent.
     */
    fun onFindMeClick() {
        val state = mutableUiState.value
        if (!state.consentGranted || state.isResolving || state.isReconciling) return
        if (!state.hasLocationPermission) {
            resolveLocationUseCase.diagnosticsLogger.logFailure(
                "find_me_permission",
                GuidanceError.PermissionDenied(setOf("android.permission.ACCESS_FINE_LOCATION"))
            )
            mutableUiState.update {
                it.copy(
                    isCameraFrameVisible = false,
                    permissionMessage = if (it.isPermissionPromptInFlight) {
                        null
                    } else {
                        PERMISSION_DENIED_MESSAGE
                    }
                )
            }
            return
        }

        val reconcileUseCase = interactors.reconcileLocationUseCase
        mutableUiState.update {
            it.copy(
                permissionMessage = if (state.hasCameraPermission || reconcileUseCase != null) {
                    null
                } else {
                    PERMISSION_DENIED_MESSAGE
                },
                errorDialogMessage = null,
                isCameraFrameVisible = if (reconcileUseCase != null) false else state.hasCameraPermission,
                isReconciling = reconcileUseCase != null,
                isOffline = !networkConnectivityProvider.isOnline()
            )
        }

        gpsAnchorJob?.cancel()
        gpsAnchorJob = scope.launch {
            executeFindMeFlow(
                ctx = flowContext,
                what3wordsKey = cachedWhat3wordsKey
            )
        }
    }

    /**
     * Opens the live CameraX capture overlay on user request when permissions are granted.
     */
    fun openCameraFrame() {
        val state = mutableUiState.value
        if (!state.consentGranted || state.isResolving || state.isReconciling) return
        if (!state.hasRequiredPermissions) {
            mutableUiState.update {
                it.copy(
                    isCameraFrameVisible = false,
                    permissionMessage = if (it.isPermissionPromptInFlight) {
                        null
                    } else {
                        PERMISSION_DENIED_MESSAGE
                    }
                )
            }
        } else {
            mutableUiState.update {
                it.copy(
                    isCameraFrameVisible = true,
                    permissionMessage = null,
                    errorDialogMessage = null
                )
            }
        }
    }

    /**
     * Closes the live camera capture frame without triggering a capture.
     */
    fun dismissCameraFrame() {
        mutableUiState.update { it.copy(isCameraFrameVisible = false) }
    }

    /**
     * Handles CameraX preview/capture bind failure.
     */
    fun onCameraBindFailed() {
        val error = GuidanceError.CameraUnavailable("Camera preview could not be bound")
        resolveLocationUseCase.diagnosticsLogger.logFailure("camera_bind", error)
        mutableUiState.update {
            it.copy(
                isCameraFrameVisible = false,
                isResolving = false,
                isReconciling = false,
                capturedThumbnail = null,
                errorDialogMessage = GuidanceErrorFormatter.toUserMessage(error)
            )
        }
    }

    /**
     * Handles `'Take Picture'` CTA: captures and preprocesses the 768px high-pass grayscale image
     * and dispatches hosted multimodal `maya-spatial-edge` reconciliation.
     */
    fun onTakePicture() {
        val state = mutableUiState.value
        val isBusy = state.isResolving || state.isReconciling
        if (!state.consentGranted || isBusy || !state.hasRequiredPermissions) return

        gpsAnchorJob?.cancel()
        mutableUiState.update {
            it.copy(
                isResolving = true,
                isReconciling = interactors.reconcileLocationUseCase != null,
                errorDialogMessage = null,
                quotaDialogUrl = null,
                quotaReasonDetail = null,
                isOffline = !networkConnectivityProvider.isOnline()
            )
        }

        captureJob?.cancel()
        captureJob = scope.launch {
            when (val captureResult = cameraCaptureGateway.captureAndProcess()) {
                is GuidanceResult.Failure -> {
                    resolveLocationUseCase.diagnosticsLogger.logFailure(
                        "camera_capture",
                        captureResult.error
                    )
                    mutableUiState.update {
                        it.copy(isCameraFrameVisible = false)
                            .withResolutionFailure(captureResult.error)
                    }
                }
                is GuidanceResult.Success -> {
                    val encoded = captureResult.value
                    mutableUiState.update {
                        it.copy(
                            isCameraFrameVisible = false,
                            capturedThumbnail = GrayscaleThumbnail(
                                widthPx = encoded.widthPx,
                                heightPx = encoded.heightPx,
                                argbPixels = encoded.thumbnailArgbPixels
                            )
                        )
                    }
                    executeCapturedPhotoFlow(
                        ctx = flowContext,
                        encoded = encoded,
                        keys = cachedGeminiKey to cachedWhat3wordsKey
                    )
                }
            }
        }
    }

    /**
     * Dismisses the capture/resolution error dialog and clears any leftover top-right thumbnail.
     */
    fun dismissErrorDialog() {
        mutableUiState.update {
            it.copy(
                errorDialogMessage = null,
                capturedThumbnail = null
            )
        }
    }

    /**
     * Clears the current [GuidanceUiState.activeQuotaWarningDialog] and pops the next queued
     * channel warning in FIFO order if non-empty.
     */
    fun onQuotaWarningDismissed() {
        val nextQueued = quotaCoordinator.popNextOrNull()
        mutableUiState.update {
            it.copy(activeQuotaWarningDialog = nextQueued)
        }
    }

    /**
     * Clears the current [GuidanceUiState.activeQuotaWarningDialog] and opens BYOK Settings.
     */
    fun onQuotaWarningOpenSettings() {
        mutableUiState.update {
            it.copy(
                activeQuotaWarningDialog = null,
                isByokSettingsDialogVisible = true
            )
        }
    }

    /**
     * Closes the BYOK Settings flag on [GuidanceUiState] and reveals any remaining queued channel dialog.
     */
    fun onByokSettingsClosed() {
        mutableUiState.update { current ->
            val nextDialog = current.activeQuotaWarningDialog ?: quotaCoordinator.popNextOrNull()
            current.copy(
                isByokSettingsDialogVisible = false,
                activeQuotaWarningDialog = nextDialog
            )
        }
    }

    companion object {
        const val PERMISSION_DENIED_MESSAGE = "you havent granted permission"
    }
}

/**
 * Records that the system runtime permission dialog is actively in flight so no premature
 * `"you havent granted permission"` banner renders behind the OS prompt (`rc2-gold-review-hardening` Scenario 1).
 */
fun GuidanceViewModel.onPermissionPromptStarted(
    hasCameraPermission: Boolean = false,
    hasLocationPermission: Boolean = false
) {
    mutableUiState.update { current ->
        current.copy(
            hasCameraPermission = hasCameraPermission,
            hasLocationPermission = hasLocationPermission,
            isPermissionPromptInFlight = true,
            permissionMessage = null,
            isCameraFrameVisible = false
        )
    }
}

/**
 * Toggles deliberate visibility of exact latitude/longitude coordinates and persists the user's
 * preference in [SecurePreferencesStore] (`rc2-gold-review-hardening` Scenario 6).
 */
fun GuidanceViewModel.toggleExactCoordinates() {
    val nextVisible = !mutableUiState.value.showExactCoordinates
    setShowExactCoordinates(nextVisible)
}

/**
 * Sets deliberate visibility of exact latitude/longitude coordinates and persists the flag.
 */
fun GuidanceViewModel.setShowExactCoordinates(visible: Boolean) {
    mutableUiState.update { it.copy(showExactCoordinates = visible) }
    scope.launch {
        preferencesStore.setShowExactCoordinates(visible)
    }
}

/**
 * Opens the Maya Guide Me methodology & credits modal bottom sheet.
 */
fun GuidanceViewModel.openAboutSheet() {
    mutableUiState.update { it.copy(isAboutSheetVisible = true) }
}

/**
 * Dismisses the Maya Guide Me methodology & credits modal bottom sheet.
 */
fun GuidanceViewModel.dismissAboutSheet() {
    mutableUiState.update { it.copy(isAboutSheetVisible = false) }
}

/**
 * Dismisses the legacy HTTP 429 quota dialog and clears any leftover top-right thumbnail.
 */
fun GuidanceViewModel.dismissQuotaDialog() {
    mutableUiState.update {
        it.copy(
            quotaDialogUrl = null,
            quotaReasonDetail = null,
            capturedThumbnail = null
        )
    }
}

private suspend fun collectCompassHeadings(
    compassSensorProvider: CompassSensorProvider,
    onHeadingAccepted: (CompassHeading) -> Unit,
    stateFlow: MutableStateFlow<GuidanceUiState>
) {
    compassSensorProvider.observeHeading().collect { result ->
        when (result) {
            is GuidanceResult.Success -> {
                onHeadingAccepted(result.value)
                stateFlow.update {
                    it.copy(
                        compassHeadingDegrees = result.value.azimuthDegrees,
                        compassHeadingLabel = TelemetryValidators.formatCompassHeading(
                            result.value.azimuthDegrees
                        ),
                        isCompassUnavailable = false
                    )
                }
            }
            is GuidanceResult.Failure -> stateFlow.update {
                it.copy(
                    compassHeadingDegrees = null,
                    compassHeadingLabel = null,
                    isCompassUnavailable = true
                )
            }
        }
    }
}

private data class GuidanceFlowContext(
    val interactors: GuidanceInteractors,
    val quotaCoordinator: QuotaLatchCoordinator,
    val orientationProvider: () -> CompassHeading,
    val isOnlineProvider: () -> Boolean,
    val stateFlow: MutableStateFlow<GuidanceUiState>
)

private suspend fun executeFindMeFlow(
    ctx: GuidanceFlowContext,
    what3wordsKey: String?
) {
    val consentGranted = ctx.stateFlow.value.consentGranted
    val reconcileUseCase = ctx.interactors.reconcileLocationUseCase
    val nowProvider = ctx.interactors.quotaClock::nowEpochMs
    if (reconcileUseCase != null) {
        val result = reconcileUseCase.execute(
            ReconcileInput(
                consentGranted = consentGranted,
                imageBase64 = null,
                what3wordsApiKey = what3wordsKey,
                orientation = ctx.orientationProvider(),
                latestMotionProvider = {
                    MotionSample(
                        speedMps = null,
                        headingDegrees = ctx.orientationProvider().azimuthDegrees
                    )
                },
                onLocalGpsReady = { gpsAnchored ->
                    ctx.stateFlow.update { it.withLocationCentered(gpsAnchored, nowProvider()) }
                }
            )
        )
        applyReconcileResult(ctx, result, refreshOfflineFlag = true)
    } else {
        when (val anchorResult = ctx.interactors.resolveLocationUseCase.acquireGpsAnchor(consentGranted)) {
            is GuidanceResult.Success -> ctx.stateFlow.update { current ->
                current.withLocationCentered(anchorResult.value, nowProvider())
            }
            is GuidanceResult.Failure -> ctx.stateFlow.update { current ->
                current.copy(isCameraFrameVisible = false).withResolutionFailure(anchorResult.error)
            }
        }
    }
}

private suspend fun executeCapturedPhotoFlow(
    ctx: GuidanceFlowContext,
    encoded: EncodedSpatialImage,
    keys: Pair<String?, String?>
) {
    val reconcileUseCase = ctx.interactors.reconcileLocationUseCase
    val nowProvider = ctx.interactors.quotaClock::nowEpochMs
    if (reconcileUseCase != null) {
        val result = reconcileUseCase.execute(
            ReconcileInput(
                consentGranted = ctx.stateFlow.value.consentGranted,
                imageBase64 = encoded.base64Data,
                what3wordsApiKey = keys.second,
                orientation = ctx.orientationProvider(),
                latestMotionProvider = {
                    MotionSample(
                        speedMps = null,
                        headingDegrees = ctx.orientationProvider().azimuthDegrees
                    )
                },
                onLocalGpsReady = { gpsAnchored ->
                    ctx.stateFlow.update { it.withLocationCentered(gpsAnchored, nowProvider()) }
                }
            )
        )
        applyReconcileResult(ctx, result, refreshOfflineFlag = false)
    } else {
        val resolvedResult = ctx.interactors.resolveLocationUseCase.execute(
            image = encoded,
            consentGranted = ctx.stateFlow.value.consentGranted,
            geminiApiKey = keys.first,
            what3wordsApiKey = keys.second,
            onGpsAnchored = { gpsAnchored ->
                ctx.stateFlow.update { it.withLocationCentered(gpsAnchored, nowProvider()) }
            }
        )
        when (resolvedResult) {
            is GuidanceResult.Success -> ctx.stateFlow.update {
                it.withLocationCentered(resolvedResult.value, nowProvider()).copy(
                    isResolving = false,
                    capturedThumbnail = null,
                    errorDialogMessage = null,
                    quotaDialogUrl = null,
                    quotaReasonDetail = null
                )
            }
            is GuidanceResult.Failure -> ctx.stateFlow.update {
                it.withResolutionFailure(resolvedResult.error)
            }
        }
    }
}

private suspend fun applyReconcileResult(
    ctx: GuidanceFlowContext,
    result: GuidanceResult<maya.domain.reconcile.ReconciledFix>,
    refreshOfflineFlag: Boolean
) {
    val nowMs = ctx.interactors.quotaClock.nowEpochMs()
    when (result) {
        is GuidanceResult.Success -> {
            val nextDialog = ctx.quotaCoordinator.evaluateReconciledFix(
                fix = result.value,
                currentActiveDialog = ctx.stateFlow.value.activeQuotaWarningDialog
            )
            ctx.stateFlow.update { current ->
                val updated = current.withReconciledFix(
                    fix = result.value,
                    recordedAtEpochMs = nowMs,
                    activeQuotaWarningDialog = nextDialog
                )
                if (refreshOfflineFlag) updated.copy(isOffline = !ctx.isOnlineProvider()) else updated
            }
        }
        is GuidanceResult.Failure -> ctx.stateFlow.update { current ->
            val closed = if (refreshOfflineFlag) current.copy(isCameraFrameVisible = false) else current
            closed.withResolutionFailure(result.error)
        }
    }
}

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
import maya.domain.usecase.MotionSample
import maya.domain.usecase.ReconcileInput
import maya.domain.usecase.ReconcileLocationUseCase
import maya.domain.usecase.ResolveGuidanceLocationUseCase

/**
 * Domain interactor bundle for [GuidanceViewModel] keeping constructor arity compact.
 */
data class GuidanceInteractors(
    val resolveLocationUseCase: ResolveGuidanceLocationUseCase,
    val reconcileLocationUseCase: ReconcileLocationUseCase? = null
)

/**
 * ViewModel for Drop 1 spatial guidance, hosted `maya-spatial-edge` reconciliation (both no-photo
 * and CameraX with-photo), immediate GPS map centering, and compass heading HUD.
 *
 * Strictly enforces the hard `consent_granted` gate before observing sensors or dispatching
 * any capture/telemetry work, and never swallows diagnostic error reasons.
 */
class GuidanceViewModel(
    private val preferencesStore: SecurePreferencesStore,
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

    private val scope: CoroutineScope = externalScope ?: viewModelScope

    private val _uiState = MutableStateFlow(GuidanceUiState())
    val uiState: StateFlow<GuidanceUiState> = _uiState.asStateFlow()

    private var cachedGeminiKey: String? = null
    private var cachedWhat3wordsKey: String? = null
    private var latestCompassHeading: CompassHeading = CompassHeading(0f, CompassAccuracy.MEDIUM)
    private var hasAutoOpenedCameraOnLaunch: Boolean = false
    private var compassJob: Job? = null
    private var gpsAnchorJob: Job? = null
    private var captureJob: Job? = null

    init {
        observePreferences()
    }

    /**
     * Observes persisted consent and BYOK flags immediately on launch.
     * Starts compass collection strictly after `consentGranted == true` and cancels all
     * in-flight work if consent is ever revoked.
     *
     * Verified by:
     * - GuidanceViewModelTest.`consented launch checks BYOK and auto-opens camera`
     * - GuidanceViewModelTest.`hard consent gate blocks capture and compass sensors`
     */
    private fun observePreferences() {
        scope.launch {
            combine(
                preferencesStore.consentGrantedFlow,
                preferencesStore.geminiApiKeyFlow,
                preferencesStore.what3wordsApiKeyFlow
            ) { consentGranted, geminiKey, what3wordsKey ->
                Triple(consentGranted, geminiKey, what3wordsKey)
            }.collect { (consentGranted, geminiKey, what3wordsKey) ->
                cachedGeminiKey = geminiKey
                cachedWhat3wordsKey = what3wordsKey
                _uiState.update { current ->
                    current.copy(
                        consentGranted = consentGranted,
                        hasGeminiByok = !geminiKey.isNullOrBlank(),
                        hasWhat3wordsByok = !what3wordsKey.isNullOrBlank(),
                        isOffline = !networkConnectivityProvider.isOnline(),
                        isCameraFrameVisible = if (consentGranted) current.isCameraFrameVisible else false
                    )
                }
                if (consentGranted) {
                    startCompassObservationIfNeeded()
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
     * Updates runtime permission state from the host Activity.
     * Auto-opens the live camera capture frame once on consented launch when permissions are granted,
     * or surfaces `'you havent granted permission'` while keeping `'Find Me'` available.
     *
     * Verified by:
     * - GuidanceViewModelTest.`consented launch checks BYOK and auto-opens camera`
     * - GuidanceViewModelTest.`consented launch without permissions keeps camera closed and shows denied message`
     */
    fun onPermissionsUpdated(
        hasCameraPermission: Boolean,
        hasLocationPermission: Boolean,
        isPermanentlyDenied: Boolean
    ) {
        val allGranted = hasCameraPermission && hasLocationPermission
        val current = _uiState.value
        val shouldAutoOpen = current.consentGranted &&
            allGranted &&
            !hasAutoOpenedCameraOnLaunch &&
            !current.isResolving

        if (shouldAutoOpen) {
            hasAutoOpenedCameraOnLaunch = true
        }

        _uiState.update { state ->
            state.copy(
                hasCameraPermission = hasCameraPermission,
                hasLocationPermission = hasLocationPermission,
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
     * When [GuidanceInteractors.reconcileLocationUseCase] is wired, executes first-class no-photo
     * spatial reconciliation (`imageBase64 = null`) directly on the map while keeping the HUD and
     * live compass active; otherwise executes legacy GPS centering + camera frame reopen.
     *
     * Verified by:
     * - GuidanceViewModelTest.`hosted no-photo Find Me reconciles pin and comparable waypoints`
     * - GuidanceViewModelTest.`hosted reconciliation offline fallback keeps RAW_GPS_FALLBACK without error dialog`
     * - GuidanceViewModelTest.`Find Me immediately centers map on GPS fix before taking picture`
     * - GuidanceViewModelTest.`Find Me re-opens camera frame after dismissal when permissions are granted`
     */
    fun onFindMeClick() {
        val state = _uiState.value
        if (!state.consentGranted || state.isResolving || state.isReconciling) return
        if (!state.hasLocationPermission) {
            resolveLocationUseCase.diagnosticsLogger.logFailure(
                "find_me_permission",
                GuidanceError.PermissionDenied(setOf("android.permission.ACCESS_FINE_LOCATION"))
            )
            _uiState.update {
                it.copy(
                    isCameraFrameVisible = false,
                    permissionMessage = PERMISSION_DENIED_MESSAGE
                )
            }
            return
        }

        val reconcileUseCase = interactors.reconcileLocationUseCase
        _uiState.update {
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
                interactors = interactors,
                consentGranted = _uiState.value.consentGranted,
                orientationProvider = { latestCompassHeading },
                isOnlineProvider = networkConnectivityProvider::isOnline,
                stateFlow = _uiState
            )
        }
    }

    /**
     * Opens the live CameraX capture overlay on user request when both Camera and Location
     * permissions are granted.
     *
     * Verified by:
     * - GuidanceViewModelTest.`hosted with-photo Take Picture reconciles multimodal fix and unlocks UI`
     */
    fun openCameraFrame() {
        val state = _uiState.value
        if (!state.consentGranted || state.isResolving) return
        if (!state.hasRequiredPermissions) {
            _uiState.update {
                it.copy(
                    isCameraFrameVisible = false,
                    permissionMessage = PERMISSION_DENIED_MESSAGE
                )
            }
        } else {
            _uiState.update {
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
     *
     * Verified by:
     * - GuidanceViewModelTest.`Find Me re-opens camera frame after dismissal when permissions are granted`
     */
    fun dismissCameraFrame() {
        _uiState.update { it.copy(isCameraFrameVisible = false) }
    }

    /**
     * Handles CameraX preview/capture bind failure by closing the camera frame, logging the
     * sanitized failure, and displaying a specific camera-unavailable diagnostic message.
     *
     * Verified by:
     * - GuidanceViewModelTest.`camera bind malfunction closes camera frame and shows capture error dialog`
     */
    fun onCameraBindFailed() {
        val error = GuidanceError.CameraUnavailable("Camera preview could not be bound")
        resolveLocationUseCase.diagnosticsLogger.logFailure("camera_bind", error)
        _uiState.update {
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
     * Handles `'camera take picture'` CTA: closes the live camera frame, captures and preprocesses
     * the 768px high-pass grayscale image, shows the 100.dp thumbnail + Maya loading spinner,
     * and dispatches either hosted multimodal `maya-spatial-edge` reconciliation or legacy BYOK resolution.
     *
     * Verified by:
     * - GuidanceViewModelTest.`hosted with-photo Take Picture reconciles multimodal fix and unlocks UI`
     * - GuidanceViewModelTest.`taking picture shows thumbnail then updates map`
     * - GuidanceViewModelTest.`capture failure preserves prior fix shows error dialog and OK cleans up thumbnail`
     */
    fun onTakePicture() {
        val state = _uiState.value
        if (!state.consentGranted || state.isResolving || !state.hasRequiredPermissions) return

        gpsAnchorJob?.cancel()
        _uiState.update {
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
                    resolveLocationUseCase.diagnosticsLogger.logFailure("camera_capture", captureResult.error)
                    _uiState.update {
                        it.copy(isCameraFrameVisible = false).withResolutionFailure(captureResult.error)
                    }
                }
                is GuidanceResult.Success -> {
                    val encoded = captureResult.value
                    _uiState.update {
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
                        encoded = encoded,
                        interactors = interactors,
                        keys = cachedGeminiKey to cachedWhat3wordsKey,
                        orientationProvider = { latestCompassHeading },
                        stateFlow = _uiState
                    )
                }
            }
        }
    }

    /**
     * Dismisses the capture/resolution error dialog and clears any leftover top-right thumbnail.
     *
     * Verified by:
     * - GuidanceViewModelTest.`capture failure preserves prior fix shows error dialog and OK cleans up thumbnail`
     */
    fun dismissErrorDialog() {
        _uiState.update {
            it.copy(
                errorDialogMessage = null,
                capturedThumbnail = null
            )
        }
    }

    /**
     * Dismisses the HTTP 429 quota dialog and clears any leftover top-right thumbnail.
     *
     * Verified by:
     * - GuidanceViewModelTest.`HTTP 429 EdgeQuotaExceeded clears thumbnail unlocks UI and opens quota dialog`
     */
    fun dismissQuotaDialog() {
        _uiState.update {
            it.copy(
                quotaDialogUrl = null,
                quotaReasonDetail = null,
                capturedThumbnail = null
            )
        }
    }

    /**
     * Starts observing hardware compass headings once consent is granted, gracefully reporting
     * unavailable sensor hardware without failing guidance.
     *
     * Verified by:
     * - GuidanceViewModelTest.`compass updates and missing compass sensor hardware are handled cleanly`
     */
    private fun startCompassObservationIfNeeded() {
        if (compassJob != null) return
        compassJob = scope.launch {
            compassSensorProvider.observeHeading().collect { result ->
                when (result) {
                    is GuidanceResult.Success -> {
                        latestCompassHeading = result.value
                        _uiState.update {
                            it.copy(
                                compassHeadingDegrees = result.value.azimuthDegrees,
                                compassHeadingLabel = TelemetryValidators.formatCompassHeading(
                                    result.value.azimuthDegrees
                                ),
                                isCompassUnavailable = false
                            )
                        }
                    }
                    is GuidanceResult.Failure -> _uiState.update {
                        it.copy(
                            compassHeadingDegrees = null,
                            compassHeadingLabel = null,
                            isCompassUnavailable = true
                        )
                    }
                }
            }
        }
    }

    companion object {
        const val PERMISSION_DENIED_MESSAGE = "you havent granted permission"
    }
}

private suspend fun executeFindMeFlow(
    interactors: GuidanceInteractors,
    consentGranted: Boolean,
    orientationProvider: () -> CompassHeading,
    isOnlineProvider: () -> Boolean,
    stateFlow: MutableStateFlow<GuidanceUiState>
) {
    val reconcileUseCase = interactors.reconcileLocationUseCase
    if (reconcileUseCase != null) {
        val result = reconcileUseCase.execute(
            ReconcileInput(
                consentGranted = consentGranted,
                imageBase64 = null,
                orientation = orientationProvider(),
                latestMotionProvider = {
                    MotionSample(
                        speedMps = null,
                        headingDegrees = orientationProvider().azimuthDegrees
                    )
                },
                onLocalGpsReady = { gpsAnchored ->
                    stateFlow.update { it.withLocationCentered(gpsAnchored) }
                }
            )
        )
        when (result) {
            is GuidanceResult.Success -> stateFlow.update { current ->
                current.withReconciledFix(result.value).copy(isOffline = !isOnlineProvider())
            }
            is GuidanceResult.Failure -> stateFlow.update { current ->
                current.copy(isCameraFrameVisible = false).withResolutionFailure(result.error)
            }
        }
    } else {
        when (val anchorResult = interactors.resolveLocationUseCase.acquireGpsAnchor(consentGranted)) {
            is GuidanceResult.Success -> stateFlow.update { current ->
                current.withLocationCentered(anchorResult.value)
            }
            is GuidanceResult.Failure -> stateFlow.update { current ->
                current.copy(isCameraFrameVisible = false).withResolutionFailure(anchorResult.error)
            }
        }
    }
}

private suspend fun executeCapturedPhotoFlow(
    encoded: EncodedSpatialImage,
    interactors: GuidanceInteractors,
    keys: Pair<String?, String?>,
    orientationProvider: () -> CompassHeading,
    stateFlow: MutableStateFlow<GuidanceUiState>
) {
    val reconcileUseCase = interactors.reconcileLocationUseCase
    if (reconcileUseCase != null) {
        val result = reconcileUseCase.execute(
            ReconcileInput(
                consentGranted = stateFlow.value.consentGranted,
                imageBase64 = encoded.base64Data,
                orientation = orientationProvider(),
                latestMotionProvider = {
                    MotionSample(
                        speedMps = null,
                        headingDegrees = orientationProvider().azimuthDegrees
                    )
                },
                onLocalGpsReady = { gpsAnchored ->
                    stateFlow.update { it.withLocationCentered(gpsAnchored) }
                }
            )
        )
        when (result) {
            is GuidanceResult.Success -> stateFlow.update { it.withReconciledFix(result.value) }
            is GuidanceResult.Failure -> stateFlow.update { it.withResolutionFailure(result.error) }
        }
    } else {
        val resolvedResult = interactors.resolveLocationUseCase.execute(
            image = encoded,
            consentGranted = stateFlow.value.consentGranted,
            geminiApiKey = keys.first,
            what3wordsApiKey = keys.second,
            onGpsAnchored = { gpsAnchored ->
                stateFlow.update { it.withLocationCentered(gpsAnchored) }
            }
        )
        when (resolvedResult) {
            is GuidanceResult.Success -> stateFlow.update {
                it.withLocationCentered(resolvedResult.value).copy(
                    isResolving = false,
                    capturedThumbnail = null,
                    errorDialogMessage = null,
                    quotaDialogUrl = null,
                    quotaReasonDetail = null
                )
            }
            is GuidanceResult.Failure -> stateFlow.update {
                it.withResolutionFailure(resolvedResult.error)
            }
        }
    }
}

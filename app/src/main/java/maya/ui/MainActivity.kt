package maya.ui

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.mayaguideme.service.camera.CameraCaptureService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import maya.BuildConfig
import maya.core.storage.TinkDataStorePreferencesStore
import maya.data.camera.CameraXSpatialCaptureGateway
import maya.data.location.AndroidCellularTelemetryProvider
import maya.data.location.AndroidCompassSensorProvider
import maya.data.location.AndroidNetworkConnectivityProvider
import maya.data.location.FusedLocationProvider
import maya.data.location.HttpWhat3WordsResolver
import maya.data.logging.LogcatGuidanceDiagnosticsLogger
import maya.data.reconcile.SpatialEdgeApiService
import maya.data.reconcile.SpatialEdgeEndpointConfig
import maya.data.reconcile.SpatialReconciliationRepositoryImpl
import maya.data.sendme.AndroidMayaSendMeShareGateway
import maya.data.sendme.CameraXFrontSnapshotGateway
import maya.data.sendme.OsmDroidMapSnapshotter
import maya.domain.cache.ColdStartCacheSweeper
import maya.domain.sendme.MayaSendMeChannel
import maya.domain.usecase.ReconcileLocationUseCase
import maya.domain.usecase.ReconcileRuntimeOptions
import maya.domain.usecase.ResolveGuidanceLocationUseCase
import maya.ui.guidance.GuidanceInteractors
import maya.ui.guidance.GuidanceScreen
import maya.ui.guidance.GuidanceScreenCallbacks
import maya.ui.guidance.GuidanceViewModel
import maya.ui.guidance.LocalOsmDroidMapSnapshotter
import maya.ui.guidance.MayaSendMeGateways
import maya.ui.guidance.dismissAboutSheet
import maya.ui.guidance.dismissQuotaDialog
import maya.ui.guidance.onForegroundSessionStarted
import maya.ui.guidance.onMayaSendMeClick
import maya.ui.guidance.onMayaSendMeContactPicked
import maya.ui.guidance.onMayaSendMeDismiss
import maya.ui.guidance.onMayaSendMeMessageChanged
import maya.ui.guidance.onMayaSendMeRecipientChanged
import maya.ui.guidance.onMayaSendMeSend
import maya.ui.guidance.onPermissionPromptStarted
import maya.ui.guidance.openAboutSheet
import maya.ui.guidance.rememberMayaSendMeContactPickerLauncher
import maya.ui.guidance.toggleExactCoordinates
import maya.ui.onboarding.ByokApiKeysDialog
import maya.ui.onboarding.OnboardingStep
import maya.ui.onboarding.OnboardingViewModel
import maya.ui.onboarding.TelemetryConsentDialog
import maya.ui.theme.MayaTheme

/**
 * Single-activity entry point for Maya Guide Me.
 *
 * Configures high-contrast dark status bar icons (`isAppearanceLightStatusBars = true`) over the
 * light OSMDroid map, executes cold-start temporary cache cleanup once per process, applies
 * [MayaTheme], enforces the calm sequential [OnboardingStep] state machine (`ConsentRequired ->
 * PermissionRequest -> Ready`) via [OnboardingViewModel], and wires hosted `maya-spatial-edge`
 * reconciliation alongside local sensor providers and zero-permission `MayaSendMe` sharing.
 */
class MainActivity : ComponentActivity() {

    private val preferencesStore: TinkDataStorePreferencesStore by lazy {
        TinkDataStorePreferencesStore(applicationContext)
    }

    private val cameraCaptureService: CameraCaptureService by lazy {
        CameraCaptureService(applicationContext)
    }

    private val mapSnapshotter: OsmDroidMapSnapshotter by lazy {
        OsmDroidMapSnapshotter()
    }

    private val frontCameraGateway: CameraXFrontSnapshotGateway by lazy {
        CameraXFrontSnapshotGateway(cameraCaptureService = cameraCaptureService)
    }

    private val shareGateway: AndroidMayaSendMeShareGateway by lazy {
        AndroidMayaSendMeShareGateway(appContext = applicationContext)
    }

    private val diagnosticsLogger: LogcatGuidanceDiagnosticsLogger by lazy {
        LogcatGuidanceDiagnosticsLogger()
    }

    private val onboardingViewModel: OnboardingViewModel by lazy {
        ViewModelProvider(
            this,
            object : ViewModelProvider.Factory {
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    if (modelClass.isAssignableFrom(OnboardingViewModel::class.java)) {
                        return modelClass.cast(OnboardingViewModel(preferencesStore))
                            ?: error("Failed to cast OnboardingViewModel")
                    }
                    throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
                }
            }
        )[OnboardingViewModel::class.java]
    }

    private val guidanceViewModel: GuidanceViewModel by lazy {
        ViewModelProvider(
            this,
            object : ViewModelProvider.Factory {
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    if (modelClass.isAssignableFrom(GuidanceViewModel::class.java)) {
                        val vm = buildGuidanceViewModel()
                        return modelClass.cast(vm) ?: error("Failed to cast GuidanceViewModel")
                    }
                    throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
                }
            }
        )[GuidanceViewModel::class.java]
    }

    private fun buildGuidanceViewModel(): GuidanceViewModel {
        val locationProvider = FusedLocationProvider(
            context = applicationContext,
            diagnosticsLogger = diagnosticsLogger
        )
        val cellularProvider = AndroidCellularTelemetryProvider(applicationContext)
        val networkProvider = AndroidNetworkConnectivityProvider(applicationContext)
        val reconcileRepository = SpatialReconciliationRepositoryImpl(
            apiService = SpatialEdgeApiService(),
            endpointConfigProvider = {
                SpatialEdgeEndpointConfig(
                    baseUrl = BuildConfig.MAYA_EDGE_BASE_URL,
                    consentGranted = preferencesStore.consentGrantedFlow.first(),
                    installId = preferencesStore.getOrCreateInstallId(),
                    geminiApiKey = preferencesStore.geminiApiKeyFlow.first(),
                    what3wordsApiKey = preferencesStore.what3wordsApiKeyFlow.first()
                )
            },
            ioDispatcher = Dispatchers.IO,
            warmUpBaseUrlProvider = { BuildConfig.MAYA_EDGE_BASE_URL }
        )
        val what3WordsResolver = HttpWhat3WordsResolver(diagnosticsLogger = diagnosticsLogger)
        val resolveUseCase = ResolveGuidanceLocationUseCase(
            locationProvider = locationProvider,
            cellularProvider = cellularProvider,
            edgeClient = maya.domain.edge.LocalGpsAnchoredEdgeClient(),
            diagnosticsLogger = diagnosticsLogger
        )
        val reconcileUseCase = ReconcileLocationUseCase(
            repository = reconcileRepository,
            locationProvider = locationProvider,
            cellularProvider = cellularProvider,
            networkProvider = networkProvider,
            options = ReconcileRuntimeOptions(
                what3WordsResolver = what3WordsResolver,
                diagnosticsLogger = diagnosticsLogger
            )
        )
        return GuidanceViewModel(
            preferencesStore = preferencesStore,
            cameraCaptureGateway = CameraXSpatialCaptureGateway(cameraCaptureService),
            interactors = GuidanceInteractors(
                resolveLocationUseCase = resolveUseCase,
                reconcileLocationUseCase = reconcileUseCase,
                sendMeGateways = MayaSendMeGateways(
                    mapSnapshotGateway = mapSnapshotter,
                    frontCameraGateway = frontCameraGateway,
                    shareGateway = shareGateway
                )
            ),
            compassSensorProvider = AndroidCompassSensorProvider(applicationContext),
            networkConnectivityProvider = networkProvider
        )
    }

    private var wasBackgrounded: Boolean = false

    override fun onStart() {
        super.onStart()
        if (wasBackgrounded) {
            wasBackgrounded = false
            guidanceViewModel.onForegroundSessionStarted()
        }
    }

    override fun onStop() {
        wasBackgrounded = true
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        )
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = true
        ColdStartCacheSweeper(applicationContext.cacheDir).sweepColdStartCache()
        frontCameraGateway.attachLifecycleOwner(this)
        shareGateway.attachActivity(this)

        setContent {
            CompositionLocalProvider(LocalOsmDroidMapSnapshotter provides mapSnapshotter) {
                MayaTheme {
                    MayaAppRoot(
                        activity = this@MainActivity,
                        onboardingViewModel = onboardingViewModel,
                        guidanceViewModel = guidanceViewModel,
                        cameraCaptureService = cameraCaptureService
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        frontCameraGateway.detachLifecycleOwner(this)
        shareGateway.detachActivity(this)
        super.onDestroy()
    }
}

/**
 * Root Compose coordinator rendering strictly one onboarding step at a time:
 * 1. [OnboardingStep.Loading]: neutral progress indicator.
 * 2. [OnboardingStep.ConsentRequired]: mandatory [TelemetryConsentDialog] only (zero permission or BYOK prompts).
 * 3. [OnboardingStep.PermissionRequest] / [OnboardingStep.Ready]: [ConsentedGuidanceHost] with zero
 *    duplicate or stacked dialogs behind system runtime permission prompts.
 */
@Composable
private fun MayaAppRoot(
    activity: ComponentActivity,
    onboardingViewModel: OnboardingViewModel,
    guidanceViewModel: GuidanceViewModel,
    cameraCaptureService: CameraCaptureService
) {
    val onboardingState by onboardingViewModel.uiState.collectAsState()

    LaunchedEffect(onboardingState.shouldExitApp) {
        if (onboardingState.shouldExitApp) {
            activity.finishAndRemoveTask()
        }
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        when (onboardingState.step) {
            OnboardingStep.Loading -> OnboardingLoadingScreen()
            OnboardingStep.ConsentRequired -> {
                if (onboardingState.showConsentDialog) {
                    TelemetryConsentDialog(
                        onAgree = onboardingViewModel::acceptConsent,
                        onDecline = onboardingViewModel::declineConsent
                    )
                }
            }
            OnboardingStep.PermissionRequest,
            OnboardingStep.Ready -> {
                ConsentedGuidanceHost(
                    activity = activity,
                    onboardingViewModel = onboardingViewModel,
                    guidanceViewModel = guidanceViewModel,
                    cameraCaptureService = cameraCaptureService
                )
                SettingsByokModalHost(
                    onboardingState = onboardingState,
                    onboardingViewModel = onboardingViewModel,
                    guidanceViewModel = guidanceViewModel
                )
            }
        }

        onboardingState.storageError?.let { errorMessage ->
            StorageErrorDialog(
                message = errorMessage,
                onDismiss = onboardingViewModel::dismissStorageError
            )
        }
    }
}

@Composable
private fun SettingsByokModalHost(
    onboardingState: maya.ui.onboarding.OnboardingUiState,
    onboardingViewModel: OnboardingViewModel,
    guidanceViewModel: GuidanceViewModel
) {
    if (!onboardingState.showByokSetup || onboardingState.step != OnboardingStep.Ready) return
    ByokApiKeysDialog(
        hasSavedGeminiKey = onboardingState.hasSavedGeminiKey,
        hasSavedWhat3wordsKey = onboardingState.hasSavedWhat3wordsKey,
        onApplyEdits = { geminiIntent, w3wIntent ->
            onboardingViewModel.applyByokEdits(
                geminiIntent = geminiIntent,
                what3wordsIntent = w3wIntent
            )
            guidanceViewModel.onByokSettingsClosed()
        },
        onSkip = {
            onboardingViewModel.skipByokSetup()
            guidanceViewModel.onByokSettingsClosed()
        }
    )
}

@Composable
private fun OnboardingLoadingScreen() {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        CircularProgressIndicator(
            color = MaterialTheme.colorScheme.primary,
            trackColor = MaterialTheme.colorScheme.secondary
        )
    }
}

@Composable
private fun StorageErrorDialog(
    message: String,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Storage Error") },
        text = { Text(message) },
        confirmButton = {
            Button(onClick = onDismiss) {
                Text("OK")
            }
        }
    )
}

/**
 * Post-consent host coordinating calm sequential Android runtime permission requests
 * (`CAMERA` + `ACCESS_FINE_LOCATION` + `ACCESS_COARSE_LOCATION`) without flashing premature
 * permission-denied banners while the system dialog is active.
 */
@Composable
private fun ConsentedGuidanceHost(
    activity: ComponentActivity,
    onboardingViewModel: OnboardingViewModel,
    guidanceViewModel: GuidanceViewModel,
    cameraCaptureService: CameraCaptureService
) {
    val onboardingState by onboardingViewModel.uiState.collectAsState()
    val guidanceState by guidanceViewModel.uiState.collectAsState()
    var hasPromptedOnLaunch by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        reportPermissionResult(activity, results, guidanceViewModel)
        onboardingViewModel.onRuntimePermissionsResolved()
    }

    SyncGuidancePermissionsEffect(
        activity = activity,
        config = PermissionSyncConfig(
            onboardingStep = onboardingState.step,
            isByokDialogOpen = onboardingState.showByokSetup,
            hasPromptedOnLaunch = hasPromptedOnLaunch,
            isPromptInFlight = guidanceState.isPermissionPromptInFlight,
            isPermanentlyDenied = guidanceState.isPermissionPermanentlyDenied
        ),
        actions = PermissionSyncActions(
            onMarkPrompted = { hasPromptedOnLaunch = true },
            onLaunchRequest = { cameraGranted, locationGranted ->
                guidanceViewModel.onPermissionPromptStarted(cameraGranted, locationGranted)
                permissionLauncher.launch(REQUIRED_PERMISSIONS)
            },
            onPermissionsAlreadyResolved = onboardingViewModel::onRuntimePermissionsResolved
        ),
        guidanceViewModel = guidanceViewModel
    )

    val contactPickerLauncher = rememberMayaSendMeContactPickerLauncher(
        context = activity,
        onContactPicked = guidanceViewModel::onMayaSendMeContactPicked
    )

    val callbacks = buildGuidanceCallbacks(
        guidanceState = guidanceState,
        guidanceViewModel = guidanceViewModel,
        onOpenByokSettings = onboardingViewModel::openByokSettings,
        onRequestPermissions = { permissionLauncher.launch(REQUIRED_PERMISSIONS) },
        onPickMayaSendMeContact = contactPickerLauncher
    )

    GuidanceScreen(
        uiState = guidanceState,
        cameraCaptureService = cameraCaptureService,
        callbacks = callbacks
    )
}

@Composable
private fun buildGuidanceCallbacks(
    guidanceState: maya.ui.guidance.GuidanceUiState,
    guidanceViewModel: GuidanceViewModel,
    onOpenByokSettings: () -> Unit,
    onRequestPermissions: () -> Unit,
    onPickMayaSendMeContact: (MayaSendMeChannel) -> Unit
): GuidanceScreenCallbacks = remember(
    guidanceViewModel,
    onOpenByokSettings,
    onRequestPermissions,
    onPickMayaSendMeContact,
    guidanceState
) {
    GuidanceScreenCallbacks(
        onFindMeClick = {
            if (!guidanceState.hasLocationPermission) {
                guidanceViewModel.onPermissionPromptStarted(guidanceState.hasCameraPermission, false)
                onRequestPermissions()
            } else {
                guidanceViewModel.onFindMeClick()
            }
        },
        onOpenCameraClick = {
            if (!guidanceState.hasRequiredPermissions) {
                guidanceViewModel.onPermissionPromptStarted(
                    hasCameraPermission = guidanceState.hasCameraPermission,
                    hasLocationPermission = guidanceState.hasLocationPermission
                )
                onRequestPermissions()
            } else {
                guidanceViewModel.openCameraFrame()
            }
        },
        onTakePicture = guidanceViewModel::onTakePicture,
        onDismissCamera = guidanceViewModel::dismissCameraFrame,
        onCameraBindError = guidanceViewModel::onCameraBindFailed,
        onDismissError = guidanceViewModel::dismissErrorDialog,
        onDismissQuota = guidanceViewModel::dismissQuotaDialog,
        onOpenByokSettings = onOpenByokSettings,
        onDismissQuotaWarning = guidanceViewModel::onQuotaWarningDismissed,
        onQuotaWarningOpenSettings = {
            guidanceViewModel.onQuotaWarningOpenSettings()
            onOpenByokSettings()
        },
        onToggleExactCoordinates = guidanceViewModel::toggleExactCoordinates,
        onOpenAboutSheet = guidanceViewModel::openAboutSheet,
        onDismissAboutSheet = guidanceViewModel::dismissAboutSheet,
        onMayaSendMeSmsClick = { guidanceViewModel.onMayaSendMeClick(MayaSendMeChannel.SMS) },
        onMayaSendMeEmailClick = { guidanceViewModel.onMayaSendMeClick(MayaSendMeChannel.EMAIL) },
        onMayaSendMeRecipientChanged = guidanceViewModel::onMayaSendMeRecipientChanged,
        onMayaSendMePickContact = onPickMayaSendMeContact,
        onMayaSendMeMessageChanged = guidanceViewModel::onMayaSendMeMessageChanged,
        onMayaSendMeSend = guidanceViewModel::onMayaSendMeSend,
        onMayaSendMeDismiss = guidanceViewModel::onMayaSendMeDismiss
    )
}

private data class PermissionSyncConfig(
    val onboardingStep: OnboardingStep,
    val isByokDialogOpen: Boolean,
    val hasPromptedOnLaunch: Boolean,
    val isPromptInFlight: Boolean,
    val isPermanentlyDenied: Boolean
)

private data class PermissionSyncActions(
    val onMarkPrompted: () -> Unit,
    val onLaunchRequest: (Boolean, Boolean) -> Unit,
    val onPermissionsAlreadyResolved: () -> Unit
)

@Composable
private fun SyncGuidancePermissionsEffect(
    activity: ComponentActivity,
    config: PermissionSyncConfig,
    actions: PermissionSyncActions,
    guidanceViewModel: GuidanceViewModel
) {
    val lifecycleOwner = LocalLifecycleOwner.current

    LaunchedEffect(config.onboardingStep, config.isByokDialogOpen) {
        if (config.isByokDialogOpen) return@LaunchedEffect
        val cameraGranted = isPermissionGranted(activity, Manifest.permission.CAMERA)
        val locationGranted = hasAnyLocationPermission(activity)
        if (cameraGranted && locationGranted) {
            guidanceViewModel.onPermissionsUpdated(
                hasCameraPermission = true,
                hasLocationPermission = true,
                isPermanentlyDenied = false
            )
            actions.onPermissionsAlreadyResolved()
        } else if (!config.hasPromptedOnLaunch) {
            actions.onMarkPrompted()
            actions.onLaunchRequest(cameraGranted, locationGranted)
        }
    }

    DisposableEffect(lifecycleOwner, config.isByokDialogOpen, config.isPromptInFlight) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && !config.isByokDialogOpen && !config.isPromptInFlight) {
                val cameraGranted = isPermissionGranted(activity, Manifest.permission.CAMERA)
                val locationGranted = hasAnyLocationPermission(activity)
                val allGranted = cameraGranted && locationGranted
                if (allGranted || config.hasPromptedOnLaunch) {
                    guidanceViewModel.onPermissionsUpdated(
                        hasCameraPermission = cameraGranted,
                        hasLocationPermission = locationGranted,
                        isPermanentlyDenied = config.isPermanentlyDenied && !allGranted
                    )
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
}

private fun reportPermissionResult(
    activity: ComponentActivity,
    results: Map<String, Boolean>,
    guidanceViewModel: GuidanceViewModel
) {
    val cameraGranted = results[Manifest.permission.CAMERA] == true ||
        isPermissionGranted(activity, Manifest.permission.CAMERA)
    val locationGranted = results[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
        results[Manifest.permission.ACCESS_COARSE_LOCATION] == true ||
        hasAnyLocationPermission(activity)
    val cameraPermDenied = !cameraGranted &&
        !ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.CAMERA)
    val locationPermDenied = !locationGranted &&
        !ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.ACCESS_FINE_LOCATION) &&
        !ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.ACCESS_COARSE_LOCATION)
    guidanceViewModel.onPermissionsUpdated(cameraGranted, locationGranted, cameraPermDenied || locationPermDenied)
}

private fun hasAnyLocationPermission(activity: ComponentActivity): Boolean =
    isPermissionGranted(activity, Manifest.permission.ACCESS_FINE_LOCATION) ||
        isPermissionGranted(activity, Manifest.permission.ACCESS_COARSE_LOCATION)

private fun isPermissionGranted(activity: ComponentActivity, permission: String): Boolean =
    ContextCompat.checkSelfPermission(activity, permission) == PackageManager.PERMISSION_GRANTED

private val REQUIRED_PERMISSIONS = arrayOf(
    Manifest.permission.CAMERA,
    Manifest.permission.ACCESS_FINE_LOCATION,
    Manifest.permission.ACCESS_COARSE_LOCATION
)

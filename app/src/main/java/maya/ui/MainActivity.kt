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
import maya.domain.cache.ColdStartCacheSweeper
import maya.domain.usecase.ReconcileLocationUseCase
import maya.domain.usecase.ReconcileRuntimeOptions
import maya.domain.usecase.ResolveGuidanceLocationUseCase
import maya.ui.guidance.GuidanceInteractors
import maya.ui.guidance.GuidanceScreen
import maya.ui.guidance.GuidanceScreenCallbacks
import maya.ui.guidance.GuidanceViewModel
import maya.ui.guidance.dismissAboutSheet
import maya.ui.guidance.dismissQuotaDialog
import maya.ui.guidance.openAboutSheet
import maya.ui.onboarding.ByokApiKeysDialog
import maya.ui.onboarding.ByokFormValues
import maya.ui.onboarding.OnboardingViewModel
import maya.ui.onboarding.TelemetryConsentDialog
import maya.ui.theme.MayaTheme

/**
 * Single-activity entry point for Maya Guide Me.
 *
 * Configures high-contrast dark status bar icons (`isAppearanceLightStatusBars = true`) over the
 * light OSMDroid map, executes cold-start temporary cache cleanup once per process, applies
 * [MayaTheme], enforces the hard `consentGranted` gate via [OnboardingViewModel], and wires
 * hosted `maya-spatial-edge` reconciliation alongside local sensor providers.
 */
class MainActivity : ComponentActivity() {

    private val preferencesStore: TinkDataStorePreferencesStore by lazy {
        TinkDataStorePreferencesStore(applicationContext)
    }

    private val cameraCaptureService: CameraCaptureService by lazy {
        CameraCaptureService(applicationContext)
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
            ioDispatcher = Dispatchers.IO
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
                reconcileLocationUseCase = reconcileUseCase
            ),
            compassSensorProvider = AndroidCompassSensorProvider(applicationContext),
            networkConnectivityProvider = networkProvider
        )
    }

    /**
     * Enables edge-to-edge with dark status bar icons (`isAppearanceLightStatusBars = true`),
     * sweeps leftover ephemeral capture artifacts on cold start, and mounts the Compose UI root.
     *
     * Hardware/UI-verified on Pixel 8 Pro.
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        )
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = true
        ColdStartCacheSweeper(applicationContext.cacheDir).sweepColdStartCache()

        setContent {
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

/**
 * Root Compose coordinator enforcing the mandatory consent gate before mounting [GuidanceScreen]
 * or requesting runtime Camera/Location permissions.
 *
 * Hardware/UI-verified on Pixel 8 Pro.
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
        when {
            onboardingState.isLoading -> OnboardingLoadingScreen()
            onboardingState.consentGranted -> {
                ConsentedGuidanceHost(
                    activity = activity,
                    guidanceViewModel = guidanceViewModel,
                    cameraCaptureService = cameraCaptureService,
                    isByokDialogOpen = onboardingState.showByokSetup,
                    onOpenByokSettings = onboardingViewModel::openByokSettings
                )
                if (onboardingState.showByokSetup) {
                    ByokApiKeysDialog(
                        initialValues = ByokFormValues(
                            geminiApiKey = onboardingState.geminiApiKey,
                            what3wordsApiKey = onboardingState.what3wordsApiKey
                        ),
                        onSave = { values ->
                            onboardingViewModel.saveByokKeys(
                                geminiApiKey = values.geminiApiKey,
                                what3wordsApiKey = values.what3wordsApiKey
                            )
                            guidanceViewModel.onByokSettingsClosed()
                        },
                        onSkip = {
                            onboardingViewModel.skipByokSetup()
                            guidanceViewModel.onByokSettingsClosed()
                        }
                    )
                }
            }
        }

        if (onboardingState.showConsentDialog) {
            TelemetryConsentDialog(
                onAgree = onboardingViewModel::acceptConsent,
                onDecline = onboardingViewModel::declineConsent
            )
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
 * Post-consent host coordinating Android 12+ runtime permission synchronization
 * (`CAMERA` + `ACCESS_FINE_LOCATION` + `ACCESS_COARSE_LOCATION`) and forwarding user intents
 * to [GuidanceViewModel].
 *
 * Hardware/UI-verified on Pixel 8 Pro.
 */
@Composable
private fun ConsentedGuidanceHost(
    activity: ComponentActivity,
    guidanceViewModel: GuidanceViewModel,
    cameraCaptureService: CameraCaptureService,
    isByokDialogOpen: Boolean,
    onOpenByokSettings: () -> Unit
) {
    val guidanceState by guidanceViewModel.uiState.collectAsState()
    var hasPromptedOnLaunch by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        reportPermissionResult(activity, results, guidanceViewModel)
    }

    SyncGuidancePermissionsEffect(
        activity = activity,
        config = PermissionSyncConfig(
            isByokDialogOpen = isByokDialogOpen,
            hasPromptedOnLaunch = hasPromptedOnLaunch,
            isPermanentlyDenied = guidanceState.isPermissionPermanentlyDenied
        ),
        onMarkPrompted = { hasPromptedOnLaunch = true },
        onLaunchRequest = { permissionLauncher.launch(REQUIRED_PERMISSIONS) },
        guidanceViewModel = guidanceViewModel
    )

    val callbacks = remember(guidanceViewModel, onOpenByokSettings, permissionLauncher, guidanceState) {
        GuidanceScreenCallbacks(
            onFindMeClick = {
                guidanceViewModel.onFindMeClick()
                if (!guidanceState.hasLocationPermission) {
                    permissionLauncher.launch(REQUIRED_PERMISSIONS)
                }
            },
            onOpenCameraClick = {
                guidanceViewModel.openCameraFrame()
                if (!guidanceState.hasRequiredPermissions) {
                    permissionLauncher.launch(REQUIRED_PERMISSIONS)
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
            onOpenAboutSheet = guidanceViewModel::openAboutSheet,
            onDismissAboutSheet = guidanceViewModel::dismissAboutSheet
        )
    }

    GuidanceScreen(
        uiState = guidanceState,
        cameraCaptureService = cameraCaptureService,
        callbacks = callbacks
    )
}

private data class PermissionSyncConfig(
    val isByokDialogOpen: Boolean,
    val hasPromptedOnLaunch: Boolean,
    val isPermanentlyDenied: Boolean
)

@Composable
private fun SyncGuidancePermissionsEffect(
    activity: ComponentActivity,
    config: PermissionSyncConfig,
    onMarkPrompted: () -> Unit,
    onLaunchRequest: () -> Unit,
    guidanceViewModel: GuidanceViewModel
) {
    val lifecycleOwner = LocalLifecycleOwner.current

    LaunchedEffect(config.isByokDialogOpen) {
        if (config.isByokDialogOpen) return@LaunchedEffect
        val cameraGranted = isPermissionGranted(activity, Manifest.permission.CAMERA)
        val locationGranted = hasAnyLocationPermission(activity)
        guidanceViewModel.onPermissionsUpdated(cameraGranted, locationGranted, isPermanentlyDenied = false)
        if (!(cameraGranted && locationGranted) && !config.hasPromptedOnLaunch) {
            onMarkPrompted()
            onLaunchRequest()
        }
    }

    DisposableEffect(lifecycleOwner, config.isByokDialogOpen) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && !config.isByokDialogOpen) {
                val cameraGranted = isPermissionGranted(activity, Manifest.permission.CAMERA)
                val locationGranted = hasAnyLocationPermission(activity)
                guidanceViewModel.onPermissionsUpdated(
                    hasCameraPermission = cameraGranted,
                    hasLocationPermission = locationGranted,
                    isPermanentlyDenied = config.isPermanentlyDenied && !(cameraGranted && locationGranted)
                )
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

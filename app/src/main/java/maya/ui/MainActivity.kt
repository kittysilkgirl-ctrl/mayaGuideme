package maya.ui

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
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
import maya.data.emergency.EmergencyServicesRepositoryImpl
import maya.data.emergency.EncryptedEmergencyPoiCacheStore
import maya.data.emergency.OsrmEmergencyRouteRepository
import maya.data.emergency.OverpassEmergencyServicesDataSource
import maya.data.emergency.WebEmergencyPlaceDetailsEnricher
import maya.data.location.AndroidCellularTelemetryProvider
import maya.data.location.AndroidCompassSensorProvider
import maya.data.location.AndroidNetworkConnectivityProvider
import maya.data.location.AndroidNetworkTransitionObserver
import maya.data.location.FusedLocationProvider
import maya.data.location.HttpWhat3WordsResolver
import maya.data.logging.LogcatGuidanceDiagnosticsLogger
import maya.data.notes.EncryptedMediaLocalDataSource
import maya.data.notes.EncryptedNotesLocalDataSource
import maya.data.notes.MediaRepositoryImpl
import maya.data.notes.NotesRepositoryImpl
import maya.data.notes.TinkNotesCryptoProvider
import maya.data.reconcile.SpatialEdgeApiService
import maya.data.reconcile.SpatialEdgeEndpointConfig
import maya.data.reconcile.SpatialReconciliationRepositoryImpl
import maya.data.share.AndroidContactPickerParser
import maya.data.share.AndroidShareIntentDispatcher
import maya.data.share.AndroidShareSnapshotCapturer
import maya.domain.cache.ColdStartCacheSweeper
import maya.domain.emergency.EmergencyServicePlace
import maya.domain.notes.NoteGeoRef
import maya.domain.share.BuildLocationSharePayloadUseCase
import maya.domain.share.CaptureHighPassShareBundleUseCase
import maya.domain.share.ShareChannel
import maya.domain.usecase.DeleteNoteUseCase
import maya.domain.usecase.GetNotesUseCase
import maya.domain.usecase.LoadNearbyEmergencyServicesUseCase
import maya.domain.usecase.ReconcileLocationUseCase
import maya.domain.usecase.ReconcileRuntimeOptions
import maya.domain.usecase.ResolveEmergencyPoiDetailsUseCase
import maya.domain.usecase.ResolveGuidanceLocationUseCase
import maya.domain.usecase.SaveNoteUseCase
import maya.ui.emergency.EmergencyServicesAssistDeps
import maya.ui.emergency.EmergencyServicesViewModel
import maya.ui.guidance.EmergencyPoiDetailDialog
import maya.ui.guidance.GuidanceInteractors
import maya.ui.guidance.GuidanceScreen
import maya.ui.guidance.GuidanceScreenCallbacks
import maya.ui.guidance.GuidanceViewModel
import maya.ui.guidance.HudShareDependencies
import maya.ui.guidance.LocalShareSnapshotCapturer
import maya.ui.guidance.dismissAboutSheet
import maya.ui.guidance.dismissQuotaDialog
import maya.ui.guidance.onForegroundSessionStarted
import maya.ui.guidance.onHudShareClick
import maya.ui.guidance.onHudShareConfirmSend
import maya.ui.guidance.onHudShareContactPicked
import maya.ui.guidance.onHudShareContactPickerCancelled
import maya.ui.guidance.onHudShareDismiss
import maya.ui.guidance.onHudShareRecipientChanged
import maya.ui.guidance.onHudShareRepickContact
import maya.ui.guidance.onPermissionPromptStarted
import maya.ui.guidance.openAboutSheet
import maya.ui.guidance.toggleExactCoordinates
import maya.ui.notes.NotesInteractors
import maya.ui.notes.NotesScreen
import maya.ui.notes.NotesScreenCallbacks
import maya.ui.notes.NotesViewModel
import maya.ui.onboarding.ByokApiKeysDialog
import maya.ui.onboarding.OnboardingStep
import maya.ui.onboarding.OnboardingViewModel
import maya.ui.onboarding.TelemetryConsentDialog
import maya.ui.theme.MayaTheme

/**
 * Single-activity entry point for Maya Guide Me.
 *
 * Configures high-contrast dark status bar icons (`isAppearanceLightStatusBars = true`) over the
 * light OSMDroid map, sweeps `cacheDir/share_temp/` strictly on cold start (`DEC-009` / Spec
 * `DEC-005` — never inside `ActivityResult` callbacks), applies [MayaTheme], enforces the calm
 * sequential [OnboardingStep] state machine (`ConsentRequired -> PermissionRequest -> Ready`) via
 * [OnboardingViewModel], and wires hosted `maya-spatial-edge` reconciliation alongside zero-permission
 * SMS, MMS, and Email HUD sharing.
 */
class MainActivity : ComponentActivity() {

    private val preferencesStore: TinkDataStorePreferencesStore by lazy {
        TinkDataStorePreferencesStore(applicationContext)
    }

    private val cameraCaptureService: CameraCaptureService by lazy {
        CameraCaptureService(applicationContext)
    }

    private val shareSnapshotCapturer: AndroidShareSnapshotCapturer by lazy {
        AndroidShareSnapshotCapturer(
            appContext = applicationContext,
            cameraCaptureService = cameraCaptureService
        )
    }

    private val shareIntentDispatcher: AndroidShareIntentDispatcher by lazy {
        AndroidShareIntentDispatcher(appContext = applicationContext)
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

    private val notesViewModel: NotesViewModel by lazy {
        ViewModelProvider(
            this,
            object : ViewModelProvider.Factory {
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    if (modelClass.isAssignableFrom(NotesViewModel::class.java)) {
                        val vm = buildNotesViewModel()
                        return modelClass.cast(vm) ?: error("Failed to cast NotesViewModel")
                    }
                    throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
                }
            }
        )[NotesViewModel::class.java]
    }

    private val emergencyServicesViewModel: EmergencyServicesViewModel by lazy {
        ViewModelProvider(
            this,
            object : ViewModelProvider.Factory {
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    if (modelClass.isAssignableFrom(EmergencyServicesViewModel::class.java)) {
                        val vm = buildEmergencyServicesViewModel()
                        return modelClass.cast(vm)
                            ?: error("Failed to cast EmergencyServicesViewModel")
                    }
                    throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
                }
            }
        )[EmergencyServicesViewModel::class.java]
    }

    private fun buildEmergencyServicesViewModel(): EmergencyServicesViewModel {
        val networkProvider = AndroidNetworkConnectivityProvider(applicationContext)
        val detailsEnricher = WebEmergencyPlaceDetailsEnricher(
            networkConnectivityProvider = networkProvider,
            diagnosticsLogger = diagnosticsLogger
        )
        return EmergencyServicesViewModel(
            loadNearbyUseCase = LoadNearbyEmergencyServicesUseCase(
                repository = EmergencyServicesRepositoryImpl(
                    remoteDataSource = OverpassEmergencyServicesDataSource(
                        diagnosticsLogger = diagnosticsLogger
                    ),
                    cacheStore = EncryptedEmergencyPoiCacheStore(applicationContext)
                )
            ),
            deps = EmergencyServicesAssistDeps(
                locationProvider = FusedLocationProvider(
                    context = applicationContext,
                    diagnosticsLogger = diagnosticsLogger
                ),
                networkTransitionObserver = AndroidNetworkTransitionObserver(
                    context = applicationContext
                ),
                placeDetailsEnricher = detailsEnricher,
                resolvePoiDetailsUseCase = ResolveEmergencyPoiDetailsUseCase(
                    secondaryLookupPort = detailsEnricher
                ),
                routeRepository = OsrmEmergencyRouteRepository(
                    networkConnectivityProvider = networkProvider,
                    diagnosticsLogger = diagnosticsLogger
                )
            )
        )
    }

    private fun buildNotesViewModel(): NotesViewModel {
        val cryptoProvider = TinkNotesCryptoProvider(applicationContext)
        val notesRepo = NotesRepositoryImpl(
            localDataSource = EncryptedNotesLocalDataSource(
                context = applicationContext,
                aeadCipher = cryptoProvider.aeadCipher
            )
        )
        val mediaRepo = MediaRepositoryImpl(
            localDataSource = EncryptedMediaLocalDataSource(
                context = applicationContext,
                streamingCipher = cryptoProvider.streamingCipher
            )
        )
        return NotesViewModel(
            consentGrantedFlow = preferencesStore.consentGrantedFlow,
            interactors = NotesInteractors(
                getNotesUseCase = GetNotesUseCase(notesRepo),
                saveNoteUseCase = SaveNoteUseCase(notesRepo),
                deleteNoteUseCase = DeleteNoteUseCase(notesRepo, mediaRepo),
                mediaRepository = mediaRepo
            )
        )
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
        val hudShareDeps = HudShareDependencies(
            buildPayloadUseCase = BuildLocationSharePayloadUseCase(locationProvider = locationProvider),
            captureBundleUseCase = CaptureHighPassShareBundleUseCase(snapshotCapturer = shareSnapshotCapturer),
            intentDispatcher = shareIntentDispatcher
        )
        return GuidanceViewModel(
            preferencesStore = preferencesStore,
            cameraCaptureGateway = CameraXSpatialCaptureGateway(cameraCaptureService),
            interactors = GuidanceInteractors(
                resolveLocationUseCase = resolveUseCase,
                reconcileLocationUseCase = reconcileUseCase,
                hudShare = hudShareDeps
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
        shareSnapshotCapturer.attachHost(activity = this, lifecycleOwner = this)
        shareIntentDispatcher.attachActivity(this)

        setContent {
            CompositionLocalProvider(LocalShareSnapshotCapturer provides shareSnapshotCapturer) {
                MayaTheme {
                    MayaAppRoot(
                        activity = this@MainActivity,
                        viewModels = MainActivityViewModels(
                            onboarding = onboardingViewModel,
                            guidance = guidanceViewModel,
                            notes = notesViewModel,
                            emergency = emergencyServicesViewModel
                        ),
                        cameraCaptureService = cameraCaptureService
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        shareSnapshotCapturer.detachHost(activity = this, lifecycleOwner = this)
        shareIntentDispatcher.detachActivity(this)
        super.onDestroy()
    }
}

private data class MainActivityViewModels(
    val onboarding: OnboardingViewModel,
    val guidance: GuidanceViewModel,
    val notes: NotesViewModel,
    val emergency: EmergencyServicesViewModel
)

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
    viewModels: MainActivityViewModels,
    cameraCaptureService: CameraCaptureService
) {
    val onboardingState by viewModels.onboarding.uiState.collectAsState()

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
                        onAgree = viewModels.onboarding::acceptConsent,
                        onDecline = viewModels.onboarding::declineConsent
                    )
                }
            }
            OnboardingStep.PermissionRequest,
            OnboardingStep.Ready -> {
                ConsentedGuidanceHost(
                    activity = activity,
                    viewModels = viewModels,
                    cameraCaptureService = cameraCaptureService
                )
                SettingsByokModalHost(
                    onboardingState = onboardingState,
                    onboardingViewModel = viewModels.onboarding,
                    guidanceViewModel = viewModels.guidance
                )
            }
        }

        onboardingState.storageError?.let { errorMessage ->
            StorageErrorDialog(
                message = errorMessage,
                onDismiss = viewModels.onboarding::dismissStorageError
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
 * (`CAMERA` + `ACCESS_FINE_LOCATION` + `ACCESS_COARSE_LOCATION`) and zero-permission Contact
 * Picker handoffs for top-right SMS, MMS, and Email sharing.
 */
@Composable
private fun ConsentedGuidanceHost(
    activity: ComponentActivity,
    viewModels: MainActivityViewModels,
    cameraCaptureService: CameraCaptureService
) {
    val onboardingState by viewModels.onboarding.uiState.collectAsState()
    val guidanceState by viewModels.guidance.uiState.collectAsState()
    val emergencyState by viewModels.emergency.uiState.collectAsState()
    var hasPromptedOnLaunch by remember { mutableStateOf(false) }
    var isNotesModalVisible by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        reportPermissionResult(activity, results, viewModels.guidance)
        viewModels.onboarding.onRuntimePermissionsResolved()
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
            onLaunchRequest = { cam, loc ->
                viewModels.guidance.onPermissionPromptStarted(cam, loc)
                permissionLauncher.launch(REQUIRED_PERMISSIONS)
            },
            onPermissionsAlreadyResolved = viewModels.onboarding::onRuntimePermissionsResolved
        ),
        guidanceViewModel = viewModels.guidance
    )
    HudContactPickerHost.ObserveContactPickerEffect(
        activity,
        guidanceState.pendingContactPickChannel,
        guidanceState.contactPickerRequestNonce,
        viewModels.guidance
    )
    LocalNotesModalHost.SyncSpatialContext(guidanceState = guidanceState, notesViewModel = viewModels.notes)

    val openers = GuidanceOverlayOpeners.create(
        consentGranted = guidanceState.consentGranted,
        resolvedLocation = guidanceState.resolvedLocation,
        emergencyViewModel = viewModels.emergency,
        onOpenNotes = { isNotesModalVisible = true }
    )
    val callbacks = buildGuidanceCallbacks(
        guidanceState,
        viewModels.guidance,
        viewModels.onboarding::openByokSettings,
        { permissionLauncher.launch(REQUIRED_PERMISSIONS) },
        openers
    )
    GuidanceScreen(guidanceState, cameraCaptureService, callbacks, emergencyState = emergencyState)
    LocalNotesModalHost.RenderAuxiliaryModals(isNotesModalVisible && guidanceState.consentGranted, viewModels) {
        isNotesModalVisible = false
    }
}

private object LocalNotesModalHost {
    @Composable
    fun SyncSpatialContext(
        guidanceState: maya.ui.guidance.GuidanceUiState,
        notesViewModel: NotesViewModel
    ) {
        val stamp = remember(
            guidanceState.matchedLandmarkName,
            guidanceState.visibleStreetAddress,
            guidanceState.secondaryLocationReadout
        ) {
            listOfNotNull(
                guidanceState.matchedLandmarkName ?: guidanceState.visibleStreetAddress,
                guidanceState.secondaryLocationReadout
            ).distinct().joinToString(" · ").takeIf { it.isNotBlank() }
        }
        val geoRef = remember(
            guidanceState.resolvedLocation?.latitude,
            guidanceState.resolvedLocation?.longitude
        ) {
            guidanceState.resolvedLocation?.let {
                NoteGeoRef.fromOrNull(it.latitude, it.longitude)
            }
        }
        LaunchedEffect(stamp, geoRef) {
            notesViewModel.onSpatialContextUpdated(stamp, geoRef)
        }
    }

    @Composable
    fun RenderAuxiliaryModals(
        isNotesVisible: Boolean,
        viewModels: MainActivityViewModels,
        onDismissNotes: () -> Unit
    ) {
        val emergencyState by viewModels.emergency.uiState.collectAsState()
        val guidanceState by viewModels.guidance.uiState.collectAsState()
        EmergencyPoiDetailDialog(
            detailState = emergencyState.selectedPlaceDetail,
            onDismiss = viewModels.emergency::onClearSelectedPlace,
            onShowRoute = { place ->
                val loc = guidanceState.resolvedLocation
                viewModels.emergency.onShowRouteToPlace(place, loc?.latitude, loc?.longitude)
            },
            onDialerUnavailable = viewModels.emergency::onDialerUnavailable
        )
        if (!isNotesVisible) return
        val notesState by viewModels.notes.uiState.collectAsState()
        val callbacks = remember(viewModels.notes, onDismissNotes) {
            NotesScreenCallbacks(
                onClose = onDismissNotes,
                onDraftTextChanged = viewModels.notes::onDraftTextChanged,
                onToggleSpatialStamp = viewModels.notes::onToggleIncludeSpatialStamp,
                onToggleGroupByLocation = viewModels.notes::onToggleGroupByLocation,
                onAttachImageBytes = viewModels.notes::onAttachImageBytes,
                onRemovePendingAttachment = viewModels.notes::onRemovePendingAttachment,
                onSaveNote = viewModels.notes::onSaveNote,
                onDeleteNote = viewModels.notes::onDeleteNote,
                onLoadMedia = viewModels.notes::onLoadMedia
            )
        }
        Dialog(
            onDismissRequest = onDismissNotes,
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            NotesScreen(uiState = notesState, callbacks = callbacks)
        }
    }
}

private object HudContactPickerHost {
    @Composable
    fun ObserveContactPickerEffect(
        activity: ComponentActivity,
        pendingChannel: ShareChannel?,
        requestNonce: Long,
        guidanceViewModel: GuidanceViewModel
    ) {
        val currentChannel by rememberUpdatedState(pendingChannel)
        val launcher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.StartActivityForResult()
        ) { result ->
            val channel = currentChannel
            val dataUri = result.data?.data
            if (result.resultCode == Activity.RESULT_OK && channel != null && dataUri != null) {
                // One-shot immediate query inside ActivityResult callback — NEVER cache Session URI.
                val picked = AndroidContactPickerParser.parsePickedContact(activity, channel, dataUri)
                guidanceViewModel.onHudShareContactPicked(picked?.first, picked?.second.orEmpty())
            } else {
                guidanceViewModel.onHudShareContactPickerCancelled()
            }
        }

        LaunchedEffect(requestNonce, pendingChannel) {
            val channel = pendingChannel ?: return@LaunchedEffect
            try {
                launcher.launch(AndroidContactPickerParser.createPickerIntent(activity, channel))
            } catch (_: ActivityNotFoundException) {
                // Device lacks a Contacts app: open confirmation dialog directly for manual entry.
                guidanceViewModel.onHudShareContactPicked(displayName = null, destination = "")
            }
        }
    }
}

private data class GuidanceOverlayOpeners(
    val onOpenNotes: () -> Unit,
    val onOpenEmergency: () -> Unit,
    val onRetryEmergency: () -> Unit,
    val onEmergencyPlaceTapped: (EmergencyServicePlace) -> Unit,
    val onClearEmergencyRoute: () -> Unit
) {
    companion object {
        fun create(
            consentGranted: Boolean,
            resolvedLocation: maya.domain.model.ResolvedLocation?,
            emergencyViewModel: EmergencyServicesViewModel,
            onOpenNotes: () -> Unit
        ): GuidanceOverlayOpeners = GuidanceOverlayOpeners(
            onOpenNotes = { if (consentGranted) onOpenNotes() },
            onOpenEmergency = {
                if (consentGranted) {
                    emergencyViewModel.onToggleOverlay(resolvedLocation?.latitude, resolvedLocation?.longitude)
                }
            },
            onRetryEmergency = {
                if (consentGranted) {
                    emergencyViewModel.onRetry(resolvedLocation?.latitude, resolvedLocation?.longitude)
                }
            },
            onEmergencyPlaceTapped = emergencyViewModel::onSelectPlace,
            onClearEmergencyRoute = emergencyViewModel::onClearRoute
        )
    }
}

@Composable
private fun buildGuidanceCallbacks(
    guidanceState: maya.ui.guidance.GuidanceUiState,
    guidanceViewModel: GuidanceViewModel,
    onOpenByokSettings: () -> Unit,
    onRequestPermissions: () -> Unit,
    openers: GuidanceOverlayOpeners
): GuidanceScreenCallbacks = remember(
    guidanceViewModel,
    onOpenByokSettings,
    onRequestPermissions,
    openers,
    guidanceState
) {
    GuidanceScreenCallbacks(
        onFindMeClick = {
            openers.onClearEmergencyRoute()
            if (!guidanceState.hasLocationPermission) {
                guidanceViewModel.onPermissionPromptStarted(guidanceState.hasCameraPermission, false)
                onRequestPermissions()
            } else {
                guidanceViewModel.onFindMeClick()
            }
        },
        onOpenCameraClick = {
            openers.onClearEmergencyRoute()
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
        onHudShareClick = guidanceViewModel::onHudShareClick,
        onHudShareRecipientChanged = guidanceViewModel::onHudShareRecipientChanged,
        onHudShareRepickContact = guidanceViewModel::onHudShareRepickContact,
        onHudShareConfirmSend = guidanceViewModel::onHudShareConfirmSend,
        onHudShareDismiss = guidanceViewModel::onHudShareDismiss,
        onOpenNotesClick = openers.onOpenNotes,
        onOpenEmergencyClick = openers.onOpenEmergency,
        onRetryEmergencyClick = openers.onRetryEmergency,
        onEmergencyPlaceTapped = openers.onEmergencyPlaceTapped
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

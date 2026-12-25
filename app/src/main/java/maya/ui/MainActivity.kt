package maya.ui

import android.app.Activity
import android.content.ActivityNotFoundException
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
import androidx.core.view.WindowCompat
import androidx.lifecycle.ViewModelProvider
import com.mayaguideme.service.camera.CameraCapturePort
import maya.data.share.AndroidContactPickerParser
import maya.domain.emergency.EmergencyServicePlace
import maya.domain.notes.NoteGeoRef
import maya.domain.share.ShareChannel
import maya.ui.emergency.EmergencyRouteModeOptions
import maya.ui.emergency.EmergencyServicesViewModel
import maya.ui.guidance.EmergencyPoiDetailDialog
import maya.ui.guidance.GuidanceScreen
import maya.ui.guidance.GuidanceScreenCallbacks
import maya.ui.guidance.GuidanceViewModel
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

    private val container: MayaAppContainer by lazy {
        MayaAppContainer(applicationContext)
    }

    private val onboardingViewModel: OnboardingViewModel by lazy {
        ViewModelProvider(
            this,
            singleViewModelFactory { container.buildOnboardingViewModel() }
        )[OnboardingViewModel::class.java]
    }

    private val guidanceViewModel: GuidanceViewModel by lazy {
        ViewModelProvider(
            this,
            singleViewModelFactory { container.buildGuidanceViewModel() }
        )[GuidanceViewModel::class.java]
    }

    private val notesViewModel: NotesViewModel by lazy {
        ViewModelProvider(
            this,
            singleViewModelFactory { container.buildNotesViewModel() }
        )[NotesViewModel::class.java]
    }

    private val emergencyServicesViewModel: EmergencyServicesViewModel by lazy {
        ViewModelProvider(
            this,
            singleViewModelFactory { container.buildEmergencyServicesViewModel() }
        )[EmergencyServicesViewModel::class.java]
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
        container.tempCacheSweeper.sweepColdStartCache()
        container.shareSnapshotCapturer.attachHost(activity = this, lifecycleOwner = this)
        container.shareIntentDispatcher.attachActivity(this)

        setContent {
            CompositionLocalProvider(
                LocalShareSnapshotCapturer provides container.shareSnapshotCapturer
            ) {
                MayaTheme {
                    MayaAppRoot(
                        activity = this@MainActivity,
                        viewModels = MainActivityViewModels(
                            onboarding = onboardingViewModel,
                            guidance = guidanceViewModel,
                            notes = notesViewModel,
                            emergency = emergencyServicesViewModel
                        ),
                        cameraCaptureService = container.cameraCapturePort
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        container.shareSnapshotCapturer.detachHost(activity = this, lifecycleOwner = this)
        container.shareIntentDispatcher.detachActivity(this)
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
    cameraCaptureService: CameraCapturePort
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
    cameraCaptureService: CameraCapturePort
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
    LocalNotesModalHost.SyncSpatialContext(guidanceState, viewModels.notes, viewModels.emergency)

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
        notesViewModel: NotesViewModel,
        emergencyViewModel: EmergencyServicesViewModel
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
        LaunchedEffect(guidanceState.consentGranted, geoRef) {
            if (guidanceState.consentGranted && geoRef != null) {
                emergencyViewModel.preCacheForLocation(geoRef.latitude, geoRef.longitude)
            }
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
            onDialerUnavailable = viewModels.emergency::onDialerUnavailable,
            routeModeOptions = EmergencyRouteModeOptions(
                selectedTravelMode = emergencyState.selectedTravelMode,
                onSelectTravelMode = viewModels.emergency::onSelectTravelMode
            )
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

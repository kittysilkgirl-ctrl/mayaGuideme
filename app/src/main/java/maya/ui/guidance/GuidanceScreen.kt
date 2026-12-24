package maya.ui.guidance

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.EditNote
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.LocalHospital
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.mayaguideme.service.camera.CameraCaptureService
import maya.domain.emergency.EmergencyServicePlace
import maya.domain.share.ShareChannel
import maya.domain.spatial.MapSafeAreaOffsetCalculator
import maya.ui.emergency.EmergencyServicesUiState

private val THUMBNAIL_SIZE = 100.dp
private val INLINE_SPINNER_SIZE = 14.dp
private val INLINE_SPINNER_STROKE = 2.dp
private const val TOP_WAYPOINT_SUMMARY_LIMIT = 3

/**
 * Verifiable main-screen grounding reassurance copy (`rc2-gold-review-hardening` Scenario 5).
 */
object GuidanceScreenCopy {
    const val CALM_GROUNDING_BOUNDARY =
        "Take your time · Orientation aid, not for emergency use"

    internal fun formatMetricsLine(
        accuracyMeters: Int?,
        confidencePercent: Int?
    ): String? = when {
        accuracyMeters != null && confidencePercent != null ->
            "Accuracy: ±$accuracyMeters m · Confidence: $confidencePercent%"
        accuracyMeters != null -> "Accuracy: ±$accuracyMeters m"
        confidencePercent != null -> "Confidence: $confidencePercent%"
        else -> null
    }
}

/**
 * Semantic Compose UI test tags for [GuidanceTopOverlay] bounds and non-overlap verification.
 */
object GuidanceTopOverlayTags {
    const val HEADER_ROW = "guidance_top_header_row"
    const val METHODOLOGY_STRIP = "guidance_methodology_strip"
    const val HUD_SHARE_ROW = "guidance_hud_share_row"
    const val HUD_SHARE_SMS_BUTTON = "hud_share_sms_button"
    const val HUD_SHARE_MMS_BUTTON = "hud_share_mms_button"
    const val HUD_SHARE_EMAIL_BUTTON = "hud_share_email_button"
    const val CAPTURED_THUMBNAIL = "captured_grayscale_thumbnail"
    const val LOCATION_READOUT_CARD = "guidance_location_readout_card"
    const val OPEN_NOTES_BUTTON = "guidance_open_notes_button"
    const val OPEN_EMERGENCY_BUTTON = "guidance_open_emergency_button"
    const val EMERGENCY_RETRY_BANNER = "guidance_emergency_retry_banner"
}

/**
 * Action bundle for [GuidanceTopOverlay] keeping composable parameter arity compact.
 */
data class GuidanceTopOverlayActions(
    val onShareSms: () -> Unit = {},
    val onShareMms: () -> Unit = {},
    val onShareEmail: () -> Unit = {},
    val onToggleExactCoordinates: () -> Unit = {},
    val onOpenAboutSheet: () -> Unit = {},
    val onOpenByokSettings: () -> Unit = {}
)

/**
 * Callback bundle keeping [GuidanceScreen] parameter count clean and strictly stateless.
 */
data class GuidanceScreenCallbacks(
    val onFindMeClick: () -> Unit,
    val onOpenCameraClick: () -> Unit = {},
    val onTakePicture: () -> Unit,
    val onDismissCamera: () -> Unit,
    val onCameraBindError: () -> Unit,
    val onDismissError: () -> Unit,
    val onDismissQuota: () -> Unit,
    val onOpenByokSettings: () -> Unit,
    val onDismissQuotaWarning: () -> Unit = {},
    val onQuotaWarningOpenSettings: () -> Unit = {},
    val onToggleExactCoordinates: () -> Unit = {},
    val onOpenAboutSheet: () -> Unit = {},
    val onDismissAboutSheet: () -> Unit = {},
    val onHudShareClick: (ShareChannel) -> Unit = {},
    val onHudShareRecipientChanged: (String) -> Unit = {},
    val onHudShareRepickContact: () -> Unit = {},
    val onHudShareConfirmSend: () -> Unit = {},
    val onHudShareDismiss: () -> Unit = {},
    val onOpenNotesClick: () -> Unit = {},
    val onOpenEmergencyClick: () -> Unit = {},
    val onRetryEmergencyClick: () -> Unit = {},
    val onEmergencyPlaceTapped: (EmergencyServicePlace) -> Unit = {}
)

/**
 * Stateless spatial guidance screen for Maya Guide Me rendering strictly from [GuidanceUiState].
 *
 * Hosts the neutral OSMDroid `6.1.20` map with Canvas `'X'` marker (`#E91E63`) and deduplicated
 * waypoint pins (`#F48FB1`), `3mm` methodology status strip, top-right `?` and `⚙` controls with
 * a dedicated right-aligned second row of consent-gated `48.dp` **SMS**, **MMS**, and **Email**
 * HUD share buttons (`DEC-009` / Spec `DEC-005`), reconciled spatial grounding card, honest Local
 * GPS fallback status, live CameraX capture frame, `100.dp x 100.dp` grayscale thumbnail, compass
 * heading pill, and permanently mounted bottom CTAs.
 */
@Composable
fun GuidanceScreen(
    uiState: GuidanceUiState,
    cameraCaptureService: CameraCaptureService,
    callbacks: GuidanceScreenCallbacks,
    modifier: Modifier = Modifier,
    emergencyState: EmergencyServicesUiState = EmergencyServicesUiState()
) {
    val topActions = remember(callbacks) { GuidanceTopOverlaySupport.topActions(callbacks) }
    val bottomActions = remember(callbacks) {
        GuidanceBottomOverlayActions(
            onFindMeClick = callbacks.onFindMeClick,
            onOpenCameraClick = callbacks.onOpenCameraClick,
            onOpenNotesClick = callbacks.onOpenNotesClick,
            onOpenEmergencyClick = callbacks.onOpenEmergencyClick,
            onRetryEmergencyClick = callbacks.onRetryEmergencyClick
        )
    }
    var screenHeightPx by remember { mutableFloatStateOf(0f) }
    var rootTopInRoot by remember { mutableFloatStateOf(0f) }
    var topOverlayBottomPx by remember { mutableFloatStateOf(0f) }
    var bottomOverlayTopPx by remember { mutableFloatStateOf(0f) }
    val safeArea = remember(topOverlayBottomPx, bottomOverlayTopPx, screenHeightPx) {
        GuidanceTopOverlaySupport.buildSafeArea(topOverlayBottomPx, bottomOverlayTopPx, screenHeightPx)
    }

    Box(
        modifier = modifier.fillMaxSize().onGloballyPositioned { coords ->
            screenHeightPx = coords.size.height.toFloat()
            rootTopInRoot = coords.positionInRoot().y
        }
    ) {
        OsmDroidMapHost(
            uiState = uiState,
            modifier = Modifier.fillMaxSize(),
            safeArea = safeArea,
            emergencyOverlay = EmergencyMapOverlayState(
                places = emergencyState.visiblePlaces,
                activeRoute = emergencyState.activeRoute,
                mapFitTrigger = emergencyState.mapFitTrigger,
                routeFitTrigger = emergencyState.routeFitTrigger,
                onPlaceTapped = callbacks.onEmergencyPlaceTapped
            )
        )
        GuidanceTopOverlay(
            uiState = uiState,
            actions = topActions,
            modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth().safeDrawingPadding().padding(16.dp)
                .onGloballyPositioned { coords ->
                    topOverlayBottomPx = (coords.boundsInRoot().bottom - rootTopInRoot).coerceAtLeast(0f)
                }
        )
        GuidanceBottomOverlay(
            uiState = uiState,
            emergencyState = emergencyState,
            actions = bottomActions,
            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().safeDrawingPadding().padding(16.dp)
                .onGloballyPositioned { coords ->
                    bottomOverlayTopPx = (coords.boundsInRoot().top - rootTopInRoot).coerceAtLeast(0f)
                }
        )
        GuidanceModalOverlays(uiState = uiState, cameraCaptureService = cameraCaptureService, callbacks = callbacks)
    }
}

@Composable
private fun GuidanceModalOverlays(
    uiState: GuidanceUiState,
    cameraCaptureService: CameraCaptureService,
    callbacks: GuidanceScreenCallbacks
) {
    if (uiState.isCameraFrameVisible && uiState.hasRequiredPermissions) {
        LiveCameraCaptureOverlay(
            cameraCaptureService = cameraCaptureService,
            onTakePicture = callbacks.onTakePicture,
            onDismiss = callbacks.onDismissCamera,
            onCameraBindError = callbacks.onCameraBindError
        )
    }

    uiState.shareRecipientDialog?.let { dialogState ->
        ShareRecipientConfirmDialog(
            state = dialogState,
            isShareInFlight = uiState.isShareInFlight,
            callbacks = ShareRecipientDialogCallbacks(
                onDestinationChanged = callbacks.onHudShareRecipientChanged,
                onRepickContact = callbacks.onHudShareRepickContact,
                onConfirmSend = callbacks.onHudShareConfirmSend,
                onDismiss = callbacks.onHudShareDismiss
            )
        )
    }

    if (uiState.isAboutSheetVisible) {
        MayaAboutBottomSheet(onDismiss = callbacks.onDismissAboutSheet)
    }

    uiState.errorDialogMessage?.let { message ->
        GuidanceErrorDialog(
            message = message,
            onDismiss = callbacks.onDismissError
        )
    }

    uiState.activeQuotaWarningDialog?.let { warningDialog ->
        QuotaWarningDialog(
            dialog = warningDialog,
            onOpenSettings = callbacks.onQuotaWarningOpenSettings,
            onDismiss = callbacks.onDismissQuotaWarning
        )
    }

    uiState.quotaDialogUrl?.let { url ->
        QuotaExceededDialog(
            keySetupUrl = url,
            reasonDetail = uiState.quotaReasonDetail,
            onOpenByokSettings = callbacks.onOpenByokSettings,
            onDismiss = callbacks.onDismissQuota
        )
    }
}

/**
 * Top overlay hosting:
 * 1. Top header row (`3mm` methodology strip on the left + `?` Help and `⚙` Settings on the right).
 * 2. Dedicated right-aligned `48.dp` **SMS**, **MMS**, and **Email** HUD share row directly beneath
 *    `?` and `⚙` when `consentGranted == true` so buttons never collide with `MethodologyStatusStrip`
 *    on `360.dp` screens.
 * 3. Persistent `100.dp x 100.dp` grayscale capture thumbnail right-aligned below the share row.
 * 4. Full-width spatial grounding readout card and calm inline status badges below.
 */
@Composable
internal fun GuidanceTopOverlay(
    uiState: GuidanceUiState,
    modifier: Modifier = Modifier,
    actions: GuidanceTopOverlayActions = GuidanceTopOverlayActions()
) {
    val waypointSummary = remember(uiState.isHostedReconciled, uiState.comparableWaypoints) {
        GuidanceTopOverlaySupport.buildWaypointSummary(uiState)
    }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        GuidanceTopHeaderRow(
            tiles = uiState.methodologyTiles,
            isSettingsEnabled = uiState.isFindMeEnabled,
            actions = actions
        )

        if (uiState.consentGranted) {
            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.TopEnd) {
                HudShareActionRow(
                    consentGranted = uiState.consentGranted,
                    isShareEnabled = uiState.isHudShareEnabled,
                    actions = actions
                )
            }
        }

        uiState.capturedThumbnail?.let { thumbnail ->
            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.TopEnd) {
                CapturedGrayscaleThumbnailCard(thumbnail = thumbnail)
            }
        }

        if (uiState.resolvedLocation != null) {
            LocationReadoutCard(
                uiState = uiState,
                waypointSummary = waypointSummary,
                onToggleExactCoordinates = actions.onToggleExactCoordinates,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(GuidanceTopOverlayTags.LOCATION_READOUT_CARD)
            )
        }

        GuidanceTopOverlaySupport.RenderStatusBadges(uiState)
    }
}

private object GuidanceTopOverlaySupport {
    fun topActions(callbacks: GuidanceScreenCallbacks): GuidanceTopOverlayActions =
        GuidanceTopOverlayActions(
            onShareSms = { callbacks.onHudShareClick(ShareChannel.SMS) },
            onShareMms = { callbacks.onHudShareClick(ShareChannel.MMS) },
            onShareEmail = { callbacks.onHudShareClick(ShareChannel.EMAIL) },
            onToggleExactCoordinates = callbacks.onToggleExactCoordinates,
            onOpenAboutSheet = callbacks.onOpenAboutSheet,
            onOpenByokSettings = callbacks.onOpenByokSettings
        )

    fun buildSafeArea(
        topOverlayBottomPx: Float,
        bottomOverlayTopPx: Float,
        screenHeightPx: Float
    ): MapViewportSafeArea = MapViewportSafeArea(
        offsetYPx = MapSafeAreaOffsetCalculator.calculateOffsetYPx(
            topOverlayBottomPx = topOverlayBottomPx,
            bottomOverlayTopPx = bottomOverlayTopPx,
            screenHeightPx = screenHeightPx
        ),
        topOverlayBottomPx = topOverlayBottomPx,
        bottomOverlayTopPx = bottomOverlayTopPx
    )

    @Composable
    fun BottomActionButtonsRow(
        uiState: GuidanceUiState,
        isEmergencyActive: Boolean,
        actions: GuidanceBottomOverlayActions
    ) {
        val emsContainer = if (isEmergencyActive) {
            MaterialTheme.colorScheme.error
        } else {
            MaterialTheme.colorScheme.errorContainer
        }
        val emsContent = if (isEmergencyActive) {
            MaterialTheme.colorScheme.onError
        } else {
            MaterialTheme.colorScheme.onErrorContainer
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Button(onClick = actions.onFindMeClick, enabled = uiState.isFindMeEnabled) {
                Icon(Icons.Default.MyLocation, contentDescription = null, modifier = Modifier.padding(end = 8.dp))
                Text("Find Me")
            }
            FilledTonalButton(onClick = actions.onOpenCameraClick, enabled = uiState.isFindMeEnabled) {
                Icon(Icons.Default.PhotoCamera, contentDescription = null, modifier = Modifier.padding(end = 6.dp))
                Text("Camera")
            }
            if (uiState.consentGranted) {
                FilledTonalIconButton(
                    onClick = actions.onOpenNotesClick,
                    modifier = Modifier.testTag(GuidanceTopOverlayTags.OPEN_NOTES_BUTTON)
                ) {
                    Icon(Icons.Default.EditNote, contentDescription = "Encrypted local notes")
                }
                FilledTonalIconButton(
                    onClick = actions.onOpenEmergencyClick,
                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                        containerColor = emsContainer,
                        contentColor = emsContent
                    ),
                    modifier = Modifier.testTag(GuidanceTopOverlayTags.OPEN_EMERGENCY_BUTTON)
                ) {
                    Icon(Icons.Default.LocalHospital, contentDescription = "Show nearest Police & A&E on map")
                }
            }
        }
    }

    fun buildWaypointSummary(uiState: GuidanceUiState): String? {
        if (!uiState.isHostedReconciled) return null
        return uiState.comparableWaypoints
            .take(TOP_WAYPOINT_SUMMARY_LIMIT)
            .takeIf { it.isNotEmpty() }
            ?.joinToString(" · ") { "${it.name} (${it.distanceMeters.toInt()}m)" }
    }

    @Composable
    fun RenderStatusBadges(uiState: GuidanceUiState) {
        val shareBadgeText = uiState.shareStatusNotice
            ?: "Preparing location share…".takeIf { uiState.isShareInFlight }
        val isLoadingFix = uiState.isReconciling || uiState.isResolving

        shareBadgeText?.let { notice ->
            StatusBadgeCard(
                text = notice,
                isError = false,
                showSpinner = uiState.isShareInFlight
            )
        }
        uiState.reconciliationStatusText?.let { statusText ->
            StatusBadgeCard(
                text = statusText,
                isError = false,
                showSpinner = isLoadingFix
            )
        }
        if (uiState.isOffline) {
            StatusBadgeCard(
                text = "Offline mode — Local GPS fallback & cached map tiles",
                isError = false
            )
        }
    }

    @Composable
    fun RenderEmergencyBadge(
        emergencyState: EmergencyServicesUiState,
        onRetryEmergencyClick: () -> Unit
    ) {
        val notice = emergencyState.errorMessage ?: emergencyState.statusMessage ?: return
        val retryAction = if (emergencyState.canRetry && !emergencyState.isLoading) {
            onRetryEmergencyClick
        } else {
            null
        }
        val displayText = if (retryAction != null) "$notice Tap to retry." else notice
        StatusBadgeCard(
            text = displayText,
            isError = emergencyState.errorMessage != null,
            modifier = if (retryAction != null) {
                Modifier.testTag(GuidanceTopOverlayTags.EMERGENCY_RETRY_BANNER)
            } else {
                Modifier
            },
            showSpinner = emergencyState.isLoading || emergencyState.isLoadingRoute,
            onClick = retryAction
        )
    }

    @Composable
    fun StatusBadgeContent(
        text: String,
        isError: Boolean,
        showSpinner: Boolean
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (showSpinner) {
                CircularProgressIndicator(
                    modifier = Modifier.size(INLINE_SPINNER_SIZE),
                    strokeWidth = INLINE_SPINNER_STROKE,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color = if (isError) {
                    MaterialTheme.colorScheme.onError
                } else {
                    MaterialTheme.colorScheme.onSurface
                }
            )
        }
    }
}

@Composable
private fun GuidanceTopHeaderRow(
    tiles: List<MethodologyTileState>,
    isSettingsEnabled: Boolean,
    actions: GuidanceTopOverlayActions
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(GuidanceTopOverlayTags.HEADER_ROW),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .weight(1f, fill = false)
                .padding(end = 6.dp)
                .testTag(GuidanceTopOverlayTags.METHODOLOGY_STRIP)
        ) {
            MethodologyStatusStrip(tiles = tiles)
        }
        GuidanceUtilityActionButtons(
            isSettingsEnabled = isSettingsEnabled,
            onOpenAboutSheet = actions.onOpenAboutSheet,
            onOpenByokSettings = actions.onOpenByokSettings
        )
    }
}

/**
 * Renders the spatial grounding readout card with default-visible location text (`DEC-007`/`DEC-008`)
 * and manual `"Hide exact location text"` / `"Show exact location text"` toggle.
 */
@Composable
private fun LocationReadoutCard(
    uiState: GuidanceUiState,
    waypointSummary: String?,
    onToggleExactCoordinates: () -> Unit,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 4.dp)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            LocationReadoutTextRows(uiState = uiState, waypointSummary = waypointSummary)
            if (uiState.canToggleExactCoordinates) {
                TextButton(
                    onClick = onToggleExactCoordinates,
                    contentPadding = PaddingValues(horizontal = 0.dp, vertical = 0.dp)
                ) {
                    Text(
                        text = uiState.exactCoordinatesToggleLabel,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }
    }
}

@Composable
private fun LocationReadoutTextRows(
    uiState: GuidanceUiState,
    waypointSummary: String?
) {
    val landmark = uiState.matchedLandmarkName
    val street = uiState.visibleStreetAddress
        ?.takeUnless { landmark != null && it.equals(landmark, ignoreCase = true) }
    val metricsLine = GuidanceScreenCopy.formatMetricsLine(
        accuracyMeters = uiState.accuracyRadiusMeters,
        confidencePercent = uiState.confidencePercent
    )
    val secondary = uiState.secondaryLocationReadout
    val extraCoords = uiState.visibleExactCoordinates?.takeUnless { it == secondary }

    landmark?.let {
        Text(
            text = it,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
    street?.let {
        Text(text = it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
    }
    metricsLine?.let {
        Text(text = it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.secondary)
    }
    uiState.groundingSentence?.let {
        Text(text = it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
    }
    secondary?.let {
        Text(text = it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.secondary)
    }
    extraCoords?.let {
        Text(text = it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
    }
    waypointSummary?.let {
        Text(text = it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
    }
}

/**
 * Renders the `100.dp x 100.dp` square high-resolution grayscale thumbnail at top-right.
 */
@Composable
private fun CapturedGrayscaleThumbnailCard(
    thumbnail: GrayscaleThumbnail
) {
    val bitmap = remember(thumbnail) {
        Bitmap.createBitmap(
            thumbnail.argbPixels,
            thumbnail.widthPx,
            thumbnail.heightPx,
            Bitmap.Config.ARGB_8888
        )
    }

    Card(
        modifier = Modifier
            .size(THUMBNAIL_SIZE)
            .testTag(GuidanceTopOverlayTags.CAPTURED_THUMBNAIL),
        elevation = CardDefaults.cardElevation(defaultElevation = 8.dp)
    ) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = "Captured landmark grayscale thumbnail",
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize()
        )
    }
}

private data class GuidanceBottomOverlayActions(
    val onFindMeClick: () -> Unit,
    val onOpenCameraClick: () -> Unit,
    val onOpenNotesClick: () -> Unit,
    val onOpenEmergencyClick: () -> Unit,
    val onRetryEmergencyClick: () -> Unit = {}
)

/**
 * Bottom overlay hosting compass heading chip, calm non-emergency reassurance, post-decline
 * permission feedback, and permanently mounted `'Find Me'`, `'Camera'`, Notes, and Emergency CTAs.
 */
@Composable
private fun GuidanceBottomOverlay(
    uiState: GuidanceUiState,
    emergencyState: EmergencyServicesUiState,
    actions: GuidanceBottomOverlayActions,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (!uiState.isPermissionPromptInFlight) {
            uiState.permissionMessage?.let { message ->
                val fullText = if (uiState.isPermissionPermanentlyDenied) {
                    "$message — enable Camera and Location in system App Settings."
                } else {
                    message
                }
                StatusBadgeCard(text = fullText, isError = true)
            }
        }

        GuidanceTopOverlaySupport.RenderEmergencyBadge(
            emergencyState = emergencyState,
            onRetryEmergencyClick = actions.onRetryEmergencyClick
        )

        val compassText = when {
            uiState.compassHeadingLabel != null -> "Heading: ${uiState.compassHeadingLabel}"
            uiState.isCompassUnavailable -> "Compass sensor unavailable"
            else -> null
        }
        compassText?.let { label -> CompassHeadingPill(label = label) }

        StatusBadgeCard(
            text = GuidanceScreenCopy.CALM_GROUNDING_BOUNDARY,
            isError = false
        )

        GuidanceTopOverlaySupport.BottomActionButtonsRow(
            uiState = uiState,
            isEmergencyActive = emergencyState.isOverlayActive ||
                emergencyState.isOverlayVisible ||
                emergencyState.activeRoute != null,
            actions = actions
        )
    }
}

@Composable
private fun CompassHeadingPill(label: String) {
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 4.dp
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Default.Explore,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

/**
 * Compact status/error badge card displayed over the map, optionally rendering an inline
 * `14.dp` [CircularProgressIndicator] during background reconciliation or acting as a manual
 * tap-to-retry surface without blocking map touch.
 */
@Composable
private fun StatusBadgeCard(
    text: String,
    isError: Boolean,
    modifier: Modifier = Modifier,
    showSpinner: Boolean = false,
    onClick: (() -> Unit)? = null
) {
    val colors = CardDefaults.cardColors(
        containerColor = if (isError) {
            MaterialTheme.colorScheme.error
        } else {
            MaterialTheme.colorScheme.surface
        }
    )
    val elevation = CardDefaults.cardElevation(defaultElevation = 4.dp)
    if (onClick != null) {
        Card(onClick = onClick, modifier = modifier, colors = colors, elevation = elevation) {
            GuidanceTopOverlaySupport.StatusBadgeContent(text = text, isError = isError, showSpinner = showSpinner)
        }
    } else {
        Card(modifier = modifier, colors = colors, elevation = elevation) {
            GuidanceTopOverlaySupport.StatusBadgeContent(text = text, isError = isError, showSpinner = showSpinner)
        }
    }
}

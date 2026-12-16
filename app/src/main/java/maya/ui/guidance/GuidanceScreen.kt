package maya.ui.guidance

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import com.mayaguideme.service.camera.CameraCaptureService

private val THUMBNAIL_SIZE = 100.dp
private val TOP_ACTION_BUTTON_SIZE = 48.dp
private val INLINE_SPINNER_SIZE = 14.dp
private val INLINE_SPINNER_STROKE = 2.dp
private const val TOP_WAYPOINT_SUMMARY_LIMIT = 3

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
    val onOpenAboutSheet: () -> Unit = {},
    val onDismissAboutSheet: () -> Unit = {}
)

/**
 * Stateless spatial guidance screen for Maya Guide Me rendering strictly from [GuidanceUiState].
 *
 * Hosts the neutral OSMDroid `6.1.20` map with Canvas `'X'` marker (`#E91E63`) and deduplicated
 * waypoint pins (`#F48FB1`), `3mm` methodology status strip, inline reconciliation spinner,
 * live CameraX capture frame, `100.dp x 100.dp` grayscale thumbnail, compass heading pill,
 * permanently mounted bottom CTAs, and pure-black About modal sheet.
 *
 * Hardware/UI-verified on Pixel 8 Pro.
 */
@Composable
fun GuidanceScreen(
    uiState: GuidanceUiState,
    cameraCaptureService: CameraCaptureService,
    callbacks: GuidanceScreenCallbacks,
    modifier: Modifier = Modifier
) {
    Box(modifier = modifier.fillMaxSize()) {
        OsmDroidMapHost(
            uiState = uiState,
            modifier = Modifier.fillMaxSize()
        )

        GuidanceTopOverlay(
            uiState = uiState,
            onOpenAboutSheet = callbacks.onOpenAboutSheet,
            onOpenByokSettings = callbacks.onOpenByokSettings,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .safeDrawingPadding()
                .padding(16.dp)
        )

        GuidanceBottomOverlay(
            uiState = uiState,
            onFindMeClick = callbacks.onFindMeClick,
            onOpenCameraClick = callbacks.onOpenCameraClick,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .safeDrawingPadding()
                .padding(16.dp)
        )

        GuidanceModalOverlays(
            uiState = uiState,
            cameraCaptureService = cameraCaptureService,
            callbacks = callbacks
        )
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
 * Top overlay hosting the `3mm` methodology strip, hidden-when-empty location readouts,
 * inline spatial reconciliation status spinner, offline indicator, Help (`?`) + Settings actions,
 * and the `100.dp x 100.dp` grayscale capture thumbnail.
 *
 * Hardware/UI-verified on Pixel 8 Pro.
 */
@Composable
private fun GuidanceTopOverlay(
    uiState: GuidanceUiState,
    onOpenAboutSheet: () -> Unit,
    onOpenByokSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    val waypointSummary = remember(uiState.comparableWaypoints) {
        uiState.comparableWaypoints
            .take(TOP_WAYPOINT_SUMMARY_LIMIT)
            .takeIf { it.isNotEmpty() }
            ?.joinToString(" · ") { "${it.name} (${it.distanceMeters.toInt()}m)" }
    }
    val isLoadingFix = uiState.isReconciling || uiState.isResolving

    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            MethodologyStatusStrip(tiles = uiState.methodologyTiles)

            if (uiState.visibleStreetAddress != null || uiState.secondaryLocationReadout != null) {
                LocationReadoutCard(
                    streetAddress = uiState.visibleStreetAddress,
                    secondaryReadout = uiState.secondaryLocationReadout,
                    waypointSummary = waypointSummary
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
                    text = "Offline mode — using local GPS & cached map tiles",
                    isError = false
                )
            }
        }

        GuidanceTopRightActions(
            isFindMeEnabled = uiState.isFindMeEnabled,
            capturedThumbnail = uiState.capturedThumbnail,
            onOpenAboutSheet = onOpenAboutSheet,
            onOpenByokSettings = onOpenByokSettings
        )
    }
}

@Composable
private fun GuidanceTopRightActions(
    isFindMeEnabled: Boolean,
    capturedThumbnail: GrayscaleThumbnail?,
    onOpenAboutSheet: () -> Unit,
    onOpenByokSettings: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FilledTonalIconButton(
                onClick = onOpenAboutSheet,
                modifier = Modifier.size(TOP_ACTION_BUTTON_SIZE)
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.HelpOutline,
                    contentDescription = "About Maya Guide Me"
                )
            }
            FilledTonalIconButton(
                onClick = onOpenByokSettings,
                enabled = isFindMeEnabled,
                modifier = Modifier.size(TOP_ACTION_BUTTON_SIZE)
            ) {
                Icon(
                    imageVector = Icons.Default.Settings,
                    contentDescription = "API Key Settings"
                )
            }
        }
        capturedThumbnail?.let { thumbnail ->
            CapturedGrayscaleThumbnailCard(thumbnail = thumbnail)
        }
    }
}

/**
 * Renders resolved street address (only when non-empty), secondary coordinate/what3words readout,
 * and optional nearby comparable waypoint summary.
 *
 * Hardware/UI-verified on Pixel 8 Pro.
 */
@Composable
private fun LocationReadoutCard(
    streetAddress: String?,
    secondaryReadout: String?,
    waypointSummary: String? = null
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 4.dp)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            streetAddress?.let { address ->
                Text(
                    text = address,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            secondaryReadout?.let { secondary ->
                Text(
                    text = secondary,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.secondary
                )
            }
            waypointSummary?.let { waypoints ->
                Text(
                    text = waypoints,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}

/**
 * Renders the `100.dp x 100.dp` square high-resolution grayscale thumbnail at top-right.
 *
 * Hardware/UI-verified on Pixel 8 Pro.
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
        modifier = Modifier.size(THUMBNAIL_SIZE),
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

/**
 * Bottom overlay hosting compass heading chip, permission-denied feedback, and permanently mounted
 * `'Find Me'` (no-photo) + `'Camera'` (with-photo) CTAs so vertical layout never jumps during loading.
 *
 * Hardware/UI-verified on Pixel 8 Pro.
 */
@Composable
private fun GuidanceBottomOverlay(
    uiState: GuidanceUiState,
    onFindMeClick: () -> Unit,
    onOpenCameraClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        uiState.permissionMessage?.let { message ->
            val fullText = if (uiState.isPermissionPermanentlyDenied) {
                "$message — enable Camera and Location in system App Settings."
            } else {
                message
            }
            StatusBadgeCard(text = fullText, isError = true)
        }

        val compassText = when {
            uiState.compassHeadingLabel != null -> "Heading: ${uiState.compassHeadingLabel}"
            uiState.isCompassUnavailable -> "Compass sensor unavailable"
            else -> null
        }
        compassText?.let { label -> CompassHeadingPill(label = label) }

        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Button(
                onClick = onFindMeClick,
                enabled = uiState.isFindMeEnabled
            ) {
                Icon(
                    imageVector = Icons.Default.MyLocation,
                    contentDescription = null,
                    modifier = Modifier.padding(end = 8.dp)
                )
                Text("Find Me")
            }

            FilledTonalButton(
                onClick = onOpenCameraClick,
                enabled = uiState.isFindMeEnabled
            ) {
                Icon(
                    imageVector = Icons.Default.PhotoCamera,
                    contentDescription = null,
                    modifier = Modifier.padding(end = 6.dp)
                )
                Text("Camera")
            }
        }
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
 * `14.dp` [CircularProgressIndicator] during background reconciliation without blocking map touch.
 *
 * Hardware/UI-verified on Pixel 8 Pro.
 */
@Composable
private fun StatusBadgeCard(
    text: String,
    isError: Boolean,
    showSpinner: Boolean = false
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (isError) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.surface
            }
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 4.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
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

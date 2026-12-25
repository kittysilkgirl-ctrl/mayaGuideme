package maya.ui.emergency

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.DirectionsWalk
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Directions
import androidx.compose.material.icons.filled.DirectionsBus
import androidx.compose.material.icons.filled.LocalHospital
import androidx.compose.material.icons.filled.LocalPolice
import androidx.compose.material.icons.filled.Place
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import maya.domain.emergency.EmergencyDistanceFormatter
import maya.domain.emergency.EmergencyServicePlace
import maya.domain.emergency.EmergencyServiceType
import maya.domain.emergency.EmergencyTravelMode
import maya.domain.emergency.PoiFieldState
import maya.domain.model.TelemetryValidators
import maya.domain.usecase.ResolveEmergencyPoiDetailsUseCase
import maya.ui.guidance.launchEmergencyDialer

private val HEADER_ICON_SIZE = 24.dp
private val SMALL_ICON_SIZE = 18.dp
private val ENRICH_SPINNER_SIZE = 14.dp
private val ENRICH_SPINNER_STROKE = 2.dp

/**
 * Semantic Compose UI test tags for [EmergencyServicesDialog].
 */
object EmergencyServicesDialogTags {
    const val DETAIL_VIEW = "emergency_detail_view"
    const val LOOKUP_PROGRESS = "emergency_lookup_progress"
    const val CALL_BUTTON = "emergency_call_button"
    const val ROUTE_BUTTON = "emergency_route_button"
    const val MODE_WALK_CHIP = "emergency_mode_walk"
    const val MODE_TRANSIT_CHIP = "emergency_mode_transit"
    const val DIALER_NOTICE = "emergency_dialer_notice"
}

/**
 * Travel mode toggle callbacks bundled for [EmergencyServicesDialog] to keep arity compact.
 */
data class EmergencyRouteModeOptions(
    val selectedTravelMode: EmergencyTravelMode = EmergencyTravelMode.PEDESTRIAN,
    val onSelectTravelMode: (EmergencyTravelMode) -> Unit = {},
    val onDialerUnavailable: (String) -> Unit = {}
)

/**
 * Focused detail popup shown when the user taps a Police Station or A&E pin on the map
 * (`DEC-014` / Spec `DEC-008`):
 * - Derives top loading progress strictly from unresolved [EmergencyPoiDetailUiState] fields and
 *   hides the spinner the instant both address and phone reach a terminal state.
 * - Renders `Show Route on Map` (always preserved) and a zero-`CALL_PHONE` `ACTION_DIAL` pill CTA
 *   when a valid non-emergency or UK `101`/`111` fallback number is resolved.
 * - Uses strictly vertical `Column`/`Row` layout (zero tables or grids).
 */
@Composable
fun EmergencyServicesDialog(
    selectedPlace: EmergencyServicePlace?,
    onDismiss: () -> Unit,
    detailState: EmergencyPoiDetailUiState? = selectedPlace?.let(EmergencyPoiDetailUiState::initialFor),
    onShowRoute: (EmergencyServicePlace) -> Unit = {},
    routeModeOptions: EmergencyRouteModeOptions = EmergencyRouteModeOptions()
) {
    val activeDetail = detailState ?: selectedPlace?.let(EmergencyPoiDetailUiState::initialFor) ?: return
    val place = activeDetail.poi
    val context = LocalContext.current

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            onClick = { onShowRoute(place) },
            modifier = Modifier
                .fillMaxWidth()
                .testTag(EmergencyServicesDialogTags.DETAIL_VIEW),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                PlaceDetailHeader(place = place, onDismiss = onDismiss)
                activeDetail.lookupProgressText?.let { progressText ->
                    EnrichmentStatusRow(progressText = progressText)
                }
                PlaceDetailBody(
                    detail = activeDetail,
                    routeModeOptions = routeModeOptions,
                    onShowRoute = { onShowRoute(place) },
                    onDialUri = { dialUri, displayNumber ->
                        launchEmergencyDialer(
                            context = context,
                            dialUri = dialUri,
                            displayNumber = displayNumber,
                            onDialerUnavailable = routeModeOptions.onDialerUnavailable
                        )
                    }
                )
                Text(
                    text = "For life-threatening emergencies, call 999 / 112 immediately.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

@Composable
private fun EnrichmentStatusRow(progressText: String) {
    Row(
        modifier = Modifier.testTag(EmergencyServicesDialogTags.LOOKUP_PROGRESS),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(ENRICH_SPINNER_SIZE),
            strokeWidth = ENRICH_SPINNER_STROKE,
            color = MaterialTheme.colorScheme.primary
        )
        Text(
            text = progressText,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.secondary
        )
    }
}

@Composable
private fun PlaceDetailHeader(
    place: EmergencyServicePlace,
    onDismiss: () -> Unit
) {
    val isPolice = place.type == EmergencyServiceType.POLICE
    val icon = if (isPolice) Icons.Default.LocalPolice else Icons.Default.LocalHospital
    val category = when {
        isPolice -> "Police Station"
        place.hasConfirmedAeDepartment -> "A&E Department"
        else -> "Hospital (confirm A&E)"
    }
    val distanceText = EmergencyDistanceFormatter.formatDistance(place.distanceMeters)

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.weight(1f)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = category,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(HEADER_ICON_SIZE)
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "$category · $distanceText away",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = place.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
        IconButton(onClick = onDismiss) {
            Icon(Icons.Default.Close, contentDescription = "Close details")
        }
    }
}

@Composable
private fun PlaceDetailBody(
    detail: EmergencyPoiDetailUiState,
    routeModeOptions: EmergencyRouteModeOptions,
    onShowRoute: () -> Unit,
    onDialUri: (String, String) -> Unit
) {
    val place = detail.poi
    val coordsText = TelemetryValidators.formatLatLon(place.latitude, place.longitude)
    val addressText = when (val state = detail.addressState) {
        PoiFieldState.Loading -> "Looking up street address..."
        is PoiFieldState.Resolved -> state.value
        is PoiFieldState.Unavailable -> state.reason
    }
    val phoneLabel = when (val state = detail.phoneState) {
        is PoiFieldState.Resolved -> state.label ?: ResolveEmergencyPoiDetailsUseCase.DIRECT_PHONE_LABEL
        else -> ResolveEmergencyPoiDetailsUseCase.DIRECT_PHONE_LABEL
    }
    val phoneText = when (val state = detail.phoneState) {
        PoiFieldState.Loading -> "Looking up non-emergency number..."
        is PoiFieldState.Resolved -> state.value
        is PoiFieldState.Unavailable -> state.reason
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        DetailInfoRow(
            icon = Icons.Default.Place,
            label = "Location & Address",
            primaryText = addressText,
            secondaryText = coordsText
        )
        DetailInfoRow(
            icon = Icons.Default.Call,
            label = phoneLabel,
            primaryText = phoneText,
            secondaryText = null
        )
        PlaceDetailActions(
            detail = detail,
            routeModeOptions = routeModeOptions,
            onShowRoute = onShowRoute,
            onDialUri = onDialUri
        )
    }
}

@Composable
private fun TravelModeToggleRow(routeModeOptions: EmergencyRouteModeOptions) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        FilterChip(
            selected = routeModeOptions.selectedTravelMode == EmergencyTravelMode.PEDESTRIAN,
            onClick = { routeModeOptions.onSelectTravelMode(EmergencyTravelMode.PEDESTRIAN) },
            label = { Text("Walk") },
            leadingIcon = {
                Icon(
                    Icons.AutoMirrored.Filled.DirectionsWalk,
                    contentDescription = null,
                    modifier = Modifier.size(SMALL_ICON_SIZE)
                )
            },
            modifier = Modifier.testTag(EmergencyServicesDialogTags.MODE_WALK_CHIP)
        )
        FilterChip(
            selected = routeModeOptions.selectedTravelMode == EmergencyTravelMode.TRANSIT,
            onClick = { routeModeOptions.onSelectTravelMode(EmergencyTravelMode.TRANSIT) },
            label = { Text("Bus / Transit") },
            leadingIcon = {
                Icon(Icons.Default.DirectionsBus, contentDescription = null, modifier = Modifier.size(SMALL_ICON_SIZE))
            },
            modifier = Modifier.testTag(EmergencyServicesDialogTags.MODE_TRANSIT_CHIP)
        )
    }
}

@Composable
private fun PlaceDetailActions(
    detail: EmergencyPoiDetailUiState,
    routeModeOptions: EmergencyRouteModeOptions,
    onShowRoute: () -> Unit,
    onDialUri: (String, String) -> Unit
) {
    TravelModeToggleRow(routeModeOptions = routeModeOptions)
    Button(
        onClick = onShowRoute,
        modifier = Modifier
            .fillMaxWidth()
            .testTag(EmergencyServicesDialogTags.ROUTE_BUTTON)
    ) {
        Icon(
            imageVector = Icons.Default.Directions,
            contentDescription = null,
            modifier = Modifier.size(SMALL_ICON_SIZE).padding(end = 6.dp)
        )
        Text("Show Route on Map")
    }
    val resolvedPhone = detail.phoneState as? PoiFieldState.Resolved
    val dialUri = resolvedPhone?.dialUri
    if (resolvedPhone != null && !dialUri.isNullOrBlank()) {
        FilledTonalButton(
            onClick = { onDialUri(dialUri, resolvedPhone.value) },
            modifier = Modifier
                .fillMaxWidth()
                .testTag(EmergencyServicesDialogTags.CALL_BUTTON)
        ) {
            Icon(
                imageVector = Icons.Default.Call,
                contentDescription = null,
                modifier = Modifier.size(SMALL_ICON_SIZE).padding(end = 6.dp)
            )
            Text(resolvedPhone.ctaLabel ?: "Dial ${resolvedPhone.value}")
        }
    }
    detail.dialerNotice?.let { notice ->
        Text(
            text = notice,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.secondary,
            modifier = Modifier.testTag(EmergencyServicesDialogTags.DIALER_NOTICE)
        )
    }
    Text(
        text = "Tap dialog to plot route on map until Find Me or Camera is pressed.",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.secondary
    )
}

@Composable
private fun DetailInfoRow(
    icon: ImageVector,
    label: String,
    primaryText: String,
    secondaryText: String?
) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(SMALL_ICON_SIZE),
            tint = MaterialTheme.colorScheme.primary
        )
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
            Text(primaryText, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
            secondaryText?.let {
                Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
            }
        }
    }
}

package maya.ui.emergency

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Directions
import androidx.compose.material.icons.filled.LocalHospital
import androidx.compose.material.icons.filled.LocalPolice
import androidx.compose.material.icons.filled.Place
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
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
import androidx.core.net.toUri
import maya.domain.emergency.EmergencyDistanceFormatter
import maya.domain.emergency.EmergencyServicePlace
import maya.domain.emergency.EmergencyServiceType
import maya.domain.model.TelemetryValidators

private val HEADER_ICON_SIZE = 24.dp
private val SMALL_ICON_SIZE = 18.dp
private val ENRICH_SPINNER_SIZE = 14.dp
private val ENRICH_SPINNER_STROKE = 2.dp

/**
 * Semantic Compose UI test tags for [EmergencyServicesDialog].
 */
object EmergencyServicesDialogTags {
    const val DETAIL_VIEW = "emergency_detail_view"
    const val CALL_BUTTON = "emergency_call_button"
    const val ROUTE_BUTTON = "emergency_route_button"
}

/**
 * Focused detail popup shown when the user taps a Police Station or A&E pin on the map,
 * displaying its address/location (enriched online when available), geodesic distance,
 * non-emergency phone number with one-tap dialer launch, and one-tap map routing (clicking
 * anywhere on the dialog card or the primary route button plots the route on the map until
 * `Find Me` or `Camera` is pressed again).
 */
@Composable
fun EmergencyServicesDialog(
    selectedPlace: EmergencyServicePlace?,
    onDismiss: () -> Unit,
    isEnrichingDetails: Boolean = false,
    onShowRoute: (EmergencyServicePlace) -> Unit = {}
) {
    if (selectedPlace == null) return
    val context = LocalContext.current

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            onClick = { onShowRoute(selectedPlace) },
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
                PlaceDetailHeader(place = selectedPlace, onDismiss = onDismiss)
                if (isEnrichingDetails) {
                    EnrichmentStatusRow()
                }
                PlaceDetailBody(
                    place = selectedPlace,
                    isEnrichingDetails = isEnrichingDetails,
                    onShowRoute = { onShowRoute(selectedPlace) },
                    onDialNumber = { phone -> launchDialer(context, phone) }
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
private fun EnrichmentStatusRow() {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(ENRICH_SPINNER_SIZE),
            strokeWidth = ENRICH_SPINNER_STROKE,
            color = MaterialTheme.colorScheme.primary
        )
        Text(
            text = "Looking up address & non-emergency phone…",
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
    place: EmergencyServicePlace,
    isEnrichingDetails: Boolean,
    onShowRoute: () -> Unit,
    onDialNumber: (String) -> Unit
) {
    val coordsText = TelemetryValidators.formatLatLon(place.latitude, place.longitude)
    val addressText = place.address
        ?: if (isEnrichingDetails) "Looking up street address…" else "Address not listed"
    val phoneLabel = place.phoneLabel ?: "Non-emergency phone"
    val phoneText = place.phoneNumber
        ?: if (isEnrichingDetails) "Looking up non-emergency number…" else "Phone number not listed"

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
        place.phoneNumber?.let { phone ->
            FilledTonalButton(
                onClick = { onDialNumber(phone) },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(EmergencyServicesDialogTags.CALL_BUTTON)
            ) {
                Icon(
                    imageVector = Icons.Default.Call,
                    contentDescription = null,
                    modifier = Modifier.size(SMALL_ICON_SIZE).padding(end = 6.dp)
                )
                Text("Dial $phone")
            }
        }
        Text(
            text = "Tap dialog to plot route on map until Find Me or Camera is pressed.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.secondary
        )
    }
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

private fun launchDialer(context: Context, phoneNumber: String) {
    val sanitized = phoneNumber.filter { it.isDigit() || it == '+' }
    if (sanitized.isEmpty()) return
    val intent = Intent(Intent.ACTION_DIAL, "tel:$sanitized".toUri())
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        // Device without a telephony dialer; phone number remains visible on screen.
    }
}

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
import androidx.compose.material.icons.filled.LocalHospital
import androidx.compose.material.icons.filled.LocalPolice
import androidx.compose.material.icons.filled.Place
import androidx.compose.material3.Button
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

/**
 * Semantic Compose UI test tags for [EmergencyServicesDialog].
 */
object EmergencyServicesDialogTags {
    const val DETAIL_VIEW = "emergency_detail_view"
    const val CALL_BUTTON = "emergency_call_button"
}

/**
 * Focused detail popup shown when the user taps a Police Station or A&E pin on the map,
 * displaying its address/location, geodesic distance, and phone number with one-tap dialer launch.
 */
@Composable
fun EmergencyServicesDialog(
    selectedPlace: EmergencyServicePlace?,
    onDismiss: () -> Unit
) {
    if (selectedPlace == null) return
    val context = LocalContext.current

    Dialog(onDismissRequest = onDismiss) {
        Surface(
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
                PlaceDetailBody(
                    place = selectedPlace,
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
    onDialNumber: (String) -> Unit
) {
    val coordsText = TelemetryValidators.formatLatLon(place.latitude, place.longitude)

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        DetailInfoRow(
            icon = Icons.Default.Place,
            label = "Location & Address",
            primaryText = place.address ?: "Address not listed in OpenStreetMap",
            secondaryText = coordsText
        )
        DetailInfoRow(
            icon = Icons.Default.Call,
            label = "Phone",
            primaryText = place.phoneNumber ?: "Phone number not listed in OpenStreetMap",
            secondaryText = null
        )
        place.phoneNumber?.let { phone ->
            Button(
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

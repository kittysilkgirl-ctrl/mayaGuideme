package maya.ui.emergency

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.core.net.toUri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.LocalHospital
import androidx.compose.material.icons.filled.LocalPolice
import androidx.compose.material.icons.filled.Place
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import maya.domain.emergency.NearbyEmergencyServices
import maya.domain.model.TelemetryValidators

private val SERVICE_ICON_SIZE = 26.dp
private val SMALL_ICON_SIZE = 18.dp
private const val METERS_PER_KM = 1_000

/**
 * Semantic Compose UI test tags for [EmergencyServicesDialog].
 */
object EmergencyServicesDialogTags {
    const val DIALOG = "emergency_services_dialog"
    const val POLICE_CARD = "emergency_police_card"
    const val AE_CARD = "emergency_ae_card"
    const val DETAIL_VIEW = "emergency_detail_view"
    const val CALL_BUTTON = "emergency_call_button"
}

/**
 * Modal dialog displaying the nearest Police Station and nearest A&E with geodesic distances.
 * Clicking either service reveals its full address and phone number with one-tap dialer handoff.
 */
@Composable
fun EmergencyServicesDialog(
    uiState: EmergencyServicesUiState,
    onSelectPlace: (EmergencyServicePlace) -> Unit,
    onClearSelectedPlace: () -> Unit,
    onRetry: () -> Unit,
    onDismiss: () -> Unit
) {
    if (!uiState.isDialogVisible) return
    val context = LocalContext.current

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .testTag(EmergencyServicesDialogTags.DIALOG),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                DialogHeader(
                    selectedPlace = uiState.selectedPlace,
                    onBack = onClearSelectedPlace,
                    onDismiss = onDismiss
                )
                Text(
                    text = "For life-threatening emergencies, call 999 / 112 immediately.",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error
                )
                DialogBody(
                    uiState = uiState,
                    onSelectPlace = onSelectPlace,
                    onRetry = onRetry,
                    onDialNumber = { number -> launchDialer(context, number) }
                )
            }
        }
    }
}

@Composable
private fun DialogHeader(
    selectedPlace: EmergencyServicePlace?,
    onBack: () -> Unit,
    onDismiss: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.weight(1f)
        ) {
            if (selectedPlace != null) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back to list")
                }
            }
            Text(
                text = if (selectedPlace != null) "Service Details" else "Nearest Police & A&E",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
        IconButton(onClick = onDismiss) {
            Icon(Icons.Default.Close, contentDescription = "Close emergency services")
        }
    }
}

@Composable
private fun DialogBody(
    uiState: EmergencyServicesUiState,
    onSelectPlace: (EmergencyServicePlace) -> Unit,
    onRetry: () -> Unit,
    onDialNumber: (String) -> Unit
) {
    val selected = uiState.selectedPlace
    when {
        selected != null -> PlaceDetailView(place = selected, onDialNumber = onDialNumber)
        uiState.isLoading -> LoadingContent()
        uiState.errorMessage != null -> ErrorContent(message = uiState.errorMessage, onRetry = onRetry)
        uiState.services != null -> ServicesSummaryList(
            services = uiState.services,
            onSelectPlace = onSelectPlace
        )
    }
}

@Composable
private fun LoadingContent() {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        CircularProgressIndicator(modifier = Modifier.size(24.dp))
        Text(
            text = "Finding nearest Police Station & A&E…",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

@Composable
private fun ErrorContent(message: String, onRetry: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(text = message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        OutlinedButton(onClick = onRetry) { Text("Try Again") }
    }
}

private data class ServiceCardSpec(
    val categoryTitle: String,
    val icon: ImageVector,
    val place: EmergencyServicePlace?,
    val emptyMessage: String,
    val tag: String
)

@Composable
private fun ServicesSummaryList(
    services: NearbyEmergencyServices,
    onSelectPlace: (EmergencyServicePlace) -> Unit
) {
    val radiusKm = services.searchRadiusMeters / METERS_PER_KM
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ServiceSummaryCard(
            spec = ServiceCardSpec(
                categoryTitle = "Nearest Police Station",
                icon = Icons.Default.LocalPolice,
                place = services.policeStation,
                emptyMessage = "No police station found within $radiusKm km.",
                tag = EmergencyServicesDialogTags.POLICE_CARD
            ),
            onClick = { services.policeStation?.let(onSelectPlace) }
        )
        ServiceSummaryCard(
            spec = ServiceCardSpec(
                categoryTitle = "Nearest A&E",
                icon = Icons.Default.LocalHospital,
                place = services.accidentAndEmergency,
                emptyMessage = "No A&E or hospital found within $radiusKm km.",
                tag = EmergencyServicesDialogTags.AE_CARD
            ),
            onClick = { services.accidentAndEmergency?.let(onSelectPlace) }
        )
        Text(
            text = "Tap either card for address and phone number.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.secondary
        )
    }
}

@Composable
private fun ServiceSummaryCard(
    spec: ServiceCardSpec,
    onClick: () -> Unit
) {
    val place = spec.place
    val modifier = Modifier
        .fillMaxWidth()
        .testTag(spec.tag)
        .let { base -> if (place != null) base.clickable(onClick = onClick) else base }

    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = spec.icon,
                contentDescription = spec.categoryTitle,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(SERVICE_ICON_SIZE)
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = spec.categoryTitle,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                if (place != null) {
                    Text(
                        text = place.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    val distText = EmergencyDistanceFormatter.formatDistance(place.distanceMeters)
                    val aeHint = if (
                        place.type == EmergencyServiceType.ACCIDENT_AND_EMERGENCY &&
                        !place.hasConfirmedAeDepartment
                    ) {
                        " · Nearest hospital (confirm A&E)"
                    } else {
                        ""
                    }
                    Text(
                        text = "$distText away$aeHint",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                } else {
                    Text(
                        text = spec.emptyMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                }
            }
        }
    }
}

@Composable
private fun PlaceDetailView(
    place: EmergencyServicePlace,
    onDialNumber: (String) -> Unit
) {
    val distanceText = EmergencyDistanceFormatter.formatDistance(place.distanceMeters)
    val coordsText = TelemetryValidators.formatLatLon(place.latitude, place.longitude)
    val category = if (place.type == EmergencyServiceType.POLICE) "Police Station" else "A&E / Hospital"

    Column(
        modifier = Modifier.fillMaxWidth().testTag(EmergencyServicesDialogTags.DETAIL_VIEW),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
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
        DetailInfoRow(
            icon = Icons.Default.Place,
            label = "Address",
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
                modifier = Modifier.fillMaxWidth().testTag(EmergencyServicesDialogTags.CALL_BUTTON)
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

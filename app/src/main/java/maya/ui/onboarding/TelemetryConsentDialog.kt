@file:Suppress("MatchingDeclarationName")

package maya.ui.onboarding

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.window.DialogProperties
import maya.ui.base.FormFactorPreviews

/**
 * Verifiable UI copy constants for [TelemetryConsentDialog] (`rc2-gold-review-hardening` Scenarios 4 & 5).
 */
object TelemetryConsentCopy {
    const val TITLE = "Location, Structural Frame & Safety Consent"
    const val BODY: String =
        "Take your time reviewing how Maya Guide Me handles your data.\n\n" +
            "Raw colour photos are never stored or uploaded. During optional cloud spatial checks, " +
            "only an ephemeral 768px black-and-white high-pass structural edge frame (when you take " +
            "a picture), GPS coordinates, compass bearing, and network link status are sent over HTTPS " +
            "to the managed maya-spatial-edge service.\n\n" +
            "maya-spatial-edge does not write user frames or coordinates to a database. Standard " +
            "infrastructure request logs, third-party API processing (Gemini, what3words, and " +
            "OpenStreetMap Overpass) during cloud checks, OS crash telemetry, and local on-device " +
            "OpenStreetMap tile caches apply.\n\n" +
            "Non-emergency boundary: Maya Guide Me is a supplementary orientation aid, not an " +
            "emergency or life-safety service. Always contact local emergency services directly in " +
            "an emergency."
}

/**
 * Mandatory, non-dismissible first-run telemetry, storage disclosure, and non-emergency safety
 * boundary consent dialog.
 */
@Composable
fun TelemetryConsentDialog(
    onAgree: () -> Unit,
    onDecline: () -> Unit
) {
    AlertDialog(
        onDismissRequest = {
            // Mandatory consent gate: outside taps or back presses must not dismiss or bypass.
        },
        containerColor = MaterialTheme.colorScheme.surface,
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false
        ),
        title = {
            Text(
                text = TelemetryConsentCopy.TITLE,
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
        },
        text = {
            Text(
                text = TelemetryConsentCopy.BODY,
                modifier = Modifier.verticalScroll(rememberScrollState()),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
        },
        confirmButton = {
            Button(onClick = onAgree) {
                Text("Agree")
            }
        },
        dismissButton = {
            TextButton(onClick = onDecline) {
                Text("Decline")
            }
        }
    )
}

@Preview
@FormFactorPreviews
@Composable
private fun TelemetryConsentDialogPreview() {
    maya.ui.theme.MayaTheme {
        Surface {
            TelemetryConsentDialog(
                onAgree = {},
                onDecline = {}
            )
        }
    }
}

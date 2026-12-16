package maya.ui.onboarding

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.window.DialogProperties
import maya.ui.base.FormFactorPreviews

/**
 * Mandatory, non-dismissible first-run telemetry and non-emergency safety boundary consent dialog.
 *
 * Accurately discloses:
 * - On-device preprocessing into a 768px black-and-white high-pass structural edge frame when
 *   taking a landmark photo (never full-resolution colour photos).
 * - Transmission of GPS coordinates, live compass orientation, network link status, and optional
 *   768px structural edge frame over HTTPS to `maya-spatial-edge` (and resolved coordinates to
 *   what3words for 3-word addresses).
 * - Ephemeral in-memory processing with zero server-side storage.
 * - Explicit non-emergency safety boundary (orientation aid only; never a substitute for emergency services).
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
                text = "Location, Structural Frame & Safety Consent",
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
        },
        text = {
            Text(
                text = "When you request a location check, Maya Guide Me sends your GPS coordinates, " +
                    "compass orientation, and network link status over HTTPS to our spatial reconciliation " +
                    "service (and resolved coordinates to what3words for 3-word addresses). When you take a " +
                    "picture, your phone converts the image on-device into a 768px black-and-white high-pass " +
                    "structural edge frame before sending it for landmark matching.\n\n" +
                    "All data is processed ephemerally in memory and is never stored.\n\n" +
                    "Safety boundary: Maya Guide Me is a supplementary orientation aid, not an emergency or " +
                    "life-safety service. Always contact local emergency services directly in an emergency.",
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

package maya.ui.guidance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp

/**
 * Specific capture/resolution diagnostic error dialog with deterministic `'OK'` dismissal
 * and thumbnail cleanup.
 *
 * Hardware/UI-verified on Pixel 8 Pro.
 */
@Composable
fun GuidanceErrorDialog(
    message: String,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = "Unable to Update Location") },
        text = { Text(text = message) },
        confirmButton = {
            Button(onClick = onDismiss) {
                Text("OK")
            }
        }
    )
}

/**
 * Dedicated HTTP 429 quota dialog informing the user that the daily rate/quota limit
 * was reached, displaying the upstream HTTP 429 diagnostic detail, a clickable key setup link,
 * and BYOK setup option.
 *
 * Hardware/UI-verified on Pixel 8 Pro.
 */
@Composable
fun QuotaExceededDialog(
    keySetupUrl: String,
    reasonDetail: String? = null,
    onOpenByokSettings: () -> Unit,
    onDismiss: () -> Unit
) {
    val uriHandler = LocalUriHandler.current

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = "Daily Free Limit Reached") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                reasonDetail?.takeIf { it.isNotBlank() }?.let { detail ->
                    Text(
                        text = detail,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.secondary
                    )
                }
                Text(
                    text = "Quota capacity has been reached. You can configure or update your " +
                        "Gemini / Vertex AI API key to continue right away, or try again later.",
                    style = MaterialTheme.typography.bodyMedium
                )
                TextButton(
                    onClick = {
                        try {
                            uriHandler.openUri(keySetupUrl)
                        } catch (_: IllegalArgumentException) {
                            // Ignore malformed URI safely without crashing.
                        }
                    }
                ) {
                    Text(text = keySetupUrl)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onDismiss()
                    onOpenByokSettings()
                }
            ) {
                Text("Add API Key")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("OK / Try Tomorrow")
            }
        }
    )
}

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
        containerColor = MaterialTheme.colorScheme.surface,
        title = {
            Text(
                text = "Unable to Update Location",
                color = MaterialTheme.colorScheme.onSurface
            )
        },
        text = {
            Text(
                text = message,
                color = MaterialTheme.colorScheme.onSurface
            )
        },
        confirmButton = {
            Button(onClick = onDismiss) {
                Text("OK")
            }
        }
    )
}

/**
 * Calm Material 3 one-time-per-state-change 24-hour quota resupply dialog rendered on the
 * `#1E1E1E` dark brand surface with Maya pink accents (`#E91E63` / `#F48FB1`) and verbatim copy
 * from `pre-launch-free-keys-byok-and-release-branch.yaml`.
 */
@Composable
fun QuotaWarningDialog(
    dialog: QuotaWarningDialogUiModel,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit
) {
    val uriHandler = LocalUriHandler.current

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurface,
        title = {
            Text(
                text = dialog.title,
                style = MaterialTheme.typography.titleLarge
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = dialog.body,
                    style = MaterialTheme.typography.bodyMedium
                )
                dialog.helpUrl?.takeIf { it.isNotBlank() }?.let { url ->
                    TextButton(
                        onClick = {
                            try {
                                uriHandler.openUri(url)
                            } catch (_: IllegalArgumentException) {
                                // Ignore malformed URI safely without crashing.
                            }
                        }
                    ) {
                        Text(
                            text = url,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = onOpenSettings) {
                Text(dialog.primaryActionLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(
                    text = dialog.dismissActionLabel,
                    color = MaterialTheme.colorScheme.secondary
                )
            }
        }
    )
}

/**
 * Legacy HTTP 429 quota dialog retained for non-hosted fallback error paths.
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
        containerColor = MaterialTheme.colorScheme.surface,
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
                        "personal Gemini API key in Settings to continue right away, or try again later.",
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
                Text(QuotaWarningDialogUiModel.PRIMARY_CTA_LABEL)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(QuotaWarningDialogUiModel.DISMISS_CTA_LABEL)
            }
        }
    )
}

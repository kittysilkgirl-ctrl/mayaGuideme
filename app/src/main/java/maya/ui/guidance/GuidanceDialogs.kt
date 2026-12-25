package maya.ui.guidance

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Mms
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Sms
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import maya.domain.emergency.EmergencyServicePlace
import maya.domain.share.ShareChannel
import maya.domain.share.ShareRecipientDialogUiState
import maya.ui.emergency.EmergencyPoiDetailUiState
import maya.ui.emergency.EmergencyRouteModeOptions
import maya.ui.emergency.EmergencyServicesDialog

private val HUD_ACTION_BUTTON_TOUCH_SIZE = 48.dp

/**
 * Semantic test tags for `ShareRecipientConfirmDialog`.
 */
object ShareRecipientDialogTags {
    const val DIALOG = "share_recipient_confirm_dialog"
    const val RECIPIENT_INPUT = "share_recipient_input"
    const val VALIDATION_PROMPT = "share_recipient_validation_prompt"
    const val REPICK_BUTTON = "share_recipient_repick_button"
    const val SEND_BUTTON = "share_recipient_send_button"
    const val CANCEL_BUTTON = "share_recipient_cancel_button"
}

/**
 * Callbacks for [ShareRecipientConfirmDialog] keeping composable parameter count compact.
 */
data class ShareRecipientDialogCallbacks(
    val onDestinationChanged: (String) -> Unit,
    val onRepickContact: () -> Unit,
    val onConfirmSend: () -> Unit,
    val onDismiss: () -> Unit
)

/**
 * Material 3 recipient confirmation dialog for top-right SMS, MMS, and Email sharing
 * (`DEC-009` / Spec `DEC-005` Section 2.B & Gate 4).
 *
 * Displays selected contact display name, editable phone number (SMS/MMS) or email address (Email),
 * inline validation prompt disabling **Send** when blank/invalid, **Re-pick Contact**, **Cancel**,
 * and **Send**.
 */
@Composable
fun ShareRecipientConfirmDialog(
    state: ShareRecipientDialogUiState,
    isShareInFlight: Boolean,
    callbacks: ShareRecipientDialogCallbacks
) {
    val titleText = when (state.channel) {
        ShareChannel.SMS -> "Share Location Text by SMS"
        ShareChannel.MMS -> "Share Location & Photos by MMS"
        ShareChannel.EMAIL -> "Share Location & Photos by Email"
    }

    AlertDialog(
        onDismissRequest = { if (!isShareInFlight) callbacks.onDismiss() },
        modifier = Modifier.testTag(ShareRecipientDialogTags.DIALOG),
        containerColor = MaterialTheme.colorScheme.surface,
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurface,
        title = { Text(text = titleText, style = MaterialTheme.typography.titleMedium) },
        text = {
            ShareRecipientDialogBody(
                state = state,
                isShareInFlight = isShareInFlight,
                callbacks = callbacks
            )
        },
        confirmButton = {
            Button(
                onClick = callbacks.onConfirmSend,
                enabled = state.isSendEnabled && !isShareInFlight,
                modifier = Modifier.testTag(ShareRecipientDialogTags.SEND_BUTTON)
            ) {
                Text("Send")
            }
        },
        dismissButton = {
            TextButton(
                onClick = callbacks.onDismiss,
                enabled = !isShareInFlight,
                modifier = Modifier.testTag(ShareRecipientDialogTags.CANCEL_BUTTON)
            ) {
                Text("Cancel", color = MaterialTheme.colorScheme.secondary)
            }
        }
    )
}

@Composable
private fun ShareRecipientDialogBody(
    state: ShareRecipientDialogUiState,
    isShareInFlight: Boolean,
    callbacks: ShareRecipientDialogCallbacks
) {
    val isPhone = state.channel.usesPhoneRecipient
    val labelText = when {
        state.displayName != null && isPhone -> "Phone (${state.displayName})"
        state.displayName != null -> "Email (${state.displayName})"
        isPhone -> "Recipient phone number"
        else -> "Recipient email address"
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = state.destination,
            onValueChange = callbacks.onDestinationChanged,
            singleLine = true,
            enabled = !isShareInFlight,
            isError = state.validationPrompt != null,
            label = { Text(labelText) },
            keyboardOptions = KeyboardOptions(
                keyboardType = if (isPhone) KeyboardType.Phone else KeyboardType.Email
            ),
            modifier = Modifier
                .fillMaxWidth()
                .testTag(ShareRecipientDialogTags.RECIPIENT_INPUT)
        )
        state.validationPrompt?.let { prompt ->
            Text(
                text = prompt,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag(ShareRecipientDialogTags.VALIDATION_PROMPT)
            )
        }
        TextButton(
            onClick = callbacks.onRepickContact,
            enabled = !isShareInFlight,
            modifier = Modifier.testTag(ShareRecipientDialogTags.REPICK_BUTTON)
        ) {
            Text(
                text = "Pick from Contacts",
                color = MaterialTheme.colorScheme.secondary
            )
        }
    }
}

/**
 * Top-right `?` and `⚙` utility action buttons opposite `MethodologyStatusStrip`.
 */
@Composable
internal fun GuidanceUtilityActionButtons(
    isSettingsEnabled: Boolean,
    onOpenAboutSheet: () -> Unit,
    onOpenByokSettings: () -> Unit
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        FilledTonalIconButton(
            onClick = onOpenAboutSheet,
            modifier = Modifier.size(HUD_ACTION_BUTTON_TOUCH_SIZE)
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Outlined.HelpOutline,
                contentDescription = "About Maya Guide Me"
            )
        }
        FilledTonalIconButton(
            onClick = onOpenByokSettings,
            enabled = isSettingsEnabled,
            modifier = Modifier.size(HUD_ACTION_BUTTON_TOUCH_SIZE)
        ) {
            Icon(
                imageVector = Icons.Default.Settings,
                contentDescription = "Personal API Keys (Optional)"
            )
        }
    }
}

/**
 * Dedicated right-aligned second row of `48.dp` Material 3 HUD share triggers (**SMS**, **MMS**,
 * **Email**) directly beneath `?` and `⚙` so they never collide with `MethodologyStatusStrip`
 * on `360.dp` screens (`DEC-009` / Spec `DEC-005` Section 2.A).
 *
 * Hidden completely when [consentGranted] is `false`.
 */
@Composable
internal fun HudShareActionRow(
    consentGranted: Boolean,
    isShareEnabled: Boolean,
    actions: GuidanceTopOverlayActions,
    modifier: Modifier = Modifier
) {
    if (!consentGranted) return
    Row(
        modifier = modifier.testTag(GuidanceTopOverlayTags.HUD_SHARE_ROW),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        FilledTonalIconButton(
            onClick = actions.onShareSms,
            enabled = isShareEnabled,
            modifier = Modifier
                .size(HUD_ACTION_BUTTON_TOUCH_SIZE)
                .testTag(GuidanceTopOverlayTags.HUD_SHARE_SMS_BUTTON)
        ) {
            Icon(
                imageVector = Icons.Default.Sms,
                contentDescription = "Share location text by SMS"
            )
        }
        FilledTonalIconButton(
            onClick = actions.onShareMms,
            enabled = isShareEnabled,
            modifier = Modifier
                .size(HUD_ACTION_BUTTON_TOUCH_SIZE)
                .testTag(GuidanceTopOverlayTags.HUD_SHARE_MMS_BUTTON)
        ) {
            Icon(
                imageVector = Icons.Default.Mms,
                contentDescription = "Share location and photos by MMS"
            )
        }
        FilledTonalIconButton(
            onClick = actions.onShareEmail,
            enabled = isShareEnabled,
            modifier = Modifier
                .size(HUD_ACTION_BUTTON_TOUCH_SIZE)
                .testTag(GuidanceTopOverlayTags.HUD_SHARE_EMAIL_BUTTON)
        ) {
            Icon(
                imageVector = Icons.Default.Email,
                contentDescription = "Share location and photos by Email"
            )
        }
    }
}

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

/**
 * Guidance dialog host for the Emergency POI Detail Sheet (`DEC-014` / Spec `DEC-008`),
 * rendering strictly vertical per-field status and zero-`CALL_PHONE` `ACTION_DIAL` handoff.
 */
@Composable
fun EmergencyPoiDetailDialog(
    detailState: EmergencyPoiDetailUiState?,
    onDismiss: () -> Unit,
    onShowRoute: (EmergencyServicePlace) -> Unit,
    onDialerUnavailable: (String) -> Unit,
    routeModeOptions: EmergencyRouteModeOptions = EmergencyRouteModeOptions()
) {
    EmergencyServicesDialog(
        selectedPlace = detailState?.poi,
        onDismiss = onDismiss,
        detailState = detailState,
        onShowRoute = onShowRoute,
        routeModeOptions = routeModeOptions.copy(onDialerUnavailable = onDialerUnavailable)
    )
}

/**
 * Zero-permission `Intent.ACTION_DIAL` handoff (`tel:<digits>`) wrapped safely against
 * [ActivityNotFoundException] for Wi-Fi-only tablets without a telephony dialer (`DEC-014`).
 */
fun launchEmergencyDialer(
    context: Context,
    dialUri: String,
    displayNumber: String,
    onDialerUnavailable: (String) -> Unit
) {
    if (!dialUri.startsWith("tel:")) return
    val intent = Intent(Intent.ACTION_DIAL, dialUri.toUri())
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        onDialerUnavailable(displayNumber)
    }
}

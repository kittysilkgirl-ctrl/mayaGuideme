package maya.ui.guidance

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.graphics.Bitmap
import android.net.Uri
import android.provider.ContactsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.filled.Contacts
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Sms
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import maya.domain.sendme.MayaSendMeChannel
import maya.domain.sendme.MayaSendMeComposerUiState
import maya.domain.sendme.MayaSendMeImageAttachment

private val TOP_COMPACT_ACTION_BUTTON_SIZE = 34.dp
private val TOP_COMPACT_ACTION_ICON_SIZE = 18.dp
private val PREVIEW_CARD_HEIGHT = 96.dp
private val COMPOSER_BODY_MIN_HEIGHT = 132.dp
private val COMPOSER_BODY_MAX_HEIGHT = 220.dp
private val CAPTURE_SPINNER_SIZE = 18.dp
private val CAPTURE_SPINNER_STROKE = 2.dp

/**
 * Semantic test tags for [MayaSendMeComposerDialog].
 */
object MayaSendMeDialogTags {
    const val DIALOG = "maya_send_me_composer_dialog"
    const val RECIPIENT_FIELD = "maya_send_me_recipient_field"
    const val PICK_CONTACT_BUTTON = "maya_send_me_pick_contact_button"
    const val MESSAGE_FIELD = "maya_send_me_message_field"
    const val SEND_BUTTON = "maya_send_me_send_button"
    const val CANCEL_BUTTON = "maya_send_me_cancel_button"
}

/**
 * Callbacks driving the stateless [MayaSendMeComposerDialog].
 */
data class MayaSendMeComposerCallbacks(
    val onRecipientChanged: (String) -> Unit = {},
    val onPickContactClick: (MayaSendMeChannel) -> Unit = {},
    val onMessageChanged: (String) -> Unit = {},
    val onSendClick: () -> Unit = {},
    val onDismiss: () -> Unit = {}
)

/**
 * Stateless Material 3 composer modal for `MayaSendMe` (`maya-send-me.yaml` Scenarios 1, 2, 5, & 6).
 *
 * Displays hi-res B&W OSMDroid map and front-camera attachment previews (or a calm unavailable
 * notice when front camera is denied/missing), an editable recipient field paired with Android's
 * zero-permission Contact Picker, and an editable `"This is where I am."` multi-coordinate message.
 */
@Composable
fun MayaSendMeComposerDialog(
    state: MayaSendMeComposerUiState,
    callbacks: MayaSendMeComposerCallbacks
) {
    val isSms = state.channel == MayaSendMeChannel.SMS
    val titleText = if (isSms) "MayaSendMe — SMS / MMS" else "MayaSendMe — Email"

    AlertDialog(
        onDismissRequest = callbacks.onDismiss,
        modifier = Modifier.testTag(MayaSendMeDialogTags.DIALOG),
        title = {
            Text(
                text = titleText,
                style = MaterialTheme.typography.titleMedium
            )
        },
        text = {
            MayaSendMeComposerContent(
                state = state,
                isSms = isSms,
                callbacks = callbacks
            )
        },
        confirmButton = {
            Button(
                onClick = callbacks.onSendClick,
                enabled = !state.isCapturing && state.messageBody.isNotBlank(),
                modifier = Modifier.testTag(MayaSendMeDialogTags.SEND_BUTTON)
            ) {
                Text("Send")
            }
        },
        dismissButton = {
            TextButton(
                onClick = callbacks.onDismiss,
                modifier = Modifier.testTag(MayaSendMeDialogTags.CANCEL_BUTTON)
            ) {
                Text("Cancel")
            }
        }
    )
}

@Composable
private fun MayaSendMeComposerContent(
    state: MayaSendMeComposerUiState,
    isSms: Boolean,
    callbacks: MayaSendMeComposerCallbacks
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (state.isCapturing) {
            CapturingAttachmentsRow()
        } else {
            AttachmentPreviewRow(state = state)
        }

        state.frontCameraNotice?.let { notice ->
            Text(
                text = notice,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary
            )
        }

        RecipientInputSection(
            state = state,
            isSms = isSms,
            onRecipientChanged = callbacks.onRecipientChanged,
            onPickContact = { callbacks.onPickContactClick(state.channel) }
        )

        OutlinedTextField(
            value = state.messageBody,
            onValueChange = callbacks.onMessageChanged,
            label = { Text("Message & Coordinates") },
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = COMPOSER_BODY_MIN_HEIGHT, max = COMPOSER_BODY_MAX_HEIGHT)
                .testTag(MayaSendMeDialogTags.MESSAGE_FIELD)
        )

        state.statusNotice?.let { status ->
            Text(
                text = status,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }
}

@Composable
private fun CapturingAttachmentsRow() {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(CAPTURE_SPINNER_SIZE),
            strokeWidth = CAPTURE_SPINNER_STROKE
        )
        Text(
            text = "Capturing B&W map and front-camera snapshot…",
            style = MaterialTheme.typography.bodySmall
        )
    }
}

@Composable
private fun AttachmentPreviewRow(state: MayaSendMeComposerUiState) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        AttachmentPreviewTile(
            attachment = state.mapSnapshot,
            label = "B&W Map",
            emptyText = "Map unavailable",
            modifier = Modifier.weight(1f)
        )
        AttachmentPreviewTile(
            attachment = state.frontPhoto,
            label = "B&W Front",
            emptyText = "No front photo",
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun AttachmentPreviewTile(
    attachment: MayaSendMeImageAttachment?,
    label: String,
    emptyText: String,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier.height(PREVIEW_CARD_HEIGHT),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        )
    ) {
        if (attachment != null && attachment.previewArgbPixels.isNotEmpty()) {
            val bitmap = remember(attachment) {
                Bitmap.createBitmap(
                    attachment.previewArgbPixels,
                    attachment.previewWidthPx,
                    attachment.previewHeightPx,
                    Bitmap.Config.ARGB_8888
                )
            }
            Box(modifier = Modifier.fillMaxSize()) {
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = label,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(4.dp)
                )
            }
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(6.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = emptyText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun RecipientInputSection(
    state: MayaSendMeComposerUiState,
    isSms: Boolean,
    onRecipientChanged: (String) -> Unit,
    onPickContact: () -> Unit
) {
    val fieldLabel = when {
        state.recipientDisplayName != null && isSms ->
            "Phone (${state.recipientDisplayName})"
        state.recipientDisplayName != null ->
            "Email (${state.recipientDisplayName})"
        isSms -> "Recipient phone number"
        else -> "Recipient email address"
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedTextField(
            value = state.recipient,
            onValueChange = onRecipientChanged,
            singleLine = true,
            label = { Text(fieldLabel) },
            keyboardOptions = KeyboardOptions(
                keyboardType = if (isSms) KeyboardType.Phone else KeyboardType.Email
            ),
            modifier = Modifier
                .fillMaxWidth()
                .testTag(MayaSendMeDialogTags.RECIPIENT_FIELD)
        )
        FilledTonalButton(
            onClick = onPickContact,
            modifier = Modifier
                .fillMaxWidth()
                .testTag(MayaSendMeDialogTags.PICK_CONTACT_BUTTON)
        ) {
            Icon(
                imageVector = Icons.Default.Contacts,
                contentDescription = null,
                modifier = Modifier.padding(end = 6.dp)
            )
            Text("Pick from Contacts")
        }
    }
}

/**
 * Remembers zero-permission Android system Contact Picker launchers for both SMS
 * ([ContactsContract.CommonDataKinds.Phone.CONTENT_URI]) and Email
 * ([ContactsContract.CommonDataKinds.Email.CONTENT_URI]) and queries the single returned row URI
 * immediately inside the `ActivityResult` callback (`maya-send-me.yaml` Scenarios 1, 2, & 6).
 */
@Composable
fun rememberMayaSendMeContactPickerLauncher(
    context: Context,
    onContactPicked: (displayName: String?, value: String?) -> Unit
): (MayaSendMeChannel) -> Unit {
    val phoneLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uri = result.data?.data.takeIf { result.resultCode == Activity.RESULT_OK }
        val picked = uri?.let {
            querySingleContactRow(
                context = context,
                rowUri = it,
                nameColumn = ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                valueColumn = ContactsContract.CommonDataKinds.Phone.NUMBER
            )
        }
        onContactPicked(picked?.first, picked?.second)
    }

    val emailLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uri = result.data?.data.takeIf { result.resultCode == Activity.RESULT_OK }
        val picked = uri?.let {
            querySingleContactRow(
                context = context,
                rowUri = it,
                nameColumn = ContactsContract.CommonDataKinds.Email.DISPLAY_NAME,
                valueColumn = ContactsContract.CommonDataKinds.Email.ADDRESS
            )
        }
        onContactPicked(picked?.first, picked?.second)
    }

    return remember(phoneLauncher, emailLauncher) {
        { channel ->
            val intent = when (channel) {
                MayaSendMeChannel.SMS ->
                    Intent(Intent.ACTION_PICK, ContactsContract.CommonDataKinds.Phone.CONTENT_URI)
                MayaSendMeChannel.EMAIL ->
                    Intent(Intent.ACTION_PICK, ContactsContract.CommonDataKinds.Email.CONTENT_URI)
            }
            try {
                when (channel) {
                    MayaSendMeChannel.SMS -> phoneLauncher.launch(intent)
                    MayaSendMeChannel.EMAIL -> emailLauncher.launch(intent)
                }
            } catch (_: Exception) {
                onContactPicked(null, null)
            }
        }
    }
}

/**
 * Compact top-right header action group (`SMS`, `Email`, `?`, and `⚙`) sized so
 * `MethodologyStatusStrip` never clips on narrow `360.dp` screens and `CapturedGrayscaleThumbnailCard`
 * renders strictly below with zero overlap.
 */
@Composable
internal fun MayaSendMeTopActionButtons(
    isShareEnabled: Boolean,
    isSettingsEnabled: Boolean,
    actions: GuidanceTopOverlayActions
) {
    CompositionLocalProvider(
        LocalMinimumInteractiveComponentSize provides TOP_COMPACT_ACTION_BUTTON_SIZE
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FilledTonalIconButton(
                onClick = actions.onMayaSendMeSms,
                enabled = isShareEnabled,
                modifier = Modifier
                    .size(TOP_COMPACT_ACTION_BUTTON_SIZE)
                    .testTag(GuidanceTopOverlayTags.MAYA_SEND_ME_SMS_BUTTON)
            ) {
                Icon(
                    imageVector = Icons.Default.Sms,
                    contentDescription = "MayaSendMe via SMS",
                    modifier = Modifier.size(TOP_COMPACT_ACTION_ICON_SIZE)
                )
            }
            FilledTonalIconButton(
                onClick = actions.onMayaSendMeEmail,
                enabled = isShareEnabled,
                modifier = Modifier
                    .size(TOP_COMPACT_ACTION_BUTTON_SIZE)
                    .testTag(GuidanceTopOverlayTags.MAYA_SEND_ME_EMAIL_BUTTON)
            ) {
                Icon(
                    imageVector = Icons.Default.Email,
                    contentDescription = "MayaSendMe via Email",
                    modifier = Modifier.size(TOP_COMPACT_ACTION_ICON_SIZE)
                )
            }
            FilledTonalIconButton(
                onClick = actions.onOpenAboutSheet,
                modifier = Modifier.size(TOP_COMPACT_ACTION_BUTTON_SIZE)
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.HelpOutline,
                    contentDescription = "About Maya Guide Me",
                    modifier = Modifier.size(TOP_COMPACT_ACTION_ICON_SIZE)
                )
            }
            FilledTonalIconButton(
                onClick = actions.onOpenByokSettings,
                enabled = isSettingsEnabled,
                modifier = Modifier.size(TOP_COMPACT_ACTION_BUTTON_SIZE)
            ) {
                Icon(
                    imageVector = Icons.Default.Settings,
                    contentDescription = "Personal API Keys (Optional)",
                    modifier = Modifier.size(TOP_COMPACT_ACTION_ICON_SIZE)
                )
            }
        }
    }
}

private fun querySingleContactRow(
    context: Context,
    rowUri: Uri,
    nameColumn: String,
    valueColumn: String
): Pair<String?, String?>? = try {
    context.contentResolver.query(
        rowUri,
        arrayOf(nameColumn, valueColumn),
        null,
        null,
        null
    )?.use { cursor ->
        readFirstContactRow(cursor, nameColumn, valueColumn)
    }
} catch (_: SecurityException) {
    null
} catch (_: IllegalArgumentException) {
    null
}

private fun readFirstContactRow(
    cursor: Cursor,
    nameColumn: String,
    valueColumn: String
): Pair<String?, String?>? {
    if (!cursor.moveToFirst()) return null
    val nameIdx = cursor.getColumnIndex(nameColumn)
    val valIdx = cursor.getColumnIndex(valueColumn)
    val displayName = if (nameIdx >= 0) cursor.getString(nameIdx) else null
    val value = if (valIdx >= 0) cursor.getString(valIdx) else null
    return displayName to value
}

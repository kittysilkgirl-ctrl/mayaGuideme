package maya.ui.notes

import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddPhotoAlternate
import androidx.compose.material.icons.filled.BrokenImage
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.io.IOException
import maya.domain.notes.MediaAttachmentRef
import maya.domain.notes.NoteEntry

private val ATTACHMENT_PREVIEW_SIZE = 72.dp
private val SMALL_ICON_SIZE = 18.dp
private const val MIME_TYPE_IMAGE_WILDCARD = "image/*"

/**
 * Semantic Compose test tags for [NotesScreen].
 */
object NotesScreenTags {
    const val SCREEN = "notes_screen"
    const val LOCKED_GATE = "notes_locked_gate"
    const val NOTE_INPUT = "notes_draft_input"
    const val SPATIAL_STAMP_CHIP = "notes_spatial_stamp_chip"
    const val ATTACH_IMAGE_BUTTON = "notes_attach_image_button"
    const val SAVE_BUTTON = "notes_save_button"
    const val VALIDATION_HINT = "notes_validation_hint"
    const val DELETE_NOTE_PREFIX = "notes_delete_"
    const val MEDIA_UNAVAILABLE_PREFIX = "notes_media_unavailable_"
    const val VIEW_MODE_GROUPED_CHIP = "notes_view_mode_grouped"
    const val VIEW_MODE_ALL_CHIP = "notes_view_mode_all"
    const val GEO_GROUP_HEADER_PREFIX = "notes_geo_group_"
}

/**
 * Action callbacks for [NotesScreen] keeping parameter count compact under UDF.
 */
data class NotesScreenCallbacks(
    val onClose: () -> Unit,
    val onDraftTextChanged: (String) -> Unit,
    val onToggleSpatialStamp: (Boolean) -> Unit,
    val onToggleGroupByLocation: (Boolean) -> Unit = {},
    val onAttachImageBytes: (ByteArray, String) -> Unit,
    val onRemovePendingAttachment: (String) -> Unit,
    val onSaveNote: () -> Unit,
    val onDeleteNote: (String) -> Unit,
    val onLoadMedia: (String, String) -> Unit
)

/**
 * 100% on-device encrypted notes and encrypted local media screen (`NOTE-01`..`NOTE-07`).
 */
@Composable
fun NotesScreen(
    uiState: NotesUiState,
    callbacks: NotesScreenCallbacks,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val imagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        val picked = uri?.let { readPickedImageAttachment(context, it) }
        if (picked != null) {
            callbacks.onAttachImageBytes(picked.first, picked.second)
        }
    }

    Surface(
        modifier = modifier
            .fillMaxSize()
            .testTag(NotesScreenTags.SCREEN),
        color = MaterialTheme.colorScheme.background
    ) {
        if (!uiState.consentGranted) {
            NotesConsentLockedView(onClose = callbacks.onClose)
        } else {
            NotesContentBody(
                uiState = uiState,
                callbacks = callbacks,
                onPickImage = { imagePickerLauncher.launch(MIME_TYPE_IMAGE_WILDCARD) }
            )
        }
    }
}

private fun readPickedImageAttachment(
    context: android.content.Context,
    uri: Uri
): Pair<ByteArray, String>? {
    val mimeType = context.contentResolver.getType(uri)
        ?: MediaAttachmentRef.DEFAULT_IMAGE_MIME_TYPE
    val bytes = try {
        context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }
    return bytes?.takeIf { it.isNotEmpty() }?.let { it to mimeType }
}

@Composable
private fun NotesConsentLockedView(onClose: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .padding(24.dp)
            .testTag(NotesScreenTags.LOCKED_GATE),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(Icons.Default.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            Text(
                text = "Accept onboarding consent before using local encrypted notes.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            OutlinedButton(onClick = onClose) { Text("Close") }
        }
    }
}

@Composable
private fun NotesContentBody(
    uiState: NotesUiState,
    callbacks: NotesScreenCallbacks,
    onPickImage: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        NotesTopHeader(onClose = callbacks.onClose)
        NoteComposerCard(uiState = uiState, callbacks = callbacks, onPickImage = onPickImage)

        if (uiState.quarantinedCount > 0) {
            Text(
                text = "${uiState.quarantinedCount} unreadable local item(s) isolated safely.",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.secondary
            )
        }

        if (uiState.notes.isEmpty() && !uiState.isLoading) {
            Text(
                text = "No local notes saved yet.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.secondary
            )
        } else {
            NotesGroupedComponents.ViewModeBar(
                groupByLocation = uiState.groupByLocation,
                groupCount = uiState.groupedNotes.size,
                totalNoteCount = uiState.notes.size,
                onToggleGroupByLocation = callbacks.onToggleGroupByLocation
            )
            NotesGroupedComponents.NotesList(
                uiState = uiState,
                modifier = Modifier.weight(1f)
            ) { note ->
                SavedNoteCard(
                    note = note,
                    mediaDisplayStates = uiState.mediaDisplayStates,
                    onDelete = { callbacks.onDeleteNote(note.id) },
                    onLoadMedia = callbacks.onLoadMedia
                )
            }
        }
    }
}

@Composable
private fun NotesTopHeader(onClose: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Encrypted Local Notes",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onBackground
            )
            Text(
                text = "Stored only on this device · Zero cloud sync",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.secondary
            )
        }
        IconButton(onClick = onClose) {
            Icon(Icons.Default.Close, contentDescription = "Close local notes")
        }
    }
}

@Composable
private fun NoteComposerCard(
    uiState: NotesUiState,
    callbacks: NotesScreenCallbacks,
    onPickImage: () -> Unit
) {
    val composerGeoLabel = NotesGroupedComponents.formatGeoLabel(
        spatialStamp = uiState.currentSpatialStamp,
        geoRef = uiState.currentGeoRef
    )
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 4.dp)
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = uiState.draftText,
                onValueChange = callbacks.onDraftTextChanged,
                label = { Text("Field note") },
                minLines = 2,
                maxLines = 5,
                modifier = Modifier.fillMaxWidth().testTag(NotesScreenTags.NOTE_INPUT)
            )
            composerGeoLabel?.let { stamp ->
                FilterChip(
                    selected = uiState.includeSpatialStamp,
                    onClick = { callbacks.onToggleSpatialStamp(!uiState.includeSpatialStamp) },
                    label = { Text("Geo-ref: $stamp") },
                    modifier = Modifier.testTag(NotesScreenTags.SPATIAL_STAMP_CHIP)
                )
            }
            if (uiState.pendingAttachments.isNotEmpty()) {
                NotesScreenSupport.PendingAttachmentsRow(
                    attachments = uiState.pendingAttachments,
                    mediaDisplayStates = uiState.mediaDisplayStates,
                    onRemove = callbacks.onRemovePendingAttachment
                )
            }
            uiState.validationHint?.let { hint ->
                Text(
                    text = hint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag(NotesScreenTags.VALIDATION_HINT)
                )
            }
            uiState.statusNotice?.let { notice ->
                Text(
                    text = notice,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.secondary
                )
            }
            NotesScreenSupport.ComposerActionButtons(
                isSaving = uiState.isSaving,
                onPickImage = onPickImage,
                onSaveNote = callbacks.onSaveNote
            )
        }
    }
}

@Composable
private fun SavedNoteCard(
    note: NoteEntry,
    mediaDisplayStates: Map<String, NoteMediaDisplayState>,
    onDelete: () -> Unit,
    onLoadMedia: (String, String) -> Unit
) {
    val timestampLabel = remember(note.updatedAtEpochMs) {
        NotesGroupedComponents.formatNoteTimestamp(note.updatedAtEpochMs)
    }
    val geoRefLabel = remember(note.spatialStamp, note.geoRef) {
        NotesGroupedComponents.formatGeoLabel(note.spatialStamp, note.geoRef)
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = timestampLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.secondary
                )
                IconButton(
                    onClick = onDelete,
                    modifier = Modifier.testTag("${NotesScreenTags.DELETE_NOTE_PREFIX}${note.id}")
                ) {
                    Icon(Icons.Default.Delete, contentDescription = "Delete note")
                }
            }
            if (note.text.isNotBlank()) {
                Text(
                    text = note.text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            geoRefLabel?.let { label ->
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            if (note.mediaAttachments.isNotEmpty()) {
                NotesScreenSupport.SavedAttachmentsRow(
                    attachments = note.mediaAttachments,
                    mediaDisplayStates = mediaDisplayStates,
                    onLoadMedia = onLoadMedia
                )
            }
        }
    }
}

private object NotesScreenSupport {
    @Composable
    fun ComposerActionButtons(
        isSaving: Boolean,
        onPickImage: () -> Unit,
        onSaveNote: () -> Unit
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedButton(
                onClick = onPickImage,
                modifier = Modifier.testTag(NotesScreenTags.ATTACH_IMAGE_BUTTON)
            ) {
                Icon(
                    imageVector = Icons.Default.AddPhotoAlternate,
                    contentDescription = null,
                    modifier = Modifier.size(SMALL_ICON_SIZE).padding(end = 4.dp)
                )
                Text("Attach Photo")
            }
            Button(
                onClick = onSaveNote,
                enabled = !isSaving,
                modifier = Modifier.testTag(NotesScreenTags.SAVE_BUTTON)
            ) {
                Text("Save Note")
            }
        }
    }

    @Composable
    fun PendingAttachmentsRow(
        attachments: List<MediaAttachmentRef>,
        mediaDisplayStates: Map<String, NoteMediaDisplayState>,
        onRemove: (String) -> Unit
    ) {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(items = attachments, key = { it.mediaId }) { ref ->
                Box(modifier = Modifier.size(ATTACHMENT_PREVIEW_SIZE)) {
                    EncryptedAttachmentThumbnail(
                        mediaId = ref.mediaId,
                        displayState = mediaDisplayStates[ref.mediaId] ?: NoteMediaDisplayState.Unavailable()
                    )
                    IconButton(
                        onClick = { onRemove(ref.mediaId) },
                        modifier = Modifier.align(Alignment.TopEnd).size(24.dp)
                    ) {
                        Icon(Icons.Default.Close, contentDescription = "Remove attachment")
                    }
                }
            }
        }
    }

    @Composable
    fun SavedAttachmentsRow(
        attachments: List<MediaAttachmentRef>,
        mediaDisplayStates: Map<String, NoteMediaDisplayState>,
        onLoadMedia: (String, String) -> Unit
    ) {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(items = attachments, key = { it.mediaId }) { ref ->
                LaunchedEffect(ref.mediaId) {
                    onLoadMedia(ref.mediaId, ref.mimeType)
                }
                EncryptedAttachmentThumbnail(
                    mediaId = ref.mediaId,
                    displayState = mediaDisplayStates[ref.mediaId] ?: NoteMediaDisplayState.Loading
                )
            }
        }
    }

    @Composable
    fun EncryptedAttachmentThumbnail(
        mediaId: String,
        displayState: NoteMediaDisplayState
    ) {
        Surface(
            modifier = Modifier.size(ATTACHMENT_PREVIEW_SIZE),
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.background
        ) {
            Box(contentAlignment = Alignment.Center) {
                when (displayState) {
                    NoteMediaDisplayState.Loading -> CircularProgressIndicator(modifier = Modifier.size(24.dp))
                    is NoteMediaDisplayState.Loaded -> {
                        val bitmap = remember(displayState.bytes) {
                            BitmapFactory.decodeByteArray(displayState.bytes, 0, displayState.bytes.size)
                        }
                        if (bitmap != null) {
                            Image(
                                bitmap = bitmap.asImageBitmap(),
                                contentDescription = "Encrypted attachment",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            UnavailablePlaceholder(mediaId, NoteMediaDisplayState.UNAVAILABLE_LABEL)
                        }
                    }
                    is NoteMediaDisplayState.Unavailable ->
                        UnavailablePlaceholder(mediaId, displayState.message)
                }
            }
        }
    }

    @Composable
    private fun UnavailablePlaceholder(mediaId: String, label: String) {
        Column(
            modifier = Modifier
                .padding(4.dp)
                .testTag("${NotesScreenTags.MEDIA_UNAVAILABLE_PREFIX}$mediaId"),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Icon(
                imageVector = Icons.Default.BrokenImage,
                contentDescription = label,
                tint = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.size(SMALL_ICON_SIZE)
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.secondary
            )
        }
    }
}

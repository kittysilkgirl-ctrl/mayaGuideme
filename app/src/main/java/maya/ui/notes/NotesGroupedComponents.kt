package maya.ui.notes

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.LocationOff
import androidx.compose.material.icons.filled.Place
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import maya.domain.notes.NoteEntry
import maya.domain.notes.NoteGeoGroup
import maya.domain.notes.NoteGeoRef

/**
 * Modular Compose UI helpers for viewing all encrypted local notes with timestamps and
 * 20 m geo-referenced proximity grouping.
 */
internal object NotesGroupedComponents {

    private val HEADER_ICON_SIZE = 20.dp
    private const val TIMESTAMP_PATTERN = "dd MMM yyyy · HH:mm"

    fun formatNoteTimestamp(epochMs: Long): String =
        SimpleDateFormat(TIMESTAMP_PATTERN, Locale.getDefault()).format(Date(epochMs))

    fun formatGeoLabel(spatialStamp: String?, geoRef: NoteGeoRef?): String? =
        listOfNotNull(spatialStamp, geoRef?.formattedLatLon())
            .distinct()
            .joinToString(" · ")
            .takeIf { it.isNotBlank() }

    @Composable
    fun ViewModeBar(
        groupByLocation: Boolean,
        groupCount: Int,
        totalNoteCount: Int,
        onToggleGroupByLocation: (Boolean) -> Unit
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FilterChip(
                selected = groupByLocation,
                onClick = { onToggleGroupByLocation(true) },
                label = { Text("By Geo-Ref (20m) · $groupCount") },
                modifier = Modifier.testTag(NotesScreenTags.VIEW_MODE_GROUPED_CHIP)
            )
            FilterChip(
                selected = !groupByLocation,
                onClick = { onToggleGroupByLocation(false) },
                label = { Text("All Notes · $totalNoteCount") },
                modifier = Modifier.testTag(NotesScreenTags.VIEW_MODE_ALL_CHIP)
            )
        }
    }

    @Composable
    fun NotesList(
        uiState: NotesUiState,
        modifier: Modifier = Modifier,
        noteCard: @Composable (NoteEntry) -> Unit
    ) {
        val collapsedGroups = remember { mutableStateMapOf<String, Boolean>() }
        LazyColumn(
            modifier = modifier,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (uiState.groupByLocation) {
                uiState.groupedNotes.forEach { group ->
                    val isExpanded = collapsedGroups[group.groupId] != true
                    item(key = "header_${group.groupId}") {
                        GeoGroupHeaderCard(
                            group = group,
                            isExpanded = isExpanded,
                            onToggleExpand = {
                                collapsedGroups[group.groupId] = isExpanded
                            }
                        )
                    }
                    if (isExpanded) {
                        items(items = group.notes, key = { it.id }) { note ->
                            noteCard(note)
                        }
                    }
                }
            } else {
                items(items = uiState.notes, key = { it.id }) { note ->
                    noteCard(note)
                }
            }
        }
    }

    @Composable
    fun GeoGroupHeaderCard(
        group: NoteGeoGroup,
        isExpanded: Boolean,
        onToggleExpand: () -> Unit
    ) {
        val countText = if (group.notes.size == 1) "1 note" else "${group.notes.size} notes"
        val coordsText = group.anchorGeoRef?.formattedLatLon()
        val subtitle = if (coordsText != null) {
            "$coordsText · ≤ ${group.radiusMeters.roundToInt()} m · $countText"
        } else {
            "No coordinates · $countText"
        }
        val latestTimeLabel = remember(group.latestUpdatedAtEpochMs) {
            formatNoteTimestamp(group.latestUpdatedAtEpochMs)
        }
        val pinIcon = if (group.anchorGeoRef != null) Icons.Default.Place else Icons.Default.LocationOff
        val arrowIcon = if (isExpanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown
        val arrowDesc = if (isExpanded) "Collapse group" else "Expand group"

        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("${NotesScreenTags.GEO_GROUP_HEADER_PREFIX}${group.groupId}")
                .clickable(onClick = onToggleExpand),
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceVariant,
            tonalElevation = 2.dp
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = pinIcon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(HEADER_ICON_SIZE)
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = group.label,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "Latest: $latestTimeLabel",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                }
                Icon(arrowIcon, contentDescription = arrowDesc, tint = MaterialTheme.colorScheme.secondary)
            }
        }
    }
}

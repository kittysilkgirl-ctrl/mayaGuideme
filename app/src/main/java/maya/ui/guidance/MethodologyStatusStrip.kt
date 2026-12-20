package maya.ui.guidance

import android.util.TypedValue
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private const val TARGET_STRIP_HEIGHT_MM = 3.0f
private const val MIN_STRIP_HEIGHT_DP = 11
private const val MAX_STRIP_HEIGHT_DP = 22
private const val STRIP_CORNER_RADIUS_DP = 6
private const val STRIP_HORIZONTAL_PAD_DP = 7
private const val TILE_SPACING_DP = 6
private const val DOT_LABEL_SPACING_DP = 3
private const val STATUS_DOT_SIZE_DP = 5
private const val LABEL_FONT_SIZE_SP = 9
private const val LABEL_LINE_HEIGHT_SP = 10

private const val OBSIDIAN_PILL_HEX = 0xEB121218
private const val HEALTH_ACTIVE_HEX = 0xFF4CAF50
private const val HEALTH_STANDBY_HEX = 0xFFFFB300
private const val HEALTH_INACTIVE_HEX = 0xFF6E6E80
private const val LABEL_TEXT_HEX = 0xFFF2F2F7

private val TILE_TEXT_STYLE = TextStyle(
    color = Color(LABEL_TEXT_HEX),
    fontSize = LABEL_FONT_SIZE_SP.sp,
    lineHeight = LABEL_LINE_HEIGHT_SP.sp,
    fontWeight = FontWeight.SemiBold,
    platformStyle = PlatformTextStyle(includeFontPadding = false)
)

/**
 * Stateless `3.0mm` (`~18.9dp`) obsidian telemetry & methodology status strip for Maya Guide Me.
 *
 * Displays truthful, freshness-aware subsystem health dots (`GPS`, `IMU`, `OSM`, `VIS`, `W3W`)
 * above the location readout card and merges descendants into a single descriptive TalkBack label.
 */
@Composable
fun MethodologyStatusStrip(
    tiles: List<MethodologyTileState>,
    modifier: Modifier = Modifier
) {
    val stripHeight = rememberPhysicalStripHeight()
    val talkBackSummary = remember(tiles) { buildTalkBackDescription(tiles) }

    Row(
        modifier = modifier
            .height(stripHeight)
            .background(
                color = Color(OBSIDIAN_PILL_HEX),
                shape = RoundedCornerShape(STRIP_CORNER_RADIUS_DP.dp)
            )
            .padding(horizontal = STRIP_HORIZONTAL_PAD_DP.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = talkBackSummary
            },
        horizontalArrangement = Arrangement.spacedBy(TILE_SPACING_DP.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        for (tile in tiles) {
            MethodologyTileChip(tile = tile)
        }
    }
}

@Composable
private fun MethodologyTileChip(tile: MethodologyTileState) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(DOT_LABEL_SPACING_DP.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(STATUS_DOT_SIZE_DP.dp)
                .background(color = dotColorFor(tile.health), shape = CircleShape)
        )
        Text(
            text = tile.id.name,
            style = TILE_TEXT_STYLE,
            maxLines = 1,
            softWrap = false
        )
    }
}

@Composable
private fun rememberPhysicalStripHeight(): Dp {
    val context = LocalContext.current
    val density = LocalDensity.current
    return remember(context, density) {
        val physicalPx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_MM,
            TARGET_STRIP_HEIGHT_MM,
            context.resources.displayMetrics
        )
        with(density) { physicalPx.toDp() }
            .coerceIn(MIN_STRIP_HEIGHT_DP.dp, MAX_STRIP_HEIGHT_DP.dp)
    }
}

private fun dotColorFor(health: MethodologyHealth): Color = when (health) {
    MethodologyHealth.ACTIVE -> Color(HEALTH_ACTIVE_HEX)
    MethodologyHealth.STANDBY_OR_FALLBACK -> Color(HEALTH_STANDBY_HEX)
    MethodologyHealth.INACTIVE -> Color(HEALTH_INACTIVE_HEX)
}

internal fun buildTalkBackDescription(tiles: List<MethodologyTileState>): String {
    val parts = tiles.map(::describeTileForTalkBack)
    return "Maya Guide Me subsystem status: ${parts.joinToString(", ")}"
}

private fun describeTileForTalkBack(tile: MethodologyTileState): String = when (tile.id) {
    MethodologyTileId.VIS -> when (tile.health) {
        MethodologyHealth.ACTIVE -> "VIS visual frame submitted"
        MethodologyHealth.STANDBY_OR_FALLBACK -> "VIS camera standby"
        MethodologyHealth.INACTIVE -> "VIS inactive"
    }
    MethodologyTileId.GPS -> "GPS ${describeGenericHealth(tile.health)}"
    MethodologyTileId.IMU -> "IMU ${describeGenericHealth(tile.health)}"
    MethodologyTileId.OSM -> "OSM ${describeGenericHealth(tile.health)}"
    MethodologyTileId.W3W -> "what3words ${describeGenericHealth(tile.health)}"
}

private fun describeGenericHealth(health: MethodologyHealth): String = when (health) {
    MethodologyHealth.ACTIVE -> "active"
    MethodologyHealth.STANDBY_OR_FALLBACK -> "standby or fallback"
    MethodologyHealth.INACTIVE -> "inactive"
}

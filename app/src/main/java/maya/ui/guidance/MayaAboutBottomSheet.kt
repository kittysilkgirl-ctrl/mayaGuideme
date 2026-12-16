package maya.ui.guidance

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import maya.BuildConfig
import maya.R

private const val PURE_BLACK_HEX = 0xFF000000
private const val PURE_WHITE_HEX = 0xFFFFFFFF
private const val MUTED_WHITE_HEX = 0xFFB8B8C8
private const val ACCENT_PINK_HEX = 0xFFF48FB1

private const val BUTTERFLY_IMAGE_SIZE_DP = 148
private const val BUTTERFLY_CORNER_DP = 16
private const val SHEET_HORIZONTAL_PAD_DP = 24
private const val SHEET_VERTICAL_PAD_DP = 12
private const val SECTION_SPACING_DP = 10
private const val CLOSE_TOP_SPACER_DP = 16

/**
 * Verifiable About & Privacy disclosure copy constants (`rc2-gold-review-hardening` Scenarios 4 & 5).
 */
object MayaAboutCopy {
    const val METHODOLOGY_SUMMARY =
        "Take your time. Spatial grounding blends local GPS, IMU compass heading, OpenStreetMap " +
            "forward-cone landmarks, optional 768px high-pass visual frames, and optional " +
            "what3words 3-word enrichment with automatic local sensor fallback."
    const val PRIVACY_AND_STORAGE_DISCLOSURE =
        "Privacy & storage: Raw colour photos are never stored or uploaded. During optional cloud " +
            "spatial checks, only an ephemeral 768px black-and-white high-pass edge frame, " +
            "coordinates, and compass bearing are sent over HTTPS. maya-spatial-edge does not write " +
            "user frames or coordinates to a database; standard infrastructure request logs, " +
            "third-party API processing (Gemini, what3words, Overpass) during cloud checks, OS crash " +
            "telemetry, and local on-device OpenStreetMap tile caches apply."
    const val SAFETY_BOUNDARY =
        "Non-emergency boundary: Maya Guide Me is a supplementary orientation aid, not an emergency " +
            "or life-safety service. Always contact local emergency services directly in an emergency."
}

/**
 * Pure-black (`#000000`) Material 3 methodology, privacy disclosure, attribution, and credits
 * modal bottom sheet for Maya Guide Me.
 *
 * Supports swipe-down dismissal, system Back dismissal, and an explicit pinned **Close** CTA
 * above [Modifier.navigationBarsPadding].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MayaAboutBottomSheet(
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = Color(PURE_BLACK_HEX),
        contentColor = Color(PURE_WHITE_HEX)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(
                    horizontal = SHEET_HORIZONTAL_PAD_DP.dp,
                    vertical = SHEET_VERTICAL_PAD_DP.dp
                ),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            AboutSheetScrollableBody(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState())
            )
            Spacer(modifier = Modifier.height(CLOSE_TOP_SPACER_DP.dp))
            Button(
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(text = "Close")
            }
        }
    }
}

@Composable
private fun AboutSheetScrollableBody(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(SECTION_SPACING_DP.dp)
    ) {
        AboutSheetEmblemHeader()
        Text(
            text = MayaAboutCopy.METHODOLOGY_SUMMARY,
            style = MaterialTheme.typography.bodyMedium,
            color = Color(PURE_WHITE_HEX),
            textAlign = TextAlign.Center
        )
        Text(
            text = MayaAboutCopy.PRIVACY_AND_STORAGE_DISCLOSURE,
            style = MaterialTheme.typography.bodySmall,
            color = Color(MUTED_WHITE_HEX),
            textAlign = TextAlign.Center
        )
        Text(
            text = MayaAboutCopy.SAFETY_BOUNDARY,
            style = MaterialTheme.typography.bodySmall,
            color = Color(MUTED_WHITE_HEX),
            textAlign = TextAlign.Center
        )
        Text(
            text = "Status strip legend: green = active fresh fix (< 2 min), " +
                "amber = standby or local fallback, grey = inactive.",
            style = MaterialTheme.typography.bodySmall,
            color = Color(MUTED_WHITE_HEX),
            textAlign = TextAlign.Center
        )
        Text(
            text = "Map data © OpenStreetMap contributors",
            style = MaterialTheme.typography.bodySmall,
            color = Color(MUTED_WHITE_HEX),
            textAlign = TextAlign.Center
        )
        Text(
            text = "Version ${BuildConfig.VERSION_NAME}",
            style = MaterialTheme.typography.labelMedium,
            color = Color(MUTED_WHITE_HEX),
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun AboutSheetEmblemHeader() {
    Image(
        painter = painterResource(id = R.drawable.maya_luminous_butterfly),
        contentDescription = "Maya Guide Me luminous butterfly emblem",
        contentScale = ContentScale.Crop,
        modifier = Modifier
            .size(BUTTERFLY_IMAGE_SIZE_DP.dp)
            .clip(RoundedCornerShape(BUTTERFLY_CORNER_DP.dp))
    )
    Text(
        text = "Maya Guide Me",
        style = MaterialTheme.typography.headlineSmall,
        fontWeight = FontWeight.Bold,
        color = Color(PURE_WHITE_HEX),
        textAlign = TextAlign.Center
    )
    Text(
        text = "Three Sisters · Created by Skye Chloe Martin",
        style = MaterialTheme.typography.titleSmall,
        color = Color(ACCENT_PINK_HEX),
        textAlign = TextAlign.Center
    )
}

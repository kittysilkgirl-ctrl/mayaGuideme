package maya.ui.guidance

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlin.math.abs
import maya.domain.model.ResolutionSource
import maya.domain.model.ResolvedLocation
import maya.domain.reconcile.ComparableWaypoint
import maya.domain.reconcile.LocationSource
import maya.ui.theme.MayaTheme
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented Jetpack Compose UI test for [GuidanceTopOverlay] mapped 1:1 to
 * `.okf/requirements/rc3-thumbnail-and-warmup-polish.yaml` Scenarios 1 & 2:
 * - Verifies `captured_grayscale_thumbnail` renders at `100.dp x 100.dp` cleanly below the
 *   top-right `?` (`About Maya Guide Me`) and `⚙` (`Personal API Keys (Optional)`) button row.
 * - Asserts zero bounding-box overlap between `captured_grayscale_thumbnail` and `?`, `⚙`,
 *   `MethodologyStatusStrip`, or `LocationReadoutCard`.
 * - Asserts `LocationReadoutCard` spans full overlay width (zero `~112.dp` horizontal squeeze).
 */
@RunWith(AndroidJUnit4::class)
class GuidanceTopOverlayComposeTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun topRightThumbnailRendersBelowActionButtonsWithZeroOverlapOrHorizontalSqueeze() {
        val state = sampleOverlayState(source = LocationSource.HOSTED_RECONCILED)

        composeRule.setContent {
            MayaTheme {
                Box(
                    modifier = Modifier
                        .width(360.dp)
                        .padding(16.dp)
                ) {
                    GuidanceTopOverlay(
                        uiState = state,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }

        val smsNode = composeRule.onNodeWithTag(GuidanceTopOverlayTags.MAYA_SEND_ME_SMS_BUTTON)
            .assertIsDisplayed()
        val emailNode = composeRule.onNodeWithTag(GuidanceTopOverlayTags.MAYA_SEND_ME_EMAIL_BUTTON)
            .assertIsDisplayed()
        composeRule.onNodeWithContentDescription("MayaSendMe via SMS").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("MayaSendMe via Email").assertIsDisplayed()
        val aboutNode = composeRule.onNodeWithContentDescription("About Maya Guide Me")
            .assertIsDisplayed()
        val settingsNode = composeRule.onNodeWithContentDescription("Personal API Keys (Optional)")
            .assertIsDisplayed()
        val stripNode = composeRule.onNodeWithTag(GuidanceTopOverlayTags.METHODOLOGY_STRIP)
            .assertIsDisplayed()
        val headerRowNode = composeRule.onNodeWithTag(GuidanceTopOverlayTags.HEADER_ROW)
            .assertIsDisplayed()
        val thumbNode = composeRule.onNodeWithTag(GuidanceTopOverlayTags.CAPTURED_THUMBNAIL)
            .assertIsDisplayed()
        val readoutNode = composeRule.onNodeWithTag(GuidanceTopOverlayTags.LOCATION_READOUT_CARD)
            .assertIsDisplayed()

        val smsBounds = smsNode.fetchSemanticsNode().boundsInRoot
        val emailBounds = emailNode.fetchSemanticsNode().boundsInRoot
        val aboutBounds = aboutNode.fetchSemanticsNode().boundsInRoot
        val settingsBounds = settingsNode.fetchSemanticsNode().boundsInRoot
        val stripBounds = stripNode.fetchSemanticsNode().boundsInRoot
        val headerRowBounds = headerRowNode.fetchSemanticsNode().boundsInRoot
        val thumbBounds = thumbNode.fetchSemanticsNode().boundsInRoot
        val readoutBounds = readoutNode.fetchSemanticsNode().boundsInRoot

        val expected100Px = with(composeRule.density) { 100.dp.toPx() }
        val sizeTolerancePx = with(composeRule.density) { 2.dp.toPx() }
        assertTrue(abs(thumbBounds.width - expected100Px) <= sizeTolerancePx)
        assertTrue(abs(thumbBounds.height - expected100Px) <= sizeTolerancePx)

        // All 4 top-right buttons sit strictly right of MethodologyStatusStrip with zero overlap
        val buttonBoundsList = listOf(smsBounds, emailBounds, aboutBounds, settingsBounds)
        for (buttonBounds in buttonBoundsList) {
            assertFalse(hasInteriorOverlap(stripBounds, buttonBounds))
            assertFalse(hasInteriorOverlap(thumbBounds, buttonBounds))
        }

        // Thumbnail sits strictly below all 4 top-right buttons with zero overlap
        val lowestButtonBottom = buttonBoundsList.maxOf { it.bottom }
        assertTrue(thumbBounds.top >= lowestButtonBottom)
        assertFalse(hasInteriorOverlap(thumbBounds, stripBounds))
        assertFalse(hasInteriorOverlap(thumbBounds, readoutBounds))

        // LocationReadoutCard sits below the thumbnail at full overlay width (no ~112.dp squeeze)
        assertTrue(readoutBounds.top >= thumbBounds.bottom)
        assertTrue(abs(readoutBounds.width - headerRowBounds.width) <= sizeTolerancePx)
    }

    @Test
    fun thumbnailStaysDisplayedWithoutOverlapAlongsideLocalGpsFallbackCard() {
        val fallbackState = sampleOverlayState(source = LocationSource.RAW_GPS_FALLBACK)

        composeRule.setContent {
            MayaTheme {
                Box(
                    modifier = Modifier
                        .width(360.dp)
                        .padding(16.dp)
                ) {
                    GuidanceTopOverlay(
                        uiState = fallbackState,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }

        composeRule.onNodeWithText("Local GPS fallback", substring = true).assertIsDisplayed()
        val thumbBounds = composeRule.onNodeWithTag(GuidanceTopOverlayTags.CAPTURED_THUMBNAIL)
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot
        val readoutBounds = composeRule.onNodeWithTag(GuidanceTopOverlayTags.LOCATION_READOUT_CARD)
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot

        assertFalse(hasInteriorOverlap(thumbBounds, readoutBounds))
    }

    private fun hasInteriorOverlap(a: Rect, b: Rect): Boolean {
        return a.left < b.right &&
            a.right > b.left &&
            a.top < b.bottom &&
            a.bottom > b.top
    }

    private fun sampleOverlayState(source: LocationSource): GuidanceUiState {
        val isHosted = source == LocationSource.HOSTED_RECONCILED
        val waypoints = if (isHosted) {
            listOf(ComparableWaypoint("Radcliffe Camera", "historic", 51.7534, -1.2540, 18f, 128f))
        } else {
            emptyList()
        }
        val fix = maya.domain.reconcile.ReconciledFix(
            latitude = 51.75340,
            longitude = -1.25400,
            accuracyMeters = 4.2f,
            confidenceScore = if (isHosted) 0.92f else 0.0f,
            locationSource = source,
            comparableWaypoints = waypoints,
            streetAddress = if (isHosted) "Radcliffe Square, Oxford" else null,
            what3words = if (isHosted) "///filled.count.soap" else null
        )
        return GuidanceUiState(
            consentGranted = true,
            hasCameraPermission = true,
            hasLocationPermission = true,
            capturedThumbnail = GrayscaleThumbnail(
                widthPx = 100,
                heightPx = 100,
                argbPixels = IntArray(100 * 100) { 0xFF707070.toInt() }
            ),
            locationSource = source,
            reconciledFix = fix,
            resolvedLocation = ResolvedLocation(
                latitude = 51.75340,
                longitude = -1.25400,
                confidenceMeters = 4.2,
                latLonDisplay = "51.75340, -1.25400",
                streetAddress = if (isHosted) "Radcliffe Square, Oxford" else null,
                what3words = if (isHosted) "///filled.count.soap" else null,
                resolutionSource = if (isHosted) {
                    ResolutionSource.VISUAL_AND_TELEMETRY_FUSION
                } else {
                    ResolutionSource.GPS_ANCHORED
                }
            ),
            comparableWaypoints = waypoints
        )
    }
}

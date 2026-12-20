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
 * Instrumented Jetpack Compose UI test for [GuidanceTopOverlay] mapped 1:1 to:
 * - `.okf/requirements/rc3-thumbnail-and-warmup-polish.yaml` Scenarios 1 & 2
 * - `.okf/requirements/share-location-sms.yaml`, `share-location-mms.yaml`, and
 *   `share-location-email.yaml` (`DEC-009` / Spec `DEC-005` Section 2.A):
 *   Verifies `48.dp` **SMS**, **MMS**, and **Email** buttons sit on a dedicated right-aligned row
 *   beneath `?` and `⚙` with zero collision against `MethodologyStatusStrip` on `360.dp` screens,
 *   and are completely hidden when `consentGranted == false`.
 */
@RunWith(AndroidJUnit4::class)
class GuidanceTopOverlayComposeTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun topRightShareRowAndThumbnailRenderWithZeroOverlapOn360DpScreen() {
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

        val smsNode = composeRule.onNodeWithTag(GuidanceTopOverlayTags.HUD_SHARE_SMS_BUTTON)
            .assertIsDisplayed()
        val mmsNode = composeRule.onNodeWithTag(GuidanceTopOverlayTags.HUD_SHARE_MMS_BUTTON)
            .assertIsDisplayed()
        val emailNode = composeRule.onNodeWithTag(GuidanceTopOverlayTags.HUD_SHARE_EMAIL_BUTTON)
            .assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Share location text by SMS").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Share location and photos by MMS").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Share location and photos by Email").assertIsDisplayed()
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
        val mmsBounds = mmsNode.fetchSemanticsNode().boundsInRoot
        val emailBounds = emailNode.fetchSemanticsNode().boundsInRoot
        val aboutBounds = aboutNode.fetchSemanticsNode().boundsInRoot
        val settingsBounds = settingsNode.fetchSemanticsNode().boundsInRoot
        val stripBounds = stripNode.fetchSemanticsNode().boundsInRoot
        val headerRowBounds = headerRowNode.fetchSemanticsNode().boundsInRoot
        val thumbBounds = thumbNode.fetchSemanticsNode().boundsInRoot
        val readoutBounds = readoutNode.fetchSemanticsNode().boundsInRoot

        val min48Px = with(composeRule.density) { 48.dp.toPx() }
        val expected100Px = with(composeRule.density) { 100.dp.toPx() }
        val sizeTolerancePx = with(composeRule.density) { 2.dp.toPx() }

        for (shareBounds in listOf(smsBounds, mmsBounds, emailBounds)) {
            assertTrue(shareBounds.width + sizeTolerancePx >= min48Px)
            assertTrue(shareBounds.height + sizeTolerancePx >= min48Px)
            assertTrue(shareBounds.top >= aboutBounds.bottom)
        }

        assertTrue(abs(thumbBounds.width - expected100Px) <= sizeTolerancePx)
        assertTrue(abs(thumbBounds.height - expected100Px) <= sizeTolerancePx)

        val allButtons = listOf(aboutBounds, settingsBounds, smsBounds, mmsBounds, emailBounds)
        for (buttonBounds in allButtons) {
            assertFalse(hasInteriorOverlap(stripBounds, buttonBounds))
            assertFalse(hasInteriorOverlap(thumbBounds, buttonBounds))
        }

        val lowestButtonBottom = allButtons.maxOf { it.bottom }
        assertTrue(thumbBounds.top >= lowestButtonBottom)
        assertFalse(hasInteriorOverlap(thumbBounds, stripBounds))
        assertFalse(hasInteriorOverlap(thumbBounds, readoutBounds))

        assertTrue(readoutBounds.top >= thumbBounds.bottom)
        assertTrue(abs(readoutBounds.width - headerRowBounds.width) <= sizeTolerancePx)
    }

    @Test
    fun hudShareButtonsAreHiddenBeforeConsentIsGranted() {
        val unconsented = sampleOverlayState(source = LocationSource.RAW_GPS_FALLBACK)
            .copy(consentGranted = false)

        composeRule.setContent {
            MayaTheme {
                Box(modifier = Modifier.width(360.dp).padding(16.dp)) {
                    GuidanceTopOverlay(
                        uiState = unconsented,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }

        composeRule.onNodeWithTag(GuidanceTopOverlayTags.HUD_SHARE_ROW).assertDoesNotExist()
        composeRule.onNodeWithTag(GuidanceTopOverlayTags.HUD_SHARE_SMS_BUTTON).assertDoesNotExist()
        composeRule.onNodeWithTag(GuidanceTopOverlayTags.HUD_SHARE_MMS_BUTTON).assertDoesNotExist()
        composeRule.onNodeWithTag(GuidanceTopOverlayTags.HUD_SHARE_EMAIL_BUTTON).assertDoesNotExist()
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

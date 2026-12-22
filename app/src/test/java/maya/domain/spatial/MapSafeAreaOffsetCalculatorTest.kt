package maya.domain.spatial

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [MapSafeAreaOffsetCalculator] mapped 1:1 to
 * `okf/.okf/requirements/map-usability-and-accuracy-bounding-box.yaml` Scenarios MAP-01 & MAP-02.
 */
class MapSafeAreaOffsetCalculatorTest {

    @Test
    fun `calculateOffsetYPx shifts center downward when camera preview and expanded card push top overlay down`() {
        val screenHeight = 2400f
        val topWithPreview = 1020f
        val bottomOverlayTop = 1980f

        val offsetWithPreview = MapSafeAreaOffsetCalculator.calculateOffsetYPx(
            topOverlayBottomPx = topWithPreview,
            bottomOverlayTopPx = bottomOverlayTop,
            screenHeightPx = screenHeight
        )

        // Safe-area midpoint = (1020 + 1980) / 2 = 1500; screen midpoint = 1200 -> +300px
        assertEquals(300, offsetWithPreview)
    }

    @Test
    fun `calculateOffsetYPx decreases offset when camera preview is hidden or location card is collapsed`() {
        val screenHeight = 2400f
        val bottomOverlayTop = 1980f

        val offsetWithPreview = MapSafeAreaOffsetCalculator.calculateOffsetYPx(
            topOverlayBottomPx = 1020f,
            bottomOverlayTopPx = bottomOverlayTop,
            screenHeightPx = screenHeight
        )
        val offsetWithoutPreview = MapSafeAreaOffsetCalculator.calculateOffsetYPx(
            topOverlayBottomPx = 740f,
            bottomOverlayTopPx = bottomOverlayTop,
            screenHeightPx = screenHeight
        )
        val offsetCollapsedCard = MapSafeAreaOffsetCalculator.calculateOffsetYPx(
            topOverlayBottomPx = 300f,
            bottomOverlayTopPx = bottomOverlayTop,
            screenHeightPx = screenHeight
        )

        // Hidden preview: (740 + 1980)/2 - 1200 = 1360 - 1200 = +160px
        assertEquals(160, offsetWithoutPreview)
        // Collapsed card (no location card yet): (300 + 1980)/2 - 1200 = 1140 - 1200 = -60px
        assertEquals(-60, offsetCollapsedCard)
        assertTrue(offsetWithPreview > offsetWithoutPreview)
        assertTrue(offsetWithoutPreview > offsetCollapsedCard)
    }

    @Test
    fun `calculateOffsetYPx handles zero-height screen zero-height band and non-finite inputs safely`() {
        assertEquals(
            0,
            MapSafeAreaOffsetCalculator.calculateOffsetYPx(
                topOverlayBottomPx = 500f,
                bottomOverlayTopPx = 1800f,
                screenHeightPx = 0f
            )
        )
        assertEquals(
            0,
            MapSafeAreaOffsetCalculator.calculateOffsetYPx(
                topOverlayBottomPx = 500f,
                bottomOverlayTopPx = 1800f,
                screenHeightPx = -100f
            )
        )
        assertEquals(
            0,
            MapSafeAreaOffsetCalculator.calculateOffsetYPx(
                topOverlayBottomPx = Float.NaN,
                bottomOverlayTopPx = 1800f,
                screenHeightPx = 2400f
            )
        )
        assertEquals(
            0,
            MapSafeAreaOffsetCalculator.calculateOffsetYPx(
                topOverlayBottomPx = 500f,
                bottomOverlayTopPx = Float.POSITIVE_INFINITY,
                screenHeightPx = 2400f
            )
        )

        // Zero-height unobstructed band (topOverlayBottomPx == bottomOverlayTopPx)
        val zeroBandOffset = MapSafeAreaOffsetCalculator.calculateOffsetYPx(
            topOverlayBottomPx = 1400f,
            bottomOverlayTopPx = 1400f,
            screenHeightPx = 2400f
        )
        assertEquals(200, zeroBandOffset)
    }
}

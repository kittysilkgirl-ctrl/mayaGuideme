package maya.ui.guidance

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM 2D geometry unit tests for [WaypointLabelPlacer] verifying primary `'X'` marker
 * exclusion, 4-slot collision fallback (`ABOVE` -> `BELOW` -> `RIGHT` -> `LEFT`), and HUD bounds.
 */
class WaypointLabelPlacerTest {

    private val fullViewport = LabelViewportBounds(
        minX = 4f,
        minY = 132f,
        maxX = 1076f,
        maxY = 2264f
    )

    @Test
    fun `shifts ultra-close label above primary X exclusion box`() {
        val primary = PrimaryMarkerExclusion(
            centerX = 500f,
            centerY = 1000f,
            halfSizePx = 20f,
            aboveOffsetPx = 24f
        )
        val primaryBox = ScreenBox(480f, 980f, 520f, 1020f)
        val ultraCloseAnchor = WaypointLabelAnchor(
            dotX = 502f,
            dotY = 1004f,
            pillWidthPx = 120f,
            pillHeightPx = 24f,
            dotOffsetY = 12f
        )

        val placed = WaypointLabelPlacer.placeLabels(
            viewport = fullViewport,
            anchors = listOf(ultraCloseAnchor),
            clearancePx = 4f,
            primaryMarker = primary
        ).single()

        assertNotNull(placed)
        val box = requireNotNull(placed)
        assertFalse("Placed pill must not intersect primary X marker box", box.intersects(primaryBox))
        assertTrue("Expected pill bottom <= primaryY - 24", box.bottom <= 976f)
    }

    @Test
    fun `falls back from ABOVE to BELOW RIGHT or LEFT when nearby pins collide`() {
        val firstAnchor = WaypointLabelAnchor(
            dotX = 500f,
            dotY = 900f,
            pillWidthPx = 140f,
            pillHeightPx = 26f,
            dotOffsetY = 12f,
            dotOffsetX = 12f
        )
        val nearbySecondAnchor = WaypointLabelAnchor(
            dotX = 508f,
            dotY = 904f,
            pillWidthPx = 140f,
            pillHeightPx = 26f,
            dotOffsetY = 12f,
            dotOffsetX = 12f
        )

        val placements = WaypointLabelPlacer.placeLabels(
            viewport = fullViewport,
            anchors = listOf(firstAnchor, nearbySecondAnchor),
            clearancePx = 4f
        )

        val box1 = requireNotNull(placements[0])
        val box2 = requireNotNull(placements[1])
        assertFalse("Nearby labels must not overlap", box1.intersects(box2))
        // First uses ABOVE (bottom = 888f), second falls back to BELOW (top = 916f)
        assertTrue(box1.bottom <= 888f)
        assertTrue(box2.top >= 916f)
    }

    @Test
    fun `rejects placements intruding into top or bottom HUD zones and returns null when full`() {
        // Near top HUD boundary (minY = 132f): ABOVE would clip (< 132f), so placer must pick BELOW
        val topEdgeAnchor = WaypointLabelAnchor(
            dotX = 500f,
            dotY = 148f,
            pillWidthPx = 120f,
            pillHeightPx = 24f,
            dotOffsetY = 12f
        )
        val topPlaced = requireNotNull(
            WaypointLabelPlacer.placeLabels(
                viewport = fullViewport,
                anchors = listOf(topEdgeAnchor),
                clearancePx = 4f
            ).single()
        )
        assertTrue("Expected top >= viewport.minY (132f)", topPlaced.top >= fullViewport.minY)

        // Near bottom HUD boundary (maxY = 2264f) where BELOW clips (> 2264f), forcing ABOVE
        val bottomEdgeAnchor = WaypointLabelAnchor(
            dotX = 500f,
            dotY = 2258f,
            pillWidthPx = 120f,
            pillHeightPx = 24f,
            dotOffsetY = 12f
        )
        val bottomPlaced = requireNotNull(
            WaypointLabelPlacer.placeLabels(
                viewport = fullViewport,
                anchors = listOf(bottomEdgeAnchor),
                clearancePx = 4f
            ).single()
        )
        assertTrue("Expected bottom <= viewport.maxY (2264f)", bottomPlaced.bottom <= fullViewport.maxY)

        // 5 identical anchors stacked on the exact same pixel: 4 cardinal slots fill, 5th returns null
        val stacked = List(5) {
            WaypointLabelAnchor(
                dotX = 500f,
                dotY = 1200f,
                pillWidthPx = 130f,
                pillHeightPx = 28f,
                dotOffsetY = 20f,
                dotOffsetX = 12f
            )
        }
        val stackedResults = WaypointLabelPlacer.placeLabels(
            viewport = fullViewport,
            anchors = stacked,
            clearancePx = 4f
        )
        assertTrue(stackedResults.take(4).all { it != null })
        assertNull("5th stacked label must be culled when all 4 slots collide", stackedResults[4])
    }
}

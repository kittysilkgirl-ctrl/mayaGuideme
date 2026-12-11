package maya.ui.guidance

/**
 * Pure-Kotlin axis-aligned screen rectangle used for deterministic 2D label collision culling
 * in Maya Guide Me without requiring Android framework stubs in JVM unit tests.
 */
data class ScreenBox(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    fun intersects(other: ScreenBox): Boolean =
        left < other.right && right > other.left && top < other.bottom && bottom > other.top

    fun insetBy(margin: Float): ScreenBox =
        ScreenBox(left - margin, top - margin, right + margin, bottom + margin)
}

/**
 * HUD-safe screen viewport boundaries within which waypoint label pills must fit completely.
 */
data class LabelViewportBounds(
    val minX: Float,
    val minY: Float,
    val maxX: Float,
    val maxY: Float
)

/**
 * Exclusion zone around the primary Maya Guide Me `'X'` location marker.
 */
data class PrimaryMarkerExclusion(
    val centerX: Float,
    val centerY: Float,
    val halfSizePx: Float,
    val aboveOffsetPx: Float = halfSizePx * DEFAULT_PRIMARY_ABOVE_MULTIPLIER
)

/**
 * Projected screen anchor and measured pill dimensions for a single waypoint label candidate.
 */
data class WaypointLabelAnchor(
    val dotX: Float,
    val dotY: Float,
    val pillWidthPx: Float,
    val pillHeightPx: Float,
    val dotOffsetY: Float,
    val dotOffsetX: Float = dotOffsetY
)

private const val HALF_DIVISOR = 2f
private const val DEFAULT_PRIMARY_ABOVE_MULTIPLIER = 1.2f

/**
 * Pure-Kotlin 4-slot greedy label placer (`ABOVE` -> `BELOW` -> `RIGHT` -> `LEFT`) enforcing
 * primary `'X'` marker exclusion, inter-label clearance, and top/bottom HUD safe bounds.
 */
object WaypointLabelPlacer {

    /**
     * Computes non-overlapping [ScreenBox] placements for [anchors] (expected in ascending
     * distance order), returning `null` at any index where all 4 candidate slots collide
     * or clip [viewport].
     *
     * Verified by:
     * - WaypointLabelPlacerTest.`shifts ultra-close label above primary X exclusion box`
     * - WaypointLabelPlacerTest.`falls back from ABOVE to BELOW RIGHT or LEFT when nearby pins collide`
     * - WaypointLabelPlacerTest.`rejects placements intruding into top or bottom HUD zones and returns null when full`
     */
    fun placeLabels(
        viewport: LabelViewportBounds,
        anchors: List<WaypointLabelAnchor>,
        clearancePx: Float,
        primaryMarker: PrimaryMarkerExclusion? = null
    ): List<ScreenBox?> {
        if (anchors.isEmpty()) return emptyList()
        val occupied = mutableListOf<ScreenBox>()
        val primaryBox = primaryMarker?.let { marker ->
            ScreenBox(
                left = marker.centerX - marker.halfSizePx,
                top = marker.centerY - marker.halfSizePx,
                right = marker.centerX + marker.halfSizePx,
                bottom = marker.centerY + marker.halfSizePx
            )
        }
        if (primaryBox != null) {
            occupied += primaryBox
        }

        return anchors.map { anchor ->
            val chosen = candidateSlots(anchor, primaryMarker, primaryBox).firstOrNull { candidate ->
                isWithinViewport(candidate, viewport) &&
                    occupied.none { existing -> existing.intersects(candidate) }
            }
            if (chosen != null) {
                occupied += chosen.insetBy(clearancePx)
            }
            chosen
        }
    }

    private fun candidateSlots(
        anchor: WaypointLabelAnchor,
        primaryMarker: PrimaryMarkerExclusion?,
        primaryBox: ScreenBox?
    ): List<ScreenBox> {
        val halfW = anchor.pillWidthPx / HALF_DIVISOR
        val halfH = anchor.pillHeightPx / HALF_DIVISOR

        val defaultAboveBottom = anchor.dotY - anchor.dotOffsetY
        val defaultAbove = ScreenBox(
            left = anchor.dotX - halfW,
            top = defaultAboveBottom - anchor.pillHeightPx,
            right = anchor.dotX + halfW,
            bottom = defaultAboveBottom
        )
        val nearPrimary = primaryMarker != null &&
            primaryBox != null &&
            defaultAbove.intersects(primaryBox)
        val aboveBottom = if (nearPrimary) {
            minOf(defaultAboveBottom, primaryMarker.centerY - primaryMarker.aboveOffsetPx)
        } else {
            defaultAboveBottom
        }
        val aboveBox = ScreenBox(
            left = anchor.dotX - halfW,
            top = aboveBottom - anchor.pillHeightPx,
            right = anchor.dotX + halfW,
            bottom = aboveBottom
        )
        val belowTop = anchor.dotY + anchor.dotOffsetY
        val belowBox = ScreenBox(
            left = anchor.dotX - halfW,
            top = belowTop,
            right = anchor.dotX + halfW,
            bottom = belowTop + anchor.pillHeightPx
        )
        val rightLeft = anchor.dotX + anchor.dotOffsetX
        val rightBox = ScreenBox(
            left = rightLeft,
            top = anchor.dotY - halfH,
            right = rightLeft + anchor.pillWidthPx,
            bottom = anchor.dotY + halfH
        )
        val leftRight = anchor.dotX - anchor.dotOffsetX
        val leftBox = ScreenBox(
            left = leftRight - anchor.pillWidthPx,
            top = anchor.dotY - halfH,
            right = leftRight,
            bottom = anchor.dotY + halfH
        )
        return listOf(aboveBox, belowBox, rightBox, leftBox)
    }

    private fun isWithinViewport(
        box: ScreenBox,
        viewport: LabelViewportBounds
    ): Boolean {
        val fitsHorizontally = box.left >= viewport.minX && box.right <= viewport.maxX
        val fitsVertically = box.top >= viewport.minY && box.bottom <= viewport.maxY
        return fitsHorizontally && fitsVertically
    }
}

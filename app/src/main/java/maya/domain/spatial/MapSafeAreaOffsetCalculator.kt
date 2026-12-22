package maya.domain.spatial

import kotlin.math.roundToInt

/**
 * Pure-Kotlin vertical safe-area camera offset calculator for the OSMDroid map viewport.
 *
 * Computes how many vertical pixels below the raw screen centre the map marker should sit so
 * it lands in the unobstructed band between the top overlay stack (methodology strip, share row,
 * optional camera thumbnail, location card, and verification pill) and the bottom overlay stack
 * (compass pill, grounding disclaimer, and action buttons).
 *
 * Framework-free (`kotlin.math` only; zero Android or OSMDroid imports).
 */
object MapSafeAreaOffsetCalculator {

    private const val HALF_DIVISOR = 2f

    /**
     * Computes `offsetY = ((topOverlayBottomPx + bottomOverlayTopPx) / 2f) - (screenHeightPx / 2f)`,
     * rounded to pixels, or returns `0` when [screenHeightPx] is non-positive or any dimension is
     * non-finite.
     */
    fun calculateOffsetYPx(
        topOverlayBottomPx: Float,
        bottomOverlayTopPx: Float,
        screenHeightPx: Float
    ): Int {
        val validDimensions = screenHeightPx.isFinite() &&
            screenHeightPx > 0f &&
            topOverlayBottomPx.isFinite() &&
            bottomOverlayTopPx.isFinite()
        if (!validDimensions) {
            return 0
        }

        val clampedTopBottom = topOverlayBottomPx.coerceIn(0f, screenHeightPx)
        val clampedBottomTop = bottomOverlayTopPx.coerceIn(clampedTopBottom, screenHeightPx)
        val unobstructedMidPx = (clampedTopBottom + clampedBottomTop) / HALF_DIVISOR
        val screenMidPx = screenHeightPx / HALF_DIVISOR
        return (unobstructedMidPx - screenMidPx).roundToInt()
    }
}

package maya.ui.guidance

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Point
import android.graphics.RectF
import maya.domain.reconcile.ComparableWaypoint
import maya.ui.theme.MayaBrandColors
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Overlay

/**
 * Custom OSMDroid [Overlay] plotting deduplicated [ComparableWaypoint] landmarks returned by
 * `maya-spatial-edge` in Maya Guide Me secondary pink (`#F48FB1`) with HUD-aware 2D collision-culled
 * dark label pills.
 */
class MayaWaypointsOverlay(
    private val density: Float
) : Overlay() {

    var waypoints: List<ComparableWaypoint> = emptyList()
    var primaryLocation: GeoPoint? = null
    var safeTopPx: Float? = null
    var safeBottomPx: Float? = null

    private val screenPoint = Point()
    private val primaryPoint = Point()
    private val labelRect = RectF()

    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MayaBrandColors.BACKGROUND_DARK_HEX
        style = Paint.Style.FILL
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MayaBrandColors.SECONDARY_HEX
        style = Paint.Style.FILL
    }

    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MayaBrandColors.SURFACE_DARK_HEX
        style = Paint.Style.FILL
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MayaBrandColors.ON_PRIMARY_HEX
        textSize = LABEL_TEXT_SP * density
    }

    /**
     * Two-pass render:
     * 1. Draws dark halo + `#F48FB1` inner circle for every deduplicated waypoint.
     * 2. Delegates 4-slot HUD-safe pill placement to [WaypointLabelPlacer] and draws non-colliding pills.
     *
     * Hardware/UI-verified on Pixel 8 Pro.
     */
    override fun draw(canvas: Canvas, mapView: MapView, shadow: Boolean) {
        if (shadow || waypoints.isEmpty()) return
        val outerRadius = DOT_OUTER_DP * density
        val innerRadius = DOT_INNER_DP * density
        val pillCorner = PILL_CORNER_DP * density
        val padH = PILL_PAD_H_DP * density
        val padV = PILL_PAD_V_DP * density
        val offsetY = LABEL_OFFSET_Y_DP * density
        val offsetX = LABEL_OFFSET_X_DP * density
        val pillHeight = textPaint.textSize + padV * DOUBLE_MULTIPLIER

        val orderedWaypoints = waypoints.sortedBy { it.distanceMeters }
        val captions = ArrayList<String>(orderedWaypoints.size)
        val anchors = ArrayList<WaypointLabelAnchor>(orderedWaypoints.size)

        for (waypoint in orderedWaypoints) {
            mapView.projection.toPixels(
                GeoPoint(waypoint.latitude, waypoint.longitude),
                screenPoint
            )
            val cx = screenPoint.x.toFloat()
            val cy = screenPoint.y.toFloat()
            canvas.drawCircle(cx, cy, outerRadius, haloPaint)
            canvas.drawCircle(cx, cy, innerRadius, dotPaint)

            val caption = formatCaption(waypoint)
            val pillWidth = textPaint.measureText(caption) + padH * DOUBLE_MULTIPLIER
            captions += caption
            anchors += WaypointLabelAnchor(
                dotX = cx,
                dotY = cy,
                pillWidthPx = pillWidth,
                pillHeightPx = pillHeight,
                dotOffsetY = offsetY,
                dotOffsetX = offsetX
            )
        }

        val placements = WaypointLabelPlacer.placeLabels(
            viewport = buildSafeViewport(mapView),
            anchors = anchors,
            clearancePx = PILL_CLEARANCE_DP * density,
            primaryMarker = buildPrimaryExclusion(mapView)
        )
        placements.forEachIndexed { index, box ->
            if (box != null) {
                labelRect.set(box.left, box.top, box.right, box.bottom)
                canvas.drawRoundRect(labelRect, pillCorner, pillCorner, pillPaint)
                canvas.drawText(captions[index], box.left + padH, box.bottom - padV, textPaint)
            }
        }
    }

    private fun buildSafeViewport(mapView: MapView): LabelViewportBounds {
        val sideMargin = VIEWPORT_SIDE_MARGIN_DP * density
        val defaultTopHud = TOP_HUD_SAFE_MARGIN_DP * density
        val defaultBottomHud = BOTTOM_HUD_SAFE_MARGIN_DP * density
        val minBand = MIN_VIEWPORT_BAND_DP * density
        val width = mapView.width.toFloat()
        val height = mapView.height.toFloat()
        val effectiveTop = safeTopPx?.takeIf { it.isFinite() && it > 0f }
            ?.let { maxOf(defaultTopHud, it) }
            ?: defaultTopHud
        val effectiveBottom = safeBottomPx?.takeIf { it.isFinite() && it > 0f }
            ?.let { minOf(height - defaultBottomHud, it) }
            ?: (height - defaultBottomHud)
        val hasVerticalRoom = effectiveBottom - effectiveTop > minBand
        val minY = if (hasVerticalRoom) effectiveTop else sideMargin
        val maxY = if (hasVerticalRoom) effectiveBottom else height - sideMargin
        return LabelViewportBounds(
            minX = sideMargin,
            minY = minY,
            maxX = (width - sideMargin).coerceAtLeast(sideMargin),
            maxY = maxY.coerceAtLeast(minY)
        )
    }

    private fun buildPrimaryExclusion(mapView: MapView): PrimaryMarkerExclusion? =
        primaryLocation?.let { primary ->
            mapView.projection.toPixels(primary, primaryPoint)
            PrimaryMarkerExclusion(
                centerX = primaryPoint.x.toFloat(),
                centerY = primaryPoint.y.toFloat(),
                halfSizePx = PRIMARY_EXCLUSION_HALF_DP * density,
                aboveOffsetPx = PRIMARY_ABOVE_OFFSET_DP * density
            )
        }

    private fun formatCaption(waypoint: ComparableWaypoint): String {
        val trimmed = if (waypoint.name.length > MAX_LABEL_CHARS) {
            waypoint.name.take(MAX_LABEL_CHARS - 1) + "…"
        } else {
            waypoint.name
        }
        return "$trimmed (${waypoint.distanceMeters.toInt()}m)"
    }

    private companion object {
        const val DOT_OUTER_DP = 7.5f
        const val DOT_INNER_DP = 5f
        const val LABEL_TEXT_SP = 11f
        const val PILL_CORNER_DP = 6f
        const val PILL_PAD_H_DP = 6f
        const val PILL_PAD_V_DP = 3f
        const val PILL_CLEARANCE_DP = 4f
        const val LABEL_OFFSET_Y_DP = 13f
        const val LABEL_OFFSET_X_DP = 12f
        const val PRIMARY_EXCLUSION_HALF_DP = 20f
        const val PRIMARY_ABOVE_OFFSET_DP = 24f
        const val VIEWPORT_SIDE_MARGIN_DP = 4f
        const val TOP_HUD_SAFE_MARGIN_DP = 132f
        const val BOTTOM_HUD_SAFE_MARGIN_DP = 136f
        const val MIN_VIEWPORT_BAND_DP = 48f
        const val DOUBLE_MULTIPLIER = 2f
        const val MAX_LABEL_CHARS = 20
    }
}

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
 * Custom OSMDroid [Overlay] plotting the 0–5 [ComparableWaypoint] landmarks returned by
 * `maya-spatial-edge` in Maya secondary pink (`#F48FB1`) with high-contrast dark label pills.
 */
class MayaWaypointsOverlay(
    private val density: Float
) : Overlay() {

    var waypoints: List<ComparableWaypoint> = emptyList()

    private val screenPoint = Point()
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
     * Projects each [ComparableWaypoint] onto the OSMDroid [Canvas] with a secondary-pink pin
     * and compact landmark caption.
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

        for (waypoint in waypoints) {
            mapView.projection.toPixels(
                GeoPoint(waypoint.latitude, waypoint.longitude),
                screenPoint
            )
            val cx = screenPoint.x.toFloat()
            val cy = screenPoint.y.toFloat()

            canvas.drawCircle(cx, cy, outerRadius, haloPaint)
            canvas.drawCircle(cx, cy, innerRadius, dotPaint)

            val caption = formatCaption(waypoint)
            val textWidth = textPaint.measureText(caption)
            val textBottom = cy - offsetY
            val textTop = textBottom - textPaint.textSize
            labelRect.set(
                cx - textWidth / HALF_DIVISOR - padH,
                textTop - padV,
                cx + textWidth / HALF_DIVISOR + padH,
                textBottom + padV
            )
            canvas.drawRoundRect(labelRect, pillCorner, pillCorner, pillPaint)
            canvas.drawText(caption, cx - textWidth / HALF_DIVISOR, textBottom, textPaint)
        }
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
        const val LABEL_OFFSET_Y_DP = 12f
        const val HALF_DIVISOR = 2f
        const val MAX_LABEL_CHARS = 20
    }
}

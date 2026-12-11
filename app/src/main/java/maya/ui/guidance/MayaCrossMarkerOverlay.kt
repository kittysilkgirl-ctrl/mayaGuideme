package maya.ui.guidance

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Point
import maya.ui.theme.MayaBrandColors
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Overlay

/**
 * Custom OSMDroid [Overlay] rendering a crisp, high-contrast Canvas `'X'` location marker
 * styled in Maya brand primary (`#E91E63`) with a dark outline halo for legibility over map tiles.
 */
class MayaCrossMarkerOverlay(
    private val density: Float
) : Overlay() {

    var location: GeoPoint? = null

    private val screenPoint = Point()

    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MayaBrandColors.BACKGROUND_DARK_HEX
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = HALO_STROKE_DP * density
    }

    private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MayaBrandColors.PRIMARY_HEX
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = CROSS_STROKE_DP * density
    }

    /**
     * Projects [location] onto the OSMDroid [Canvas] and draws a high-contrast `'X'` marker.
     * Draws nothing when [location] is null (neutral initial launch state).
     *
     * Hardware/UI-verified on Pixel 8 Pro.
     */
    override fun draw(canvas: Canvas, mapView: MapView, shadow: Boolean) {
        if (shadow) return
        val point = location ?: return
        mapView.projection.toPixels(point, screenPoint)

        val arm = CROSS_HALF_SIZE_DP * density
        val cx = screenPoint.x.toFloat()
        val cy = screenPoint.y.toFloat()

        drawCross(canvas, cx, cy, arm, haloPaint)
        drawCross(canvas, cx, cy, arm, crossPaint)
    }

    /**
     * Draws the two diagonal strokes forming the `'X'` centered at `(cx, cy)`.
     *
     * Hardware/UI-verified on Pixel 8 Pro.
     */
    private fun drawCross(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        arm: Float,
        paint: Paint
    ) {
        canvas.drawLine(cx - arm, cy - arm, cx + arm, cy + arm, paint)
        canvas.drawLine(cx - arm, cy + arm, cx + arm, cy - arm, paint)
    }

    private companion object {
        const val CROSS_HALF_SIZE_DP = 14f
        const val CROSS_STROKE_DP = 4.5f
        const val HALO_STROKE_DP = 8f
    }
}

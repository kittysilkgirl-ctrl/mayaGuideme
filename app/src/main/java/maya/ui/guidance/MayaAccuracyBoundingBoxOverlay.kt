package maya.ui.guidance

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Point
import maya.domain.spatial.GeodesicBoundingBoxCalculator
import maya.ui.theme.MayaBrandColors
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Overlay

/**
 * Custom OSMDroid [Overlay] rendering a true geodesic `±accuracy` (`2R x 2R`) bounding box
 * centred on the active fix whenever [accuracyMeters] is finite and at least `2.0` m (`MAP-03`).
 *
 * Uses [GeodesicBoundingBoxCalculator] to compensate longitude width for `cos(latitude)`, draws
 * a `1`-physical-pixel hairline border (`strokeWidth = 0f`), and dims only the outer area of
 * disregard (`Path.FillType.EVEN_ODD`) so interior map features and street labels remain sharp.
 * Skips all drawing when accuracy is `< 2.0` m or invalid (`MAP-04`, `MAP-05`).
 */
class MayaAccuracyBoundingBoxOverlay : Overlay() {

    var center: GeoPoint? = null
    var accuracyMeters: Double? = null

    private val nwPoint = Point()
    private val sePoint = Point()
    private val scrimPath = Path()

    private val outerScrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MayaBrandColors.BACKGROUND_DARK_HEX
        alpha = OUTER_SCRIM_ALPHA
        style = Paint.Style.FILL
    }

    private val hairlineBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MayaBrandColors.PRIMARY_HEX
        alpha = BORDER_ALPHA
        style = Paint.Style.STROKE
        strokeWidth = HAIRLINE_STROKE_WIDTH_PX
    }

    override fun draw(canvas: Canvas, mapView: MapView, shadow: Boolean) {
        val activeCenter = center
        val activeAccuracy = accuracyMeters
        val box = if (!shadow && activeCenter != null && activeAccuracy != null) {
            GeodesicBoundingBoxCalculator.calculate(
                latitude = activeCenter.latitude,
                longitude = activeCenter.longitude,
                accuracyMeters = activeAccuracy
            )
        } else {
            null
        } ?: return

        val width = mapView.width.toFloat()
        val height = mapView.height.toFloat()
        if (width <= 0f || height <= 0f) return

        val projection = mapView.projection
        projection.toPixels(GeoPoint(box.northLat, box.westLon), nwPoint)
        projection.toPixels(GeoPoint(box.southLat, box.eastLon), sePoint)

        val left = minOf(nwPoint.x.toFloat(), sePoint.x.toFloat())
        val top = minOf(nwPoint.y.toFloat(), sePoint.y.toFloat())
        val right = maxOf(nwPoint.x.toFloat(), sePoint.x.toFloat())
        val bottom = maxOf(nwPoint.y.toFloat(), sePoint.y.toFloat())
        if (right > left && bottom > top) {
            scrimPath.reset()
            scrimPath.addRect(0f, 0f, width, height, Path.Direction.CW)
            scrimPath.addRect(left, top, right, bottom, Path.Direction.CW)
            scrimPath.fillType = Path.FillType.EVEN_ODD

            canvas.drawPath(scrimPath, outerScrimPaint)
            canvas.drawRect(left, top, right, bottom, hairlineBorderPaint)
        }
    }

    private companion object {
        const val OUTER_SCRIM_ALPHA = 38
        const val BORDER_ALPHA = 190
        const val HAIRLINE_STROKE_WIDTH_PX = 0f
    }
}

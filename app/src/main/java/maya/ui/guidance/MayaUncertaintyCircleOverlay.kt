package maya.ui.guidance

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Point
import maya.domain.reconcile.GeodesicCircleCalculator
import maya.ui.theme.MayaBrandColors
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Overlay

/**
 * Custom OSMDroid [Overlay] rendering a true geodesic uncertainty ring centred on the active fix
 * using [GeodesicCircleCalculator.buildCirclePoints] (`Polygon.pointsAsCircle`) projected vertex
 * by vertex through [MapView.getProjection] so mid-latitude Web Mercator distortion never under-
 * or over-sizes the accuracy circle (`rc4-gold-honesty-and-opsec-hardening` Scenario 3).
 *
 * Mounted underneath [MayaWaypointsOverlay] and [MayaCrossMarkerOverlay] with subtle translucent
 * Maya brand fill and a hairline perimeter stroke so map labels and the `#E91E63` `'X'` marker
 * remain effortless to read across zoom levels.
 */
class MayaUncertaintyCircleOverlay(
    density: Float
) : Overlay() {

    var center: GeoPoint? = null
    var accuracyMeters: Double? = null

    private var cachedCenter: GeoPoint? = null
    private var cachedRadiusMeters: Double? = null
    private var cachedRingPoints: List<GeoPoint> = emptyList()

    private val projectedPoint = Point()
    private val ringPath = Path()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MayaBrandColors.SECONDARY_HEX
        alpha = FILL_ALPHA
        style = Paint.Style.FILL
    }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MayaBrandColors.PRIMARY_HEX
        alpha = STROKE_ALPHA
        style = Paint.Style.STROKE
        strokeWidth = STROKE_WIDTH_DP * density
    }

    override fun draw(canvas: Canvas, mapView: MapView, shadow: Boolean) {
        val activeCenter = center
        val activeRadius = accuracyMeters
        val perimeter = if (!shadow && activeCenter != null && activeRadius != null) {
            resolveRingPoints(activeCenter, activeRadius)
        } else {
            emptyList()
        }
        if (perimeter.size < MIN_POLYGON_VERTICES) return

        ringPath.reset()
        perimeter.forEachIndexed { index, vertex ->
            mapView.projection.toPixels(vertex, projectedPoint)
            val px = projectedPoint.x.toFloat()
            val py = projectedPoint.y.toFloat()
            if (index == 0) {
                ringPath.moveTo(px, py)
            } else {
                ringPath.lineTo(px, py)
            }
        }
        ringPath.close()

        canvas.drawPath(ringPath, fillPaint)
        canvas.drawPath(ringPath, strokePaint)
    }

    private fun resolveRingPoints(
        targetCenter: GeoPoint,
        targetRadius: Double
    ): List<GeoPoint> {
        if (targetCenter != cachedCenter || targetRadius != cachedRadiusMeters) {
            cachedCenter = GeoPoint(targetCenter.latitude, targetCenter.longitude)
            cachedRadiusMeters = targetRadius
            cachedRingPoints = GeodesicCircleCalculator.buildCirclePoints(
                latitude = targetCenter.latitude,
                longitude = targetCenter.longitude,
                radiusMeters = targetRadius
            )
        }
        return cachedRingPoints
    }

    private companion object {
        const val FILL_ALPHA = 38
        const val STROKE_ALPHA = 140
        const val STROKE_WIDTH_DP = 1.5f
        const val MIN_POLYGON_VERTICES = 3
    }
}

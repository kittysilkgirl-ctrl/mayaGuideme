package maya.ui.guidance

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Point
import maya.domain.emergency.EmergencyRoute
import maya.domain.emergency.EmergencyServiceType
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Overlay

/**
 * Custom OSMDroid [Overlay] rendering the active route polyline to a selected Police Station
 * (high-contrast blue) or A&E hospital (high-contrast red) with a crisp white casing stroke.
 *
 * When offline (`isOfflineDirectLine == true`), switches the inner stroke to a dashed line so
 * direct geodesic fallback guidance is immediately distinguishable from street-level routing.
 */
class MayaEmergencyRouteOverlay(
    private val density: Float
) : Overlay() {

    var route: EmergencyRoute? = null

    private val routePath = Path()
    private val screenPoint = Point()
    private val scratchGeoPoint = GeoPoint(0.0, 0.0)

    private val dashedEffect = DashPathEffect(
        floatArrayOf(DASH_ON_DP * density, DASH_OFF_DP * density),
        0f
    )

    private val casingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = CASING_WIDTH_DP * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val innerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = INNER_WIDTH_DP * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    override fun draw(canvas: Canvas, mapView: MapView, shadow: Boolean) {
        val activeRoute = if (shadow) null else route?.takeIf { it.waypoints.size >= 2 }
        if (activeRoute == null) return
        val waypoints = activeRoute.waypoints

        routePath.reset()
        val projection = mapView.projection
        for (index in waypoints.indices) {
            val pt = waypoints[index]
            scratchGeoPoint.setCoords(pt.latitude, pt.longitude)
            projection.toPixels(scratchGeoPoint, screenPoint)
            val sx = screenPoint.x.toFloat()
            val sy = screenPoint.y.toFloat()
            if (index == 0) {
                routePath.moveTo(sx, sy)
            } else {
                routePath.lineTo(sx, sy)
            }
        }

        innerPaint.color = if (activeRoute.destination.type == EmergencyServiceType.POLICE) {
            POLICE_ROUTE_COLOR
        } else {
            AE_ROUTE_COLOR
        }
        innerPaint.pathEffect = if (activeRoute.isOfflineDirectLine) dashedEffect else null

        canvas.drawPath(routePath, casingPaint)
        canvas.drawPath(routePath, innerPaint)
    }

    private companion object {
        const val POLICE_ROUTE_COLOR = 0xFF1565C0.toInt()
        const val AE_ROUTE_COLOR = 0xFFC62828.toInt()
        const val CASING_WIDTH_DP = 9f
        const val INNER_WIDTH_DP = 5f
        const val DASH_ON_DP = 10f
        const val DASH_OFF_DP = 8f
    }
}

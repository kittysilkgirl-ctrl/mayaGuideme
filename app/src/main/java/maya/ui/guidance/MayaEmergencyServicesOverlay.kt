package maya.ui.guidance

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Point
import android.graphics.RectF
import android.graphics.Typeface
import android.view.MotionEvent
import kotlin.math.hypot
import maya.domain.emergency.EmergencyDistanceFormatter
import maya.domain.emergency.EmergencyServicePlace
import maya.domain.emergency.EmergencyServiceType
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Overlay

/**
 * Interactive OSMDroid [Overlay] plotting the nearest Police Station (blue `'P'` pin) and nearest
 * A&E (red `'+'` pin) directly on the map with distance label pills. Tapping either pin or its
 * pill invokes [onPlaceTapped] to reveal its full address and phone number.
 */
class MayaEmergencyServicesOverlay(
    private val density: Float
) : Overlay() {

    var places: List<EmergencyServicePlace> = emptyList()
    var onPlaceTapped: (EmergencyServicePlace) -> Unit = {}

    private val screenPoint = Point()
    private val labelRect = RectF()
    private val renderedHitboxes = mutableListOf<PinHitbox>()

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    private val policeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = POLICE_PIN_COLOR
        style = Paint.Style.FILL
    }

    private val aeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = AE_PIN_COLOR
        style = Paint.Style.FILL
    }

    private val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = GLYPH_TEXT_SP * density
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }

    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = PILL_BG_COLOR
        style = Paint.Style.FILL
    }

    private val pillTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = PILL_TEXT_SP * density
        typeface = Typeface.DEFAULT_BOLD
    }

    override fun draw(canvas: Canvas, mapView: MapView, shadow: Boolean) {
        if (shadow) return
        renderedHitboxes.clear()
        if (places.isEmpty()) return

        val outerRadius = PIN_OUTER_DP * density
        val innerRadius = PIN_INNER_DP * density
        val padH = PILL_PAD_H_DP * density
        val padV = PILL_PAD_V_DP * density
        val pillCorner = PILL_CORNER_DP * density
        val pillGap = PILL_GAP_DP * density
        val pillHeight = pillTextPaint.textSize + padV * DOUBLE_MULTIPLIER

        for (place in places) {
            mapView.projection.toPixels(GeoPoint(place.latitude, place.longitude), screenPoint)
            val cx = screenPoint.x.toFloat()
            val cy = screenPoint.y.toFloat()
            val isPolice = place.type == EmergencyServiceType.POLICE

            canvas.drawCircle(cx, cy, outerRadius, borderPaint)
            canvas.drawCircle(cx, cy, innerRadius, if (isPolice) policeFillPaint else aeFillPaint)

            val glyph = if (isPolice) "P" else "+"
            val glyphBaselineY = cy - (glyphPaint.descent() + glyphPaint.ascent()) / DOUBLE_MULTIPLIER
            canvas.drawText(glyph, cx, glyphBaselineY, glyphPaint)

            val caption = buildCaption(place)
            val pillWidth = pillTextPaint.measureText(caption) + padH * DOUBLE_MULTIPLIER
            val pillLeft = cx - pillWidth / DOUBLE_MULTIPLIER
            val pillTop = cy + outerRadius + pillGap
            labelRect.set(pillLeft, pillTop, pillLeft + pillWidth, pillTop + pillHeight)
            canvas.drawRoundRect(labelRect, pillCorner, pillCorner, pillPaint)
            canvas.drawText(caption, pillLeft + padH, labelRect.bottom - padV, pillTextPaint)

            renderedHitboxes += PinHitbox(
                place = place,
                centerX = cx,
                centerY = cy,
                pillBounds = RectF(labelRect)
            )
        }
    }

    override fun onSingleTapConfirmed(e: MotionEvent, mapView: MapView): Boolean {
        if (places.isEmpty()) return false
        val tapX = e.x
        val tapY = e.y
        val hitRadiusPx = TAP_HIT_RADIUS_DP * density

        val tappedPlace = renderedHitboxes.firstOrNull { hitbox ->
            hypot(tapX - hitbox.centerX, tapY - hitbox.centerY) <= hitRadiusPx ||
                hitbox.pillBounds.contains(tapX, tapY)
        }?.place

        return if (tappedPlace != null) {
            onPlaceTapped(tappedPlace)
            true
        } else {
            false
        }
    }

    private fun buildCaption(place: EmergencyServicePlace): String {
        val prefix = if (place.type == EmergencyServiceType.POLICE) "Police" else "A&E"
        val dist = EmergencyDistanceFormatter.formatDistance(place.distanceMeters)
        return "$prefix · $dist"
    }

    private data class PinHitbox(
        val place: EmergencyServicePlace,
        val centerX: Float,
        val centerY: Float,
        val pillBounds: RectF
    )

    private companion object {
        const val POLICE_PIN_COLOR = 0xFF1565C0.toInt()
        const val AE_PIN_COLOR = 0xFFC62828.toInt()
        const val PILL_BG_COLOR = 0xE61F1F24.toInt()
        const val PIN_OUTER_DP = 17f
        const val PIN_INNER_DP = 14f
        const val GLYPH_TEXT_SP = 15f
        const val PILL_TEXT_SP = 11.5f
        const val PILL_PAD_H_DP = 7f
        const val PILL_PAD_V_DP = 3.5f
        const val PILL_CORNER_DP = 7f
        const val PILL_GAP_DP = 4f
        const val TAP_HIT_RADIUS_DP = 32f
        const val DOUBLE_MULTIPLIER = 2f
    }
}

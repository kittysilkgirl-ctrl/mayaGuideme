package maya.domain.sendme

import java.util.Locale
import kotlin.math.roundToInt
import maya.domain.model.TelemetryValidators
import maya.domain.reconcile.LocationSource
import maya.domain.reconcile.What3WordsDisplayDecision
import maya.domain.reconcile.What3WordsPrecisionPolicy

/**
 * Pure-Kotlin multi-coordinate message formatter for `MayaSendMe` (`maya-send-me.yaml`
 * Scenarios 1, 2, & 4).
 *
 * Always opens with `"This is where I am."` followed by every available, verified coordinate and
 * spatial grounding system:
 * - `what3words:` via [What3WordsPrecisionPolicy] when `<= 25.0f` (`<= 10.0f` exact, `> 10.0..25.0f`
 *   `"Approx. area centre (±N m): ///..."`, omitted when `> 25.0f` or absent)
 * - `GPS (WGS84): {lat}, {lon} (±{acc} m)`
 * - `Compass Heading: {deg}° ({cardinal})` when available
 * - `Landmark / Street:` strictly when [MayaSendMeCoordinateInput.locationSource] is
 *   [LocationSource.HOSTED_RECONCILED]
 * - `Map: https://www.openstreetmap.org/?mlat={lat}&mlon={lon}#map=18/{lat}/{lon}`
 */
object MayaSendMeMessageFormatter {

    const val OPENING_LINE = "This is where I am."
    const val EMAIL_SUBJECT = "Maya Guide Me — This is where I am"

    private const val FULL_CIRCLE_DEGREES = 360
    private const val SECTOR_DEGREES = 45f
    private const val SECTOR_COUNT = 8
    private val CARDINAL_DIRECTIONS = listOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")

    /**
     * Formats [input] into an editable multi-line `MayaSendMe` message body.
     */
    fun format(input: MayaSendMeCoordinateInput): String {
        val lines = mutableListOf(OPENING_LINE)
        val lat = input.latitude
        val lon = input.longitude
        val validCoords = if (lat != null && lon != null && TelemetryValidators.areValidCoordinates(lat, lon)) {
            lat to lon
        } else {
            null
        }

        if (validCoords != null) {
            appendWhat3WordsLine(lines, input.what3words, input.accuracyMeters)
            appendGpsLine(
                lines = lines,
                latitude = validCoords.first,
                longitude = validCoords.second,
                accuracyMeters = input.accuracyMeters
            )
        } else {
            lines += "GPS (WGS84): Location fix unavailable"
        }

        formatCompassLine(input.compassHeadingDegrees)?.let(lines::add)
        formatVerifiedLandmarkLine(input)?.let(lines::add)

        if (validCoords != null) {
            lines += formatOsmPinLine(
                latitude = validCoords.first,
                longitude = validCoords.second
            )
        }
        return lines.joinToString("\n")
    }

    private fun appendWhat3WordsLine(
        lines: MutableList<String>,
        rawWords: String?,
        accuracyMeters: Float?
    ) {
        when (
            val decision = What3WordsPrecisionPolicy.evaluate(
                rawWords = rawWords,
                accuracyMeters = accuracyMeters,
                reportWithheldWhenWordsAbsent = false
            )
        ) {
            is What3WordsDisplayDecision.Exact ->
                lines += "what3words: ${decision.words}"
            is What3WordsDisplayDecision.ApproxAreaCentre ->
                lines += "what3words: ${decision.displayText}"
            is What3WordsDisplayDecision.WithheldWideAccuracy,
            What3WordsDisplayDecision.None -> Unit
        }
    }

    private fun appendGpsLine(
        lines: MutableList<String>,
        latitude: Double,
        longitude: Double,
        accuracyMeters: Float?
    ) {
        val coords = TelemetryValidators.formatLatLon(latitude, longitude)
        val validAcc = accuracyMeters?.takeIf { it.isFinite() && it >= 0f }?.roundToInt()
        val accSuffix = if (validAcc != null) " (±$validAcc m)" else ""
        lines += "GPS (WGS84): $coords$accSuffix"
    }

    private fun formatCompassLine(compassHeadingDegrees: Float?): String? {
        val normalized = compassHeadingDegrees?.let(TelemetryValidators::normalizeAzimuth)
            ?: return null
        val roundedDeg = normalized.roundToInt() % FULL_CIRCLE_DEGREES
        val index = ((normalized / SECTOR_DEGREES).roundToInt() % SECTOR_COUNT + SECTOR_COUNT) %
            SECTOR_COUNT
        val cardinal = CARDINAL_DIRECTIONS[index]
        return "Compass Heading: ${roundedDeg}° ($cardinal)"
    }

    private fun formatVerifiedLandmarkLine(input: MayaSendMeCoordinateInput): String? {
        if (input.locationSource != LocationSource.HOSTED_RECONCILED) return null
        val landmark = input.matchedLandmarkName?.trim()?.takeIf { it.isNotEmpty() }
        val street = input.streetAddress?.trim()?.takeIf { it.isNotEmpty() }
        val combined = when {
            landmark != null && street != null && !landmark.equals(street, ignoreCase = true) ->
                "$landmark, $street"
            landmark != null -> landmark
            else -> street
        }
        return combined?.let { "Landmark / Street: $it" }
    }

    private fun formatOsmPinLine(latitude: Double, longitude: Double): String {
        val latText = String.format(Locale.US, "%.5f", latitude)
        val lonText = String.format(Locale.US, "%.5f", longitude)
        return "Map: https://www.openstreetmap.org/?mlat=$latText&mlon=$lonText#map=18/$latText/$lonText"
    }
}

/**
 * Snapshot of available coordinate and spatial grounding fields passed to [MayaSendMeMessageFormatter].
 */
data class MayaSendMeCoordinateInput(
    val latitude: Double?,
    val longitude: Double?,
    val accuracyMeters: Float?,
    val what3words: String? = null,
    val compassHeadingDegrees: Float? = null,
    val locationSource: LocationSource? = null,
    val matchedLandmarkName: String? = null,
    val streetAddress: String? = null
)

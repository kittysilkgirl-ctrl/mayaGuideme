package maya.domain.share

import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.withTimeoutOrNull
import maya.domain.location.LocationProvider
import maya.domain.model.GpsFix
import maya.domain.model.GuidanceResult
import maya.domain.reconcile.ComparableWaypoint
import maya.domain.reconcile.What3WordsDisplayDecision
import maya.domain.reconcile.What3WordsPrecisionPolicy

/**
 * Snapshot of current UI/reconciliation telemetry merged with a fresh `<= 4000ms` GPS fix
 * by [BuildLocationSharePayloadUseCase].
 */
data class LocationShareTelemetrySnapshot(
    val hasLocationPermission: Boolean,
    val isOffline: Boolean,
    val cachedLatitude: Double? = null,
    val cachedLongitude: Double? = null,
    val cachedAccuracyMeters: Float? = null,
    val compassHeadingDegrees: Float? = null,
    val what3words: String? = null,
    val matchedLandmarkName: String? = null,
    val streetAddress: String? = null,
    val nearbyWaypoints: List<ComparableWaypoint> = emptyList()
)

/**
 * Domain interactor contract for [BuildLocationSharePayloadUseCase], enabling Kotlin `by` decorators.
 */
fun interface BuildLocationSharePayloadInteractor {
    suspend fun execute(snapshot: LocationShareTelemetrySnapshot): String
}

/**
 * Assembles a structured plain-text spatial telemetry summary for SMS, MMS, and Email sharing
 * (`DEC-009` / Spec `DEC-005` Section 2.C).
 *
 * Enforces a strict `<= 4_000ms` timeout on live GPS retrieval and explicitly labels missing or
 * offline signals (`GPS: unavailable`, `what3words: unavailable offline`, etc.) without crashing.
 */
class BuildLocationSharePayloadUseCase(
    private val locationProvider: LocationProvider,
    private val gpsTimeoutMs: Long = MAX_GPS_FETCH_TIMEOUT_MS
) : BuildLocationSharePayloadInteractor {

    override suspend fun execute(snapshot: LocationShareTelemetrySnapshot): String {
        val freshFix = fetchFreshGpsWithinTimeout(snapshot.hasLocationPermission)
        val coords = resolveCoordinates(freshFix, snapshot)

        return buildList {
            add(SHARE_HEADER)
            add(formatGpsLine(coords))
            add(formatCompassLine(snapshot.compassHeadingDegrees))
            add(formatWhat3WordsLine(snapshot.what3words, coords?.third, snapshot.isOffline))
            add(formatMapLinkLine(coords))
            add(formatNearbyLine(snapshot))
        }.joinToString(separator = "\n")
    }

    private suspend fun fetchFreshGpsWithinTimeout(hasLocationPermission: Boolean): GpsFix? {
        if (!hasLocationPermission || !locationProvider.isLocationEnabled()) return null
        val clampedTimeoutMs = gpsTimeoutMs.coerceIn(1L, MAX_GPS_FETCH_TIMEOUT_MS)
        return try {
            val result = withTimeoutOrNull(clampedTimeoutMs) {
                locationProvider.getCurrentFix(
                    maxAgeMs = FRESH_FIX_MAX_AGE_MS,
                    timeoutMs = clampedTimeoutMs
                )
            }
            (result as? GuidanceResult.Success)?.value
        } catch (_: SecurityException) {
            null
        } catch (_: IllegalStateException) {
            null
        }
    }

    private fun resolveCoordinates(
        freshFix: GpsFix?,
        snapshot: LocationShareTelemetrySnapshot
    ): Triple<Double, Double, Float?>? {
        val lat = (freshFix?.latitude ?: snapshot.cachedLatitude)
            ?.takeIf { it.isFinite() && it in MIN_LATITUDE..MAX_LATITUDE }
        val lon = (freshFix?.longitude ?: snapshot.cachedLongitude)
            ?.takeIf { it.isFinite() && it in MIN_LONGITUDE..MAX_LONGITUDE }
        val acc = freshFix?.horizontalAccuracyM ?: snapshot.cachedAccuracyMeters
        return if (lat != null && lon != null) Triple(lat, lon, acc) else null
    }

    private fun formatGpsLine(coords: Triple<Double, Double, Float?>?): String {
        if (coords == null) return "GPS: unavailable"
        val (lat, lon, acc) = coords
        val latLon = String.format(Locale.US, "%.6f, %.6f", lat, lon)
        val accSuffix = acc?.takeIf { !it.isNaN() && it > 0f }?.let {
            String.format(Locale.US, " (±%.1f m)", it)
        }.orEmpty()
        return "GPS: $latLon$accSuffix"
    }

    private fun formatCompassLine(headingDegrees: Float?): String {
        val valid = headingDegrees?.takeIf { !it.isNaN() && !it.isInfinite() }
            ?: return "Compass: unavailable"
        val normalized = ((valid % FULL_CIRCLE_DEGREES) + FULL_CIRCLE_DEGREES) % FULL_CIRCLE_DEGREES
        val rounded = normalized.roundToInt() % FULL_CIRCLE_DEGREES.toInt()
        val idx = ((normalized + HALF_SECTOR_DEGREES) / SECTOR_DEGREES).toInt() % CARDINALS.size
        return "Compass: ${rounded}° ${CARDINALS[idx]}"
    }

    private fun formatWhat3WordsLine(
        rawWhat3Words: String?,
        accuracyMeters: Float?,
        isOffline: Boolean
    ): String {
        val normalized = rawWhat3Words
            ?.trim()
            ?.removePrefix("///")
            ?.takeIf(String::isNotEmpty)
            ?.let { "///$it" }
        return when (val decision = What3WordsPrecisionPolicy.evaluate(normalized, accuracyMeters)) {
            is What3WordsDisplayDecision.Exact ->
                "what3words: ${decision.words}"
            is What3WordsDisplayDecision.ApproxAreaCentre ->
                "what3words: ${decision.displayText}"
            is What3WordsDisplayDecision.WithheldWideAccuracy ->
                "what3words: withheld (GPS ±${decision.roundedAccuracyMeters} m > 25 m)"
            What3WordsDisplayDecision.None ->
                if (isOffline) "what3words: unavailable offline" else "what3words: unavailable"
        }
    }

    private fun formatMapLinkLine(coords: Triple<Double, Double, Float?>?): String {
        if (coords == null) return "Map: unavailable"
        val latText = String.format(Locale.US, "%.6f", coords.first)
        val lonText = String.format(Locale.US, "%.6f", coords.second)
        return "Map: https://www.openstreetmap.org/?mlat=$latText&mlon=$lonText#map=18/$latText/$lonText"
    }

    private fun formatNearbyLine(snapshot: LocationShareTelemetrySnapshot): String {
        val entries = buildList {
            snapshot.matchedLandmarkName?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
            snapshot.streetAddress?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
            snapshot.nearbyWaypoints.take(MAX_NEARBY_POIS).forEach { wp ->
                add("${wp.name} (${wp.distanceMeters.roundToInt()}m)")
            }
        }.distinct()

        return when {
            entries.isNotEmpty() -> "Nearby: ${entries.joinToString(" · ")}"
            snapshot.isOffline -> "Nearby: unavailable offline"
            else -> "Nearby: unavailable"
        }
    }

    companion object {
        const val SHARE_HEADER = "Maya Guide Me — Location Share"
        const val EMAIL_SUBJECT = "Maya Guide Me — Location Share"
        const val MAX_GPS_FETCH_TIMEOUT_MS = 4_000L
        private const val FRESH_FIX_MAX_AGE_MS = 15_000L
        private const val MAX_NEARBY_POIS = 3
        private const val MIN_LATITUDE = -90.0
        private const val MAX_LATITUDE = 90.0
        private const val MIN_LONGITUDE = -180.0
        private const val MAX_LONGITUDE = 180.0
        private const val FULL_CIRCLE_DEGREES = 360f
        private const val SECTOR_DEGREES = 45f
        private const val HALF_SECTOR_DEGREES = 22.5f
        private val CARDINALS = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")
    }
}

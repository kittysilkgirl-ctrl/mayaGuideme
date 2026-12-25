package maya.data.emergency

import maya.domain.emergency.RouteCoordinate
import maya.domain.model.TelemetryValidators

/**
 * Pure-Kotlin decoder for Valhalla 6-digit encoded polylines (`precision = 1e6`).
 */
internal object ValhallaPolylineDecoder {

    private const val VALHALLA_PRECISION = 1_000_000.0
    private const val ASCII_OFFSET = 63
    private const val CONTINUATION_BIT = 0x20
    private const val CHUNK_MASK = 0x1F
    private const val SHIFT_STEP = 5

    fun decode(encoded: String): List<RouteCoordinate> {
        if (encoded.isEmpty()) return emptyList()
        val coordinates = mutableListOf<RouteCoordinate>()
        var index = 0
        var latAcc = 0
        var lonAcc = 0

        var keepReading = true
        while (keepReading && index < encoded.length) {
            val latDelta = readNextDelta(encoded, index)
            val lonDelta = latDelta?.let { readNextDelta(encoded, it.second) }
            if (latDelta == null || lonDelta == null) {
                keepReading = false
            } else {
                index = lonDelta.second
                latAcc += latDelta.first
                lonAcc += lonDelta.first
                val lat = latAcc / VALHALLA_PRECISION
                val lon = lonAcc / VALHALLA_PRECISION
                if (TelemetryValidators.areValidCoordinates(lat, lon)) {
                    coordinates += RouteCoordinate(latitude = lat, longitude = lon)
                }
            }
        }
        return coordinates
    }

    private fun readNextDelta(encoded: String, startIndex: Int): Pair<Int, Int>? {
        var index = startIndex
        var shift = 0
        var result = 0
        var chunk: Int
        do {
            if (index >= encoded.length) return null
            chunk = encoded[index++].code - ASCII_OFFSET
            result = result or ((chunk and CHUNK_MASK) shl shift)
            shift += SHIFT_STEP
        } while (chunk >= CONTINUATION_BIT)
        val delta = if ((result and 1) != 0) (result shr 1).inv() else (result shr 1)
        return delta to index
    }
}

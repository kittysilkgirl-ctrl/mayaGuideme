package maya.domain.reconcile

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Geodesic accuracy verification tests for [GeodesicCircleCalculator] at Oxford mid-latitude
 * (`51.75°N`) mapped 1:1 to `okf/.okf/requirements/rc4-gold-honesty-and-opsec-hardening.yaml`
 * Scenario 3.
 */
class GeodesicCircleCalculatorTest {

    @Test
    fun `buildCirclePoints matches 10m 30m and 100m geodesic radii at Oxford 51_75N within 1m tolerance`() {
        val oxfordLat = 51.7520
        val oxfordLon = -1.2577
        val requestedRadii = listOf(10.0, 30.0, 100.0)

        for (radiusMeters in requestedRadii) {
            val ring = GeodesicCircleCalculator.buildCirclePoints(
                latitude = oxfordLat,
                longitude = oxfordLon,
                radiusMeters = radiusMeters
            )
            assertTrue("Expected >= 36 polygon vertices for r=$radiusMeters", ring.size >= 36)

            for (vertex in ring) {
                val measuredMeters = GeodesicCircleCalculator.geodesicDistanceMeters(
                    lat1 = oxfordLat,
                    lon1 = oxfordLon,
                    lat2 = vertex.latitude,
                    lon2 = vertex.longitude
                )
                val errorMeters = abs(measuredMeters - radiusMeters)
                assertTrue(
                    "Vertex distance $measuredMeters m deviated by $errorMeters m from requested $radiusMeters m",
                    errorMeters <= 1.0
                )
            }

            // Confirm east-west span reflects cos(51.75°) longitude compensation rather than uncorrected equator math
            val minLat = ring.minOf { it.latitude }
            val maxLat = ring.maxOf { it.latitude }
            val minLon = ring.minOf { it.longitude }
            val maxLon = ring.maxOf { it.longitude }
            val latSpanDeg = maxLat - minLat
            val lonSpanDeg = maxLon - minLon
            assertTrue(
                "At 51.75°N, geodesic longitude span ($lonSpanDeg°) must exceed latitude span ($latSpanDeg°)",
                lonSpanDeg > latSpanDeg * 1.4
            )
        }
    }

    @Test
    fun `destinationPoint agrees with geodesicDistanceMeters and invalid inputs return empty ring`() {
        val (destLat, destLon) = GeodesicCircleCalculator.destinationPoint(
            latitude = 51.7520,
            longitude = -1.2577,
            distanceMeters = 30.0,
            bearingDegrees = 90.0
        )
        val dist = GeodesicCircleCalculator.geodesicDistanceMeters(51.7520, -1.2577, destLat, destLon)
        assertEquals(30.0, dist, 0.25)

        assertTrue(GeodesicCircleCalculator.buildCirclePoints(51.7520, -1.2577, 0.0).isEmpty())
        assertTrue(GeodesicCircleCalculator.buildCirclePoints(95.0, -1.2577, 15.0).isEmpty())
        assertTrue(GeodesicCircleCalculator.buildCirclePoints(51.7520, Double.NaN, 15.0).isEmpty())
    }
}

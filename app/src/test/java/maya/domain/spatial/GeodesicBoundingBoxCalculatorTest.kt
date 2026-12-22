package maya.domain.spatial

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [GeodesicBoundingBoxCalculator] mapped 1:1 to
 * `okf/.okf/requirements/map-usability-and-accuracy-bounding-box.yaml` Scenarios MAP-03, MAP-04,
 * and MAP-05.
 */
class GeodesicBoundingBoxCalculatorTest {

    @Test
    fun `calculate produces true 22m by 22m geodesic box for 11m accuracy at Oxford latitude`() {
        val oxfordLat = 51.75331
        val oxfordLon = -1.26962
        val accuracyMeters = 11.0

        val box = GeodesicBoundingBoxCalculator.calculate(
            latitude = oxfordLat,
            longitude = oxfordLon,
            accuracyMeters = accuracyMeters
        )

        assertNotNull(box)
        val result = requireNotNull(box)
        assertEquals(accuracyMeters, result.halfExtentMeters, 0.0)

        val northSouthMeters = GeodesicBoundingBoxCalculator.geodesicDistanceMeters(
            lat1 = result.southLat,
            lon1 = oxfordLon,
            lat2 = result.northLat,
            lon2 = oxfordLon
        )
        val eastWestMeters = GeodesicBoundingBoxCalculator.geodesicDistanceMeters(
            lat1 = oxfordLat,
            lon1 = result.westLon,
            lat2 = oxfordLat,
            lon2 = result.eastLon
        )

        assertEquals(22.0, northSouthMeters, 0.15)
        assertEquals(22.0, eastWestMeters, 0.15)

        val latSpanDeg = result.northLat - result.southLat
        val lonSpanDeg = result.eastLon - result.westLon
        assertTrue(
            "Longitude span ($lonSpanDeg°) must reflect 1/cos(51.75°) compensation over latitude span ($latSpanDeg°)",
            lonSpanDeg > latSpanDeg * 1.4
        )
    }

    @Test
    fun `calculate obeys 2_0m boundary exactly drawn vs 1_99m suppressed`() {
        val atThreshold = GeodesicBoundingBoxCalculator.calculate(
            latitude = 51.75,
            longitude = -1.26,
            accuracyMeters = 2.0
        )
        assertNotNull(atThreshold)
        val box = requireNotNull(atThreshold)
        val nsMeters = GeodesicBoundingBoxCalculator.geodesicDistanceMeters(
            lat1 = box.southLat,
            lon1 = -1.26,
            lat2 = box.northLat,
            lon2 = -1.26
        )
        assertEquals(4.0, nsMeters, 0.1)

        assertNull(
            GeodesicBoundingBoxCalculator.calculate(
                latitude = 51.75,
                longitude = -1.26,
                accuracyMeters = 1.99
            )
        )
        assertNull(
            GeodesicBoundingBoxCalculator.calculate(
                latitude = 51.75,
                longitude = -1.26,
                accuracyMeters = 1.9f
            )
        )
    }

    @Test
    fun `calculate returns null for zero negative NaN infinite or out-of-range inputs`() {
        val invalidAccuracies = listOf(0.0, -5.0, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)
        for (acc in invalidAccuracies) {
            assertNull(GeodesicBoundingBoxCalculator.calculate(51.75, -1.26, acc))
        }

        assertNull(GeodesicBoundingBoxCalculator.calculate(51.75, -1.26, Float.NaN))
        assertNull(GeodesicBoundingBoxCalculator.calculate(51.75, -1.26, Float.POSITIVE_INFINITY))
        assertNull(GeodesicBoundingBoxCalculator.calculate(90.5, -1.26, 10.0))
        assertNull(GeodesicBoundingBoxCalculator.calculate(51.75, -181.0, 10.0))
        assertNull(GeodesicBoundingBoxCalculator.calculate(Double.NaN, -1.26, 10.0))
        assertNull(GeodesicBoundingBoxCalculator.calculate(51.75, Double.POSITIVE_INFINITY, 10.0))
    }

    @Test
    fun `calculate clamps safely near poles without division by zero`() {
        val nearPole = GeodesicBoundingBoxCalculator.calculate(
            latitude = 90.0,
            longitude = 179.99,
            accuracyMeters = 15.0
        )
        assertNotNull(nearPole)
        val box = requireNotNull(nearPole)
        assertTrue(box.northLat <= 90.0)
        assertTrue(box.eastLon in -180.0..180.0)
        assertTrue(box.westLon in -180.0..180.0)
    }
}

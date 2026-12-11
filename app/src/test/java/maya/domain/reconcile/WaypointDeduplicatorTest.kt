package maya.domain.reconcile

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * BDD/TDD unit tests for [WaypointDeduplicator] verifying P+R expansion, short-name brand safety,
 * and `25m` Haversine proximity thresholds.
 */
class WaypointDeduplicatorTest {

    @Test
    fun `merges Peartree Park and Ride and Pear Tree P+R within 25m`() {
        // ~8m north offset (~0.000072 deg latitude)
        val closer = ComparableWaypoint(
            name = "Peartree Park and Ride",
            category = "parking",
            latitude = 51.794500,
            longitude = -1.283000,
            distanceMeters = 143f,
            bearingDegrees = 10f
        )
        val farther = ComparableWaypoint(
            name = "Pear Tree P+R",
            category = "bus_stop",
            latitude = 51.794572,
            longitude = -1.283000,
            distanceMeters = 149f,
            bearingDegrees = 11f
        )

        val deduped = WaypointDeduplicator.deduplicate(listOf(farther, closer))

        assertEquals(1, deduped.size)
        assertEquals("Peartree Park and Ride", deduped.single().name)
    }

    @Test
    fun `short brand BP does not swallow BP M&S Simply Food while identical BPs merge`() {
        // ~12m north offset (~0.000108 deg latitude)
        val bpFuel = ComparableWaypoint(
            name = "BP",
            category = "fuel",
            latitude = 51.795000,
            longitude = -1.284000,
            distanceMeters = 40f,
            bearingDegrees = 30f
        )
        val bpShop = ComparableWaypoint(
            name = "BP M&S Simply Food",
            category = "convenience",
            latitude = 51.795108,
            longitude = -1.284000,
            distanceMeters = 45f,
            bearingDegrees = 33f
        )

        val separateResult = WaypointDeduplicator.deduplicate(listOf(bpFuel, bpShop))
        assertEquals(listOf("BP", "BP M&S Simply Food"), separateResult.map { it.name })

        // Two identical "BP" nodes ~6m apart (~0.000054 deg latitude)
        val duplicateBp = ComparableWaypoint(
            name = "BP",
            category = "fuel",
            latitude = 51.795054,
            longitude = -1.284000,
            distanceMeters = 43f,
            bearingDegrees = 31f
        )
        val mergedDuplicateBp = WaypointDeduplicator.deduplicate(listOf(bpFuel, duplicateBp, bpShop))
        assertEquals(listOf("BP", "BP M&S Simply Food"), mergedDuplicateBp.map { it.name })
    }

    @Test
    fun `Welcome Break and Welcome Break Forecourt merge under 25m and stay separate at 42m`() {
        val base = ComparableWaypoint(
            name = "Welcome Break",
            category = "services",
            latitude = 51.796000,
            longitude = -1.285000,
            distanceMeters = 60f,
            bearingDegrees = 45f
        )
        // ~15m north (~0.000135 deg latitude)
        val closeForecourt = ComparableWaypoint(
            name = "Welcome Break Forecourt",
            category = "fuel",
            latitude = 51.796135,
            longitude = -1.285000,
            distanceMeters = 72f,
            bearingDegrees = 47f
        )
        val merged = WaypointDeduplicator.deduplicate(listOf(base, closeForecourt))
        assertEquals(listOf("Welcome Break"), merged.map { it.name })

        // ~42m north (~0.000378 deg latitude)
        val distantForecourt = ComparableWaypoint(
            name = "Welcome Break Forecourt",
            category = "fuel",
            latitude = 51.796378,
            longitude = -1.285000,
            distanceMeters = 102f,
            bearingDegrees = 49f
        )
        val separate = WaypointDeduplicator.deduplicate(listOf(base, distantForecourt))
        assertEquals(listOf("Welcome Break", "Welcome Break Forecourt"), separate.map { it.name })
    }
}

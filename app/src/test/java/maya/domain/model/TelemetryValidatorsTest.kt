package maya.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for [TelemetryValidators] covering GPS coordinate/freshness validation
 * and compass azimuth normalization/formatting.
 */
class TelemetryValidatorsTest {

    @Test
    fun `valid GPS fix passes validation`() {
        // Given
        val fix = GpsFix(
            latitude = 51.75200,
            longitude = -1.25770,
            horizontalAccuracyM = 8.5f,
            fixAgeMs = 1_200L,
            timestampEpochMs = 1_700_000_000_000L
        )

        // When
        val result = TelemetryValidators.validateGpsFix(fix)

        // Then
        assertEquals(GuidanceResult.Success(fix), result)
    }

    @Test
    fun `out of range or NaN coordinates fail validation`() {
        // Given
        val outOfRangeLat = GpsFix(95.0, 0.0, null, 5f, null, 100L, 1_000L)
        val outOfRangeLon = GpsFix(10.0, -181.0, null, 5f, null, 100L, 1_000L)
        val nanFix = GpsFix(Double.NaN, 0.0, null, 5f, null, 100L, 1_000L)

        // When / Then
        assertTrue(
            (TelemetryValidators.validateGpsFix(outOfRangeLat) as GuidanceResult.Failure).error
                is GuidanceError.InvalidCoordinates
        )
        assertTrue(
            (TelemetryValidators.validateGpsFix(outOfRangeLon) as GuidanceResult.Failure).error
                is GuidanceError.InvalidCoordinates
        )
        assertTrue(
            (TelemetryValidators.validateGpsFix(nanFix) as GuidanceResult.Failure).error
                is GuidanceError.InvalidCoordinates
        )
    }

    @Test
    fun `stale GPS fix beyond maxAgeMs fails validation`() {
        // Given
        val staleFix = GpsFix(51.75, -1.25, null, 10f, null, 30_001L, 1_000L)

        // When
        val result = TelemetryValidators.validateGpsFix(staleFix, maxAgeMs = 30_000L)

        // Then
        assertEquals(GuidanceResult.Failure(GuidanceError.GpsStale(30_001L)), result)
    }

    @Test
    fun `negative accuracy or negative fix age fails validation`() {
        // Given
        val negAccuracy = GpsFix(51.75, -1.25, null, -1f, null, 100L, 1_000L)
        val negAge = GpsFix(51.75, -1.25, null, 5f, null, -5L, 1_000L)

        // When / Then
        assertTrue(
            (TelemetryValidators.validateGpsFix(negAccuracy) as GuidanceResult.Failure).error
                is GuidanceError.GpsUnavailable
        )
        assertTrue(
            (TelemetryValidators.validateGpsFix(negAge) as GuidanceResult.Failure).error
                is GuidanceError.GpsStale
        )
    }

    @Test
    fun `normalizeAzimuth wraps negative and overflow angles into 0 to 360`() {
        // When / Then
        assertEquals(350f, TelemetryValidators.normalizeAzimuth(-10f) ?: -1f, 0.001f)
        assertEquals(45f, TelemetryValidators.normalizeAzimuth(405f) ?: -1f, 0.001f)
        assertEquals(0f, TelemetryValidators.normalizeAzimuth(360f) ?: -1f, 0.001f)
    }

    @Test
    fun `normalizeAzimuth rejects NaN and Infinite inputs`() {
        // When / Then
        assertNull(TelemetryValidators.normalizeAzimuth(Float.NaN))
        assertNull(TelemetryValidators.normalizeAzimuth(Float.POSITIVE_INFINITY))
        assertNull(TelemetryValidators.normalizeAzimuth(Float.NEGATIVE_INFINITY))
    }

    @Test
    fun `formatCompassHeading maps key bearings to cardinal labels`() {
        // When / Then
        assertEquals("N 000°", TelemetryValidators.formatCompassHeading(0f))
        assertEquals("NE 045°", TelemetryValidators.formatCompassHeading(45f))
        assertEquals("E 090°", TelemetryValidators.formatCompassHeading(90f))
        assertEquals("S 180°", TelemetryValidators.formatCompassHeading(180f))
        assertEquals("NW 315°", TelemetryValidators.formatCompassHeading(-45f))
    }

    @Test
    fun `formatLatLon formats coordinates to five decimal places`() {
        // When
        val formatted = TelemetryValidators.formatLatLon(51.752, -1.2577)

        // Then
        assertEquals("51.75200, -1.25770", formatted)
    }
}

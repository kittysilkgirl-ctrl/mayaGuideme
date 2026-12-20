package maya.domain.sendme

import maya.domain.reconcile.LocationSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM unit tests for [MayaSendMeMessageFormatter] mapped 1:1 to
 * `okf/.okf/requirements/maya-send-me.yaml` Scenarios 1, 2, & 4 (`editable_body_contract`).
 */
class MayaSendMeMessageFormatterTest {

    @Test
    fun `formats opening line exact what3words WGS84 GPS compass verified landmark and OSM pin URL`() {
        val body = MayaSendMeMessageFormatter.format(
            MayaSendMeCoordinateInput(
                latitude = 51.75340,
                longitude = -1.25400,
                accuracyMeters = 4.2f,
                what3words = "///filled.count.soap",
                compassHeadingDegrees = 45f,
                locationSource = LocationSource.HOSTED_RECONCILED,
                matchedLandmarkName = "Radcliffe Camera",
                streetAddress = "Radcliffe Square, Oxford"
            )
        )

        val lines = body.lines()
        assertEquals("This is where I am.", lines.first())
        assertTrue(body.contains("what3words: ///filled.count.soap"))
        assertTrue(body.contains("GPS (WGS84): 51.75340, -1.25400 (±4 m)"))
        assertTrue(body.contains("Compass Heading: 45° (NE)"))
        assertTrue(body.contains("Landmark / Street: Radcliffe Camera, Radcliffe Square, Oxford"))
        assertTrue(
            body.contains(
                "Map: https://www.openstreetmap.org/?mlat=51.75340&mlon=-1.25400#map=18/51.75340/-1.25400"
            )
        )
    }

    @Test
    fun `labels what3words as approx area centre for 10 to 25m and omits it above 25m`() {
        val mediumAccuracyBody = MayaSendMeMessageFormatter.format(
            MayaSendMeCoordinateInput(
                latitude = 51.75340,
                longitude = -1.25400,
                accuracyMeters = 18.4f,
                what3words = "///filled.count.soap",
                locationSource = LocationSource.RAW_GPS_FALLBACK
            )
        )
        assertTrue(
            mediumAccuracyBody.contains("what3words: Approx. area centre (±18 m): ///filled.count.soap")
        )

        val wideAccuracyBody = MayaSendMeMessageFormatter.format(
            MayaSendMeCoordinateInput(
                latitude = 51.75340,
                longitude = -1.25400,
                accuracyMeters = 29.0f,
                what3words = "///filled.count.soap",
                locationSource = LocationSource.RAW_GPS_FALLBACK
            )
        )
        assertFalse(wideAccuracyBody.contains("filled.count.soap"))
        assertFalse(wideAccuracyBody.contains("what3words:"))
        assertTrue(wideAccuracyBody.contains("GPS (WGS84): 51.75340, -1.25400 (±29 m)"))
    }

    @Test
    fun `suppresses unverified landmark and street on RAW_GPS_FALLBACK`() {
        val fallbackBody = MayaSendMeMessageFormatter.format(
            MayaSendMeCoordinateInput(
                latitude = 51.75340,
                longitude = -1.25400,
                accuracyMeters = 7.0f,
                compassHeadingDegrees = 180f,
                locationSource = LocationSource.RAW_GPS_FALLBACK,
                matchedLandmarkName = "Should Not Appear",
                streetAddress = "Unverified Street"
            )
        )

        assertFalse(fallbackBody.contains("Landmark / Street:"))
        assertFalse(fallbackBody.contains("Should Not Appear"))
        assertTrue(fallbackBody.contains("Compass Heading: 180° (S)"))
    }

    @Test
    fun `degrades cleanly when no GPS fix is available yet`() {
        val body = MayaSendMeMessageFormatter.format(
            MayaSendMeCoordinateInput(
                latitude = null,
                longitude = null,
                accuracyMeters = null,
                compassHeadingDegrees = 270f
            )
        )

        assertTrue(body.startsWith("This is where I am."))
        assertTrue(body.contains("GPS (WGS84): Location fix unavailable"))
        assertTrue(body.contains("Compass Heading: 270° (W)"))
        assertFalse(body.contains("https://www.openstreetmap.org/"))
    }
}

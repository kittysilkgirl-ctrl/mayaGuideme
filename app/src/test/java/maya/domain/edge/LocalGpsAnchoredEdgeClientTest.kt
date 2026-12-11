package maya.domain.edge

import kotlinx.coroutines.runBlocking
import maya.domain.image.EncodedSpatialImage
import maya.domain.model.GpsFix
import maya.domain.model.GuidanceError
import maya.domain.model.GuidanceResult
import maya.domain.model.ResolutionSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for [LocalGpsAnchoredEdgeClient] mapped to `edge-service-contract.yaml`
 * Scenarios 1, 2, and 3.
 */
class LocalGpsAnchoredEdgeClientTest {

    private val client = LocalGpsAnchoredEdgeClient()

    @Test
    fun `valid atomic payload resolves GPS anchored location with formatted coordinates`() = runBlocking {
        // Given
        val payload = validPayload()

        // When
        val result = client.resolveLocation(
            payload = payload,
            geminiApiKey = null,
            what3wordsApiKey = null,
            consentGranted = true
        )

        // Then
        assertTrue(result is GuidanceResult.Success)
        val resolved = (result as GuidanceResult.Success).value
        assertEquals(51.75200, resolved.latitude, 0.00001)
        assertEquals(-1.25770, resolved.longitude, 0.00001)
        assertEquals("51.75200, -1.25770", resolved.latLonDisplay)
        assertEquals(ResolutionSource.GPS_ANCHORED, resolved.resolutionSource)
        assertNull(resolved.streetAddress)
        assertNull(resolved.what3words)
    }

    @Test
    fun `missing consent is rejected with ConsentRequired`() = runBlocking {
        // Given
        val payload = validPayload()

        // When
        val result = client.resolveLocation(
            payload = payload,
            geminiApiKey = null,
            what3wordsApiKey = null,
            consentGranted = false
        )

        // Then
        assertEquals(GuidanceResult.Failure(GuidanceError.ConsentRequired), result)
    }

    @Test
    fun `blank image data or invalid dimensions fail with ImageProcessingFailed`() = runBlocking {
        // Given
        val blankImagePayload = validPayload(
            image = EncodedSpatialImage(
                widthPx = 64,
                heightPx = 64,
                base64Data = "   ",
                thumbnailArgbPixels = IntArray(64 * 64)
            )
        )
        val oversizedPayload = validPayload(
            image = EncodedSpatialImage(
                widthPx = 1024,
                heightPx = 768,
                base64Data = "AAAA",
                thumbnailArgbPixels = IntArray(4)
            )
        )

        // When
        val blankResult = client.resolveLocation(blankImagePayload, null, null, true)
        val oversizedResult = client.resolveLocation(oversizedPayload, null, null, true)

        // Then
        assertTrue((blankResult as GuidanceResult.Failure).error is GuidanceError.ImageProcessingFailed)
        assertTrue((oversizedResult as GuidanceResult.Failure).error is GuidanceError.ImageProcessingFailed)
    }

    @Test
    fun `invalid GPS coordinates fail with InvalidCoordinates`() = runBlocking {
        // Given
        val badGpsPayload = validPayload(
            gps = GpsFix(99.0, -1.25, null, 5f, null, 100L, 1_000L)
        )

        // When
        val result = client.resolveLocation(badGpsPayload, null, null, true)

        // Then
        assertTrue((result as GuidanceResult.Failure).error is GuidanceError.InvalidCoordinates)
    }

    private fun validPayload(
        gps: GpsFix = GpsFix(
            latitude = 51.75200,
            longitude = -1.25770,
            horizontalAccuracyM = 6.0f,
            fixAgeMs = 500L,
            timestampEpochMs = 1_700_000_000_000L
        ),
        image: EncodedSpatialImage = EncodedSpatialImage(
            widthPx = 768,
            heightPx = 576,
            base64Data = "dGVzdA==",
            thumbnailArgbPixels = IntArray(4)
        )
    ) = AtomicLocationPayload(
        captureId = "capture-1",
        timestampEpochMs = 1_700_000_000_000L,
        gps = gps,
        cellular = null,
        image = image
    )
}

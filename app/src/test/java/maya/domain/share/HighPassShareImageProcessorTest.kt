package maya.domain.share

import kotlin.math.max
import maya.domain.image.RgbImageFrame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM unit tests for [HighPassShareImageProcessor] and [ShareImageProfile] mapped 1:1 to
 * `share-location-mms.yaml` and `share-location-email.yaml` (`DEC-009` / Spec `DEC-005` Section 2.D).
 */
class HighPassShareImageProcessorTest {

    @Test
    fun `ShareImageProfile enforces MMS 768px 300KB budget and Email 1080px strictly below 2160px 4K`() {
        assertEquals(768, ShareImageProfile.MMS_768P.maxEdgePx)
        assertEquals(80, ShareImageProfile.MMS_768P.initialJpegQuality)
        assertEquals(60, ShareImageProfile.MMS_768P.minJpegQuality)
        assertEquals(300 * 1024, ShareImageProfile.MMS_768P.maxCombinedBytes)

        assertEquals(1080, ShareImageProfile.EMAIL_1080P.maxEdgePx)
        assertTrue(
            ShareImageProfile.EMAIL_1080P.maxEdgePx < HighPassShareImageProcessor.MAX_EMAIL_ALLOWED_EDGE_PX
        )
        assertEquals(88, ShareImageProfile.EMAIL_1080P.initialJpegQuality)
        assertNull(ShareImageProfile.EMAIL_1080P.maxCombinedBytes)
    }

    @Test
    fun `preprocessFrame converts native RGB to monochrome high-pass grayscale and downscales cleanly`() {
        val processor = HighPassShareImageProcessor(jpegEncoder = syntheticEncoder(bytesPerPixelRatio = 0.25))
        val sourceWidth = 1600
        val sourceHeight = 1200
        val pixels = IntArray(sourceWidth * sourceHeight) { index ->
            val x = index % sourceWidth
            val y = index / sourceWidth
            val r = if ((x / 16 + y / 16) % 2 == 0) 230 else 30
            val g = if (x % 8 < 4) 180 else 50
            val b = (y % 255)
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        val frame = RgbImageFrame(width = sourceWidth, height = sourceHeight, argbPixels = pixels)

        val mmsFrame = processor.preprocessFrame(frame, ShareImageProfile.MMS_768P.maxEdgePx)
        assertNotNull(mmsFrame)
        val mms = requireNotNull(mmsFrame)
        assertEquals(768, max(mms.width, mms.height))
        assertEquals(576, mms.height)
        assertMonochromeAndHighContrast(mms)

        val emailFrame = processor.preprocessFrame(frame, ShareImageProfile.EMAIL_1080P.maxEdgePx)
        val email = requireNotNull(emailFrame)
        assertEquals(1080, max(email.width, email.height))
        assertTrue(max(email.width, email.height) < HighPassShareImageProcessor.MAX_EMAIL_ALLOWED_EDGE_PX)
        assertMonochromeAndHighContrast(email)
    }

    @Test
    fun `preprocessFrame normalizes 90 degree front camera rotation before downscaling`() {
        val processor = HighPassShareImageProcessor(jpegEncoder = syntheticEncoder(bytesPerPixelRatio = 0.2))
        val rawPortrait = RgbImageFrame(
            width = 1920,
            height = 1080,
            argbPixels = IntArray(1920 * 1080) { idx ->
                val shade = if (idx % 2 == 0) 240 else 20
                (0xFF shl 24) or (shade shl 16) or (shade shl 8) or shade
            },
            rotationDegrees = 90
        )

        val upright = requireNotNull(processor.preprocessFrame(rawPortrait, maxEdgePx = 768))
        assertEquals(432, upright.width)
        assertEquals(768, upright.height)
    }

    @Test
    fun `encodeBundle steps down MMS JPEG quality from Q80 toward Q60 to keep combined size within 300 KB`() {
        val recordedQualities = mutableListOf<Int>()
        // At Q80 each 768x576 image is ~185 KB (combined 370 KB > 300 KB); at Q65 each is ~135 KB (270 KB <= 300 KB).
        val encoder = ShareJpegEncoder { width, height, _, quality ->
            recordedQualities.add(quality)
            val byteCount = ((width * height) * (quality / 185.0)).toInt()
            ByteArray(byteCount) { 0x2A }
        }
        val processor = HighPassShareImageProcessor(jpegEncoder = encoder)
        val mapFrame = checkerboardFrame(width = 1024, height = 768)
        val frontFrame = checkerboardFrame(width = 1024, height = 768)

        val encoded = processor.encodeBundle(mapFrame, frontFrame, ShareImageProfile.MMS_768P)

        assertNotNull(encoded.mapJpegBytes)
        assertNotNull(encoded.frontJpegBytes)
        assertTrue(encoded.combinedBytes <= 300 * 1024)
        assertTrue(encoded.appliedJpegQuality in 60..75)
        assertEquals(80, recordedQualities.first())
    }

    @Test
    fun `encodeBundle applies emergency downscale when Q60 alone still exceeds 300 KB MMS budget`() {
        val heavyEncoder = ShareJpegEncoder { width, height, _, _ ->
            ByteArray((width * height) / 2) { 0x11 }
        }
        val processor = HighPassShareImageProcessor(jpegEncoder = heavyEncoder)
        val mapFrame = checkerboardFrame(width = 1200, height = 900)
        val frontFrame = checkerboardFrame(width = 1200, height = 900)

        val encoded = processor.encodeBundle(mapFrame, frontFrame, ShareImageProfile.MMS_768P)

        assertTrue(encoded.combinedBytes <= 300 * 1024)
        assertEquals(60, encoded.appliedJpegQuality)
    }

    @Test
    fun `encodeBundle encodes Email at Q88 and supports map-only bundle when front camera is absent`() {
        var capturedQuality = -1
        val encoder = ShareJpegEncoder { width, height, _, quality ->
            capturedQuality = quality
            ByteArray((width * height) / 6) { 0x7F }
        }
        val processor = HighPassShareImageProcessor(jpegEncoder = encoder)
        val mapOnly = checkerboardFrame(width = 2400, height = 1800)

        val encoded = processor.encodeBundle(
            mapFrame = mapOnly,
            frontFrame = null,
            profile = ShareImageProfile.EMAIL_1080P
        )

        assertEquals(88, capturedQuality)
        assertEquals(88, encoded.appliedJpegQuality)
        assertNotNull(encoded.mapJpegBytes)
        assertNull(encoded.frontJpegBytes)
    }

    @Test
    fun `preprocessFrame rejects malformed frames cleanly without throwing`() {
        val processor = HighPassShareImageProcessor(jpegEncoder = syntheticEncoder(0.1))
        val badSize = RgbImageFrame(width = 10, height = 10, argbPixels = IntArray(5))
        val badRotation = RgbImageFrame(width = 4, height = 4, argbPixels = IntArray(16), rotationDegrees = 45)

        assertNull(processor.preprocessFrame(badSize, maxEdgePx = 768))
        assertNull(processor.preprocessFrame(badRotation, maxEdgePx = 768))
        assertNull(processor.preprocessFrame(checkerboardFrame(8, 8), maxEdgePx = 0))
    }

    private fun assertMonochromeAndHighContrast(frame: HighPassGrayscaleFrame) {
        var minChannel = 255
        var maxChannel = 0
        for (argb in frame.argbPixels) {
            val alpha = (argb ushr 24) and 0xFF
            val r = (argb shr 16) and 0xFF
            val g = (argb shr 8) and 0xFF
            val b = argb and 0xFF
            assertEquals(0xFF, alpha)
            assertEquals(r, g)
            assertEquals(g, b)
            if (r < minChannel) minChannel = r
            if (r > maxChannel) maxChannel = r
        }
        assertTrue(maxChannel - minChannel >= 200)
    }

    private fun checkerboardFrame(width: Int, height: Int): RgbImageFrame = RgbImageFrame(
        width = width,
        height = height,
        argbPixels = IntArray(width * height) { idx ->
            val x = idx % width
            val y = idx / width
            val c = if ((x / 4 + y / 4) % 2 == 0) 245 else 15
            (0xFF shl 24) or (c shl 16) or (c shl 8) or c
        }
    )

    private fun syntheticEncoder(bytesPerPixelRatio: Double): ShareJpegEncoder =
        ShareJpegEncoder { width, height, _, _ ->
            ByteArray(max(16, ((width * height) * bytesPerPixelRatio).toInt()))
        }
}

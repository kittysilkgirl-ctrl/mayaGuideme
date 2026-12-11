package maya.domain.image

import maya.domain.model.GuidanceError
import maya.domain.model.GuidanceResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for [HighPassGrayscaleProcessor] mapped to
 * `camerax-and-location-update.yaml` (`image_processing.edge_payload`).
 */
class HighPassGrayscaleProcessorTest {

    private val processor = HighPassGrayscaleProcessor()

    @Test
    fun `downscales oversized frame preserving aspect ratio to max 768px`() {
        // Given
        val width = 1536
        val height = 768
        val pixels = IntArray(width * height) { index ->
            val x = index % width
            if (x < width / 2) argb(40, 40, 40) else argb(220, 220, 220)
        }
        val frame = RgbImageFrame(width = width, height = height, argbPixels = pixels)

        // When
        val result = processor.process(frame)

        // Then
        assertTrue(result is GuidanceResult.Success)
        val processed = (result as GuidanceResult.Success).value
        assertEquals(768, processed.width)
        assertEquals(384, processed.height)
        assertEquals(SPATIAL_PREPROCESSING_TAG, processed.preprocessingTag)
        assertEquals(768 * 384, processed.lumaBytes.size)
        assertEquals(768 * 384, processed.argbPixels.size)
    }

    @Test
    fun `does not upscale frames smaller than 768px`() {
        // Given
        val frame = RgbImageFrame(
            width = 16,
            height = 12,
            argbPixels = IntArray(16 * 12) { index ->
                if (index % 2 == 0) argb(30, 80, 120) else argb(200, 190, 180)
            }
        )

        // When
        val result = processor.process(frame)

        // Then
        val processed = (result as GuidanceResult.Success).value
        assertEquals(16, processed.width)
        assertEquals(12, processed.height)
    }

    @Test
    fun `applies EXIF 90 degree rotation swapping width and height`() {
        // Given
        val pixels = IntArray(8 * 4) { idx ->
            if (idx < 8) argb(255, 255, 255) else argb(20, 20, 20)
        }
        val frame = RgbImageFrame(width = 8, height = 4, argbPixels = pixels, rotationDegrees = 90)

        // When
        val result = processor.process(frame)

        // Then
        val processed = (result as GuidanceResult.Success).value
        assertEquals(4, processed.width)
        assertEquals(8, processed.height)
    }

    @Test
    fun `converts RGB to monochrome Rec 709 grayscale and accentuates edges`() {
        // Given: pure green has higher Rec. 709 weight (0.7152) than pure blue (0.0722)
        val width = 5
        val height = 5
        val pixels = IntArray(width * height) { argb(0, 0, 200) }
        // Center pixel is bright green to trigger high-pass sharpening
        pixels[2 * width + 2] = argb(0, 220, 0)
        val frame = RgbImageFrame(width = width, height = height, argbPixels = pixels)

        // When
        val result = processor.process(frame)

        // Then
        val processed = (result as GuidanceResult.Success).value
        for (pixel in processed.argbPixels) {
            val r = (pixel shr 16) and 0xFF
            val g = (pixel shr 8) and 0xFF
            val b = pixel and 0xFF
            assertEquals(r, g)
            assertEquals(g, b)
        }
        val centerLuma = processed.lumaBytes[2 * width + 2].toInt() and 0xFF
        val cornerLuma = processed.lumaBytes[0].toInt() and 0xFF
        assertTrue(centerLuma > cornerLuma)
    }

    @Test
    fun `handles flat constant color frame without division by zero`() {
        // Given
        val frame = RgbImageFrame(
            width = 8,
            height = 8,
            argbPixels = IntArray(64) { argb(128, 128, 128) }
        )

        // When
        val result = processor.process(frame)

        // Then
        assertTrue(result is GuidanceResult.Success)
        val processed = (result as GuidanceResult.Success).value
        assertEquals(64, processed.lumaBytes.size)
        assertEquals(128, processed.lumaBytes[0].toInt() and 0xFF)
    }

    @Test
    fun `rejects empty zero-dimension mismatched buffer and unsupported rotation frames`() {
        // Given
        val zeroWidth = RgbImageFrame(0, 10, IntArray(0))
        val mismatchedSize = RgbImageFrame(4, 4, IntArray(10))
        val badRotation = RgbImageFrame(4, 4, IntArray(16), rotationDegrees = 45)

        // When / Then
        assertTrue(
            (processor.process(zeroWidth) as GuidanceResult.Failure).error is GuidanceError.ImageProcessingFailed
        )
        assertTrue(
            (processor.process(mismatchedSize) as GuidanceResult.Failure).error is GuidanceError.ImageProcessingFailed
        )
        assertTrue(
            (processor.process(badRotation) as GuidanceResult.Failure).error is GuidanceError.ImageProcessingFailed
        )
    }

    private fun argb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)
}

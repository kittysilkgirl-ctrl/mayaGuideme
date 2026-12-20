package maya.domain.sendme

import kotlin.math.roundToInt
import maya.domain.image.RgbImageFrame
import maya.domain.model.GuidanceError
import maya.domain.model.GuidanceResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM unit tests for [FullTonalGrayscaleProcessor] mapped 1:1 to
 * `okf/.okf/requirements/maya-send-me.yaml` (`hi_res_bw_dual_capture`, Scenarios 1 & 2).
 */
class FullTonalGrayscaleProcessorTest {

    private var lastRequestedQuality: Int = -1
    private var lastEncodedWidth: Int = 0
    private var lastEncodedHeight: Int = 0
    private var lastEncodedPixels: IntArray = IntArray(0)

    private val recordingJpegEncoder = GrayscaleJpegEncoder { width, height, argbPixels, quality ->
        lastEncodedWidth = width
        lastEncodedHeight = height
        lastEncodedPixels = argbPixels.copyOf()
        lastRequestedQuality = quality
        byteArrayOf(
            0xFF.toByte(),
            0xD8.toByte(),
            0xFF.toByte(),
            0xE0.toByte(),
            quality.toByte(),
            0xFF.toByte(),
            0xD9.toByte()
        )
    }

    private val processor = FullTonalGrayscaleProcessor(jpegEncoder = recordingJpegEncoder)

    @Test
    fun `downscales oversized map snapshot to max 2048px and front photo to max 1920px at JPEG 90`() {
        val mapPixels = IntArray(2560 * 1280) { argb(80, 140, 200) }
        val mapResult = processor.process(
            frame = RgbImageFrame(width = 2560, height = 1280, argbPixels = mapPixels),
            maxEdgePx = FullTonalGrayscaleProcessor.MAP_SNAPSHOT_MAX_EDGE_PX,
            fileName = "maya_map.jpg"
        )
        assertTrue(mapResult is GuidanceResult.Success)
        val mapAttachment = (mapResult as GuidanceResult.Success).value
        assertEquals(2048, mapAttachment.widthPx)
        assertEquals(1024, mapAttachment.heightPx)
        assertEquals(2048, lastEncodedWidth)
        assertEquals(1024, lastEncodedHeight)
        assertEquals(2048 * 1024, lastEncodedPixels.size)
        assertEquals(320, mapAttachment.previewWidthPx)
        assertEquals(160, mapAttachment.previewHeightPx)
        assertEquals(90, lastRequestedQuality)
        assertEquals(0xFF, mapAttachment.bytes[0].toInt() and 0xFF)
        assertEquals(0xD8, mapAttachment.bytes[1].toInt() and 0xFF)

        val frontPixels = IntArray(2400 * 1800) { argb(180, 120, 90) }
        val frontResult = processor.process(
            frame = RgbImageFrame(width = 2400, height = 1800, argbPixels = frontPixels),
            maxEdgePx = FullTonalGrayscaleProcessor.FRONT_CAMERA_MAX_EDGE_PX,
            fileName = "maya_front.jpg"
        )
        val frontAttachment = (frontResult as GuidanceResult.Success).value
        assertEquals(1920, frontAttachment.widthPx)
        assertEquals(1440, frontAttachment.heightPx)
        assertEquals(1920, lastEncodedWidth)
        assertEquals(1440, lastEncodedHeight)
        assertEquals(90, lastRequestedQuality)
    }

    @Test
    fun `preserves exact full-tonal Rec 709 luminance without high-pass edge convolution`() {
        // Given: a 5x5 frame with mid-tone background and one bright pixel in the center.
        // High-pass convolution + contrast stretch would alter surrounding neighbors to 0/255;
        // FullTonalGrayscaleProcessor MUST preserve exact natural Rec. 709 tones!
        val width = 5
        val height = 5
        val bgR = 60
        val bgG = 110
        val bgB = 150
        val expectedBgLuma = (0.2126 * bgR + 0.7152 * bgG + 0.0722 * bgB).roundToInt()
        val centerR = 240
        val centerG = 190
        val centerB = 50
        val expectedCenterLuma = (0.2126 * centerR + 0.7152 * centerG + 0.0722 * centerB).roundToInt()

        val pixels = IntArray(width * height) { argb(bgR, bgG, bgB) }
        pixels[2 * width + 2] = argb(centerR, centerG, centerB)

        // When
        val result = processor.process(
            frame = RgbImageFrame(width = width, height = height, argbPixels = pixels),
            maxEdgePx = FullTonalGrayscaleProcessor.MAP_SNAPSHOT_MAX_EDGE_PX,
            fileName = "tonal_check.jpg"
        )

        // Then
        val attachment = (result as GuidanceResult.Success).value
        assertEquals(width * height, lastEncodedPixels.size)
        for (idx in lastEncodedPixels.indices) {
            val px = lastEncodedPixels[idx]
            val r = (px shr 16) and 0xFF
            val g = (px shr 8) and 0xFF
            val b = px and 0xFF
            assertEquals(r, g)
            assertEquals(g, b)
            val expected = if (idx == 2 * width + 2) expectedCenterLuma else expectedBgLuma
            assertEquals(expected, r)
            assertEquals(px, attachment.previewArgbPixels[idx])
        }
    }

    @Test
    fun `applies EXIF 90 and 270 degree upright rotations swapping dimensions`() {
        val frame90 = RgbImageFrame(
            width = 12,
            height = 6,
            argbPixels = IntArray(72) { argb(100, 150, 200) },
            rotationDegrees = 90
        )
        val res90 = (processor.process(frame90, 1920, "rot90.jpg") as GuidanceResult.Success).value
        assertEquals(6, res90.widthPx)
        assertEquals(12, res90.heightPx)

        val frame270 = frame90.copy(rotationDegrees = 270)
        val res270 = (processor.process(frame270, 1920, "rot270.jpg") as GuidanceResult.Success).value
        assertEquals(6, res270.widthPx)
        assertEquals(12, res270.heightPx)
    }

    @Test
    fun `rejects malformed dimensions blank filename invalid rotation and encoder failure`() {
        val validFrame = RgbImageFrame(4, 4, IntArray(16) { argb(50, 50, 50) })
        assertTrue(
            (processor.process(RgbImageFrame(0, 4, IntArray(0)), 1920, "a.jpg") as GuidanceResult.Failure)
                .error is GuidanceError.ImageProcessingFailed
        )
        assertTrue(
            (processor.process(validFrame, 1920, "   ") as GuidanceResult.Failure)
                .error is GuidanceError.ImageProcessingFailed
        )
        assertTrue(
            (processor.process(validFrame.copy(rotationDegrees = 33), 1920, "a.jpg") as GuidanceResult.Failure)
                .error is GuidanceError.ImageProcessingFailed
        )
        val failingProcessor = FullTonalGrayscaleProcessor { _, _, _, _ -> null }
        assertTrue(
            (failingProcessor.process(validFrame, 1920, "a.jpg") as GuidanceResult.Failure)
                .error is GuidanceError.ImageProcessingFailed
        )
    }

    private fun argb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)
}

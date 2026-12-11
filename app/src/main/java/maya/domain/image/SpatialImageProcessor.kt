package maya.domain.image

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import maya.domain.model.GuidanceError
import maya.domain.model.GuidanceResult

/**
 * Contract for converting raw RGB frames into 768px edge-enhanced single-channel grayscale frames.
 */
interface SpatialImageProcessor {
    /**
     * Processes [frame] through orientation normalization, aspect-preserving downscale (<= 768px),
     * Rec. 709 luma grayscale conversion, 3x3 high-pass convolution, and contrast stretching.
     * Returns [GuidanceResult.Failure] with [GuidanceError.ImageProcessingFailed] for malformed inputs.
     *
     * Verified by:
     * - HighPassGrayscaleProcessorTest.`downscales oversized frame preserving aspect ratio to max 768px`
     * - HighPassGrayscaleProcessorTest.`does not upscale frames smaller than 768px`
     * - HighPassGrayscaleProcessorTest.`applies EXIF 90 degree rotation swapping width and height`
     * - HighPassGrayscaleProcessorTest.`converts RGB to monochrome Rec 709 grayscale and accentuates edges`
     * - HighPassGrayscaleProcessorTest.`handles flat constant color frame without division by zero`
     * - HighPassGrayscaleProcessorTest.`rejects empty zero-dimension mismatched buffer and unsupported rotation frames`
     */
    fun process(frame: RgbImageFrame): GuidanceResult<ProcessedGrayscaleFrame>
}

/**
 * Pure-Kotlin 768px Rec. 709 high-pass grayscale spatial preprocessing pipeline
 * per `camerax-and-location-update.yaml`.
 */
class HighPassGrayscaleProcessor(
    private val maxEdgePx: Int = SPATIAL_MAX_EDGE_PX
) : SpatialImageProcessor {

    /**
     * Executes the complete 5-stage pixel pipeline on [frame].
     * Validates dimensions, pixel buffer length, and EXIF rotation before allocating output buffers.
     *
     * Verified by:
     * - HighPassGrayscaleProcessorTest.`downscales oversized frame preserving aspect ratio to max 768px`
     * - HighPassGrayscaleProcessorTest.`does not upscale frames smaller than 768px`
     * - HighPassGrayscaleProcessorTest.`applies EXIF 90 degree rotation swapping width and height`
     * - HighPassGrayscaleProcessorTest.`converts RGB to monochrome Rec 709 grayscale and accentuates edges`
     * - HighPassGrayscaleProcessorTest.`handles flat constant color frame without division by zero`
     * - HighPassGrayscaleProcessorTest.`rejects empty zero-dimension mismatched buffer and unsupported rotation frames`
     */
    override fun process(frame: RgbImageFrame): GuidanceResult<ProcessedGrayscaleFrame> {
        val validationError = validateFrame(frame)
        if (validationError != null) {
            return GuidanceResult.Failure(GuidanceError.ImageProcessingFailed(validationError))
        }
        val upright = rotateIfNeeded(frame)
        val scaled = downscaleIfNeeded(upright, maxEdgePx)
        val luma = toRec709Luma(scaled.argbPixels)
        val sharpened = applyHighPassKernel(luma, scaled.width, scaled.height)
        val normalized = applyContrastStretch(sharpened)
        val lumaBytes = ByteArray(normalized.size) { idx -> normalized[idx].toByte() }
        val argbPixels = IntArray(normalized.size) { idx -> packGrayscaleArgb(normalized[idx]) }

        return GuidanceResult.Success(
            ProcessedGrayscaleFrame(
                width = scaled.width,
                height = scaled.height,
                lumaBytes = lumaBytes,
                argbPixels = argbPixels,
                preprocessingTag = SPATIAL_PREPROCESSING_TAG
            )
        )
    }

    /**
     * Validates non-empty positive dimensions, exact pixel buffer length, and right-angle rotation.
     *
     * Verified by:
     * - HighPassGrayscaleProcessorTest.`rejects empty zero-dimension mismatched buffer and unsupported rotation frames`
     */
    private fun validateFrame(frame: RgbImageFrame): String? {
        val expectedPixels = frame.width.toLong() * frame.height.toLong()
        return when {
            frame.width <= 0 || frame.height <= 0 -> "Image dimensions must be positive"
            frame.argbPixels.isEmpty() || frame.argbPixels.size.toLong() != expectedPixels ->
                "Image pixel buffer size does not match width * height"
            frame.rotationDegrees !in VALID_ROTATIONS ->
                "Unsupported EXIF rotation: ${frame.rotationDegrees}"
            else -> null
        }
    }

    /**
     * Applies clockwise EXIF rotation (`0`, `90`, `180`, `270` degrees) to [frame].
     *
     * Verified by:
     * - HighPassGrayscaleProcessorTest.`applies EXIF 90 degree rotation swapping width and height`
     */
    private fun rotateIfNeeded(frame: RgbImageFrame): RgbImageFrame {
        if (frame.rotationDegrees == ROTATION_0) return frame
        val srcW = frame.width
        val srcH = frame.height
        val swapDims = frame.rotationDegrees == ROTATION_90 || frame.rotationDegrees == ROTATION_270
        val dstW = if (swapDims) srcH else srcW
        val dstH = if (swapDims) srcW else srcH
        val dst = IntArray(dstW * dstH)

        for (y in 0 until srcH) {
            for (x in 0 until srcW) {
                val pixel = frame.argbPixels[y * srcW + x]
                val dstIdx = when (frame.rotationDegrees) {
                    ROTATION_90 -> x * dstW + (srcH - 1 - y)
                    ROTATION_180 -> (srcH - 1 - y) * dstW + (srcW - 1 - x)
                    else -> (srcW - 1 - x) * dstW + y
                }
                dst[dstIdx] = pixel
            }
        }
        return RgbImageFrame(width = dstW, height = dstH, argbPixels = dst, rotationDegrees = ROTATION_0)
    }

    /**
     * Aspect-preserving bilinear downscale so the longest edge equals [maxEdge].
     * Frames already within [maxEdge] are returned unchanged without upscaling.
     *
     * Verified by:
     * - HighPassGrayscaleProcessorTest.`downscales oversized frame preserving aspect ratio to max 768px`
     * - HighPassGrayscaleProcessorTest.`does not upscale frames smaller than 768px`
     */
    private fun downscaleIfNeeded(frame: RgbImageFrame, maxEdge: Int): RgbImageFrame {
        val longest = max(frame.width, frame.height)
        if (longest <= maxEdge) return frame

        val scale = maxEdge.toDouble() / longest.toDouble()
        val dstW = max(1, (frame.width * scale).roundToInt())
        val dstH = max(1, (frame.height * scale).roundToInt())
        val dst = IntArray(dstW * dstH)
        val xRatio = if (dstW > 1) (frame.width - 1).toDouble() / (dstW - 1).toDouble() else 0.0
        val yRatio = if (dstH > 1) (frame.height - 1).toDouble() / (dstH - 1).toDouble() else 0.0

        for (y in 0 until dstH) {
            val srcY = y * yRatio
            val y0 = srcY.toInt()
            val y1 = min(y0 + 1, frame.height - 1)
            val wy = srcY - y0
            for (x in 0 until dstW) {
                val srcX = x * xRatio
                val x0 = srcX.toInt()
                val x1 = min(x0 + 1, frame.width - 1)
                val wx = srcX - x0
                val bounds = BilinearSampleBounds(x0, x1, y0, y1, wx, wy)
                dst[y * dstW + x] = sampleBilinear(frame, bounds)
            }
        }
        return RgbImageFrame(width = dstW, height = dstH, argbPixels = dst)
    }

    /**
     * Computes a bilinearly interpolated ARGB pixel from four neighboring samples.
     *
     * Verified by:
     * - HighPassGrayscaleProcessorTest.`downscales oversized frame preserving aspect ratio to max 768px`
     */
    private fun sampleBilinear(frame: RgbImageFrame, bounds: BilinearSampleBounds): Int {
        val corners = ChannelCorners(
            p00 = frame.argbPixels[bounds.y0 * frame.width + bounds.x0],
            p10 = frame.argbPixels[bounds.y0 * frame.width + bounds.x1],
            p01 = frame.argbPixels[bounds.y1 * frame.width + bounds.x0],
            p11 = frame.argbPixels[bounds.y1 * frame.width + bounds.x1]
        )

        val r = interpolateChannel(corners, SHIFT_RED, bounds.wx, bounds.wy)
        val g = interpolateChannel(corners, SHIFT_GREEN, bounds.wx, bounds.wy)
        val b = interpolateChannel(corners, SHIFT_BLUE, bounds.wx, bounds.wy)
        return OPAQUE_ALPHA or (r shl SHIFT_RED) or (g shl SHIFT_GREEN) or b
    }

    /**
     * Interpolates a single 8-bit color channel across four ARGB corner pixels.
     *
     * Verified by:
     * - HighPassGrayscaleProcessorTest.`downscales oversized frame preserving aspect ratio to max 768px`
     */
    private fun interpolateChannel(
        corners: ChannelCorners,
        shift: Int,
        wx: Double,
        wy: Double
    ): Int {
        val c00 = (corners.p00 shr shift) and CHANNEL_MASK
        val c10 = (corners.p10 shr shift) and CHANNEL_MASK
        val c01 = (corners.p01 shr shift) and CHANNEL_MASK
        val c11 = (corners.p11 shr shift) and CHANNEL_MASK
        val top = c00 * (1.0 - wx) + c10 * wx
        val bottom = c01 * (1.0 - wx) + c11 * wx
        return (top * (1.0 - wy) + bottom * wy).roundToInt().coerceIn(0, MAX_CHANNEL_VALUE)
    }

    private data class BilinearSampleBounds(
        val x0: Int,
        val x1: Int,
        val y0: Int,
        val y1: Int,
        val wx: Double,
        val wy: Double
    )

    private data class ChannelCorners(
        val p00: Int,
        val p10: Int,
        val p01: Int,
        val p11: Int
    )

    /**
     * Converts ARGB pixels into single-channel Rec. 709 luma `[0, 255]`.
     *
     * Verified by:
     * - HighPassGrayscaleProcessorTest.`converts RGB to monochrome Rec 709 grayscale and accentuates edges`
     */
    private fun toRec709Luma(argbPixels: IntArray): IntArray = IntArray(argbPixels.size) { idx ->
        val pixel = argbPixels[idx]
        val r = (pixel shr SHIFT_RED) and CHANNEL_MASK
        val g = (pixel shr SHIFT_GREEN) and CHANNEL_MASK
        val b = pixel and CHANNEL_MASK
        (LUMA_RED * r + LUMA_GREEN * g + LUMA_BLUE * b).roundToInt().coerceIn(0, MAX_CHANNEL_VALUE)
    }

    /**
     * Applies the 3x3 high-pass sharpening kernel (center 5, orthogonal -1, corners 0)
     * clamped to `[0, 255]` to accentuate signage lettering and architectural edges.
     *
     * Verified by:
     * - HighPassGrayscaleProcessorTest.`converts RGB to monochrome Rec 709 grayscale and accentuates edges`
     */
    private fun applyHighPassKernel(luma: IntArray, width: Int, height: Int): IntArray {
        val output = IntArray(luma.size)
        for (y in 0 until height) {
            val yUp = max(0, y - 1)
            val yDown = min(height - 1, y + 1)
            for (x in 0 until width) {
                val xLeft = max(0, x - 1)
                val xRight = min(width - 1, x + 1)
                val center = luma[y * width + x]
                val sharpened = KERNEL_CENTER_WEIGHT * center -
                    luma[yUp * width + x] -
                    luma[yDown * width + x] -
                    luma[y * width + xLeft] -
                    luma[y * width + xRight]
                output[y * width + x] = sharpened.coerceIn(0, MAX_CHANNEL_VALUE)
            }
        }
        return output
    }

    /**
     * Stretches luma dynamic range to `[0, 255]` so backlit or low-contrast signs stay legible.
     * Flat frames (`min == max`) are preserved cleanly without division by zero.
     *
     * Verified by:
     * - HighPassGrayscaleProcessorTest.`handles flat constant color frame without division by zero`
     * - HighPassGrayscaleProcessorTest.`converts RGB to monochrome Rec 709 grayscale and accentuates edges`
     */
    private fun applyContrastStretch(luma: IntArray): IntArray {
        var minVal = MAX_CHANNEL_VALUE
        var maxVal = 0
        for (value in luma) {
            if (value < minVal) minVal = value
            if (value > maxVal) maxVal = value
        }
        val span = maxVal - minVal
        if (span <= 0) return luma

        return IntArray(luma.size) { idx ->
            (((luma[idx] - minVal) * MAX_CHANNEL_VALUE.toDouble()) / span.toDouble())
                .roundToInt()
                .coerceIn(0, MAX_CHANNEL_VALUE)
        }
    }

    /**
     * Packs a single 8-bit grayscale value into an opaque ARGB integer (`0xFFYYYYYY`).
     *
     * Verified by:
     * - HighPassGrayscaleProcessorTest.`converts RGB to monochrome Rec 709 grayscale and accentuates edges`
     */
    private fun packGrayscaleArgb(luma: Int): Int {
        val v = luma and CHANNEL_MASK
        return OPAQUE_ALPHA or (v shl SHIFT_RED) or (v shl SHIFT_GREEN) or v
    }

    private companion object {
        const val ROTATION_0 = 0
        const val ROTATION_90 = 90
        const val ROTATION_180 = 180
        const val ROTATION_270 = 270
        val VALID_ROTATIONS = setOf(ROTATION_0, ROTATION_90, ROTATION_180, ROTATION_270)
        const val CHANNEL_MASK = 0xFF
        const val MAX_CHANNEL_VALUE = 255
        const val OPAQUE_ALPHA = 0xFF shl 24
        const val SHIFT_RED = 16
        const val SHIFT_GREEN = 8
        const val SHIFT_BLUE = 0
        const val LUMA_RED = 0.2126
        const val LUMA_GREEN = 0.7152
        const val LUMA_BLUE = 0.0722
        const val KERNEL_CENTER_WEIGHT = 5
    }
}

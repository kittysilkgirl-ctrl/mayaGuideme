package maya.domain.sendme

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import maya.domain.image.RgbImageFrame
import maya.domain.model.GuidanceError
import maya.domain.model.GuidanceResult

/**
 * Pure-Kotlin high-resolution full-tonal Rec. 709 luminance grayscale processor for `MayaSendMe`
 * (`maya-send-me.yaml` Scenarios 1 & 2).
 *
 * Performs clockwise EXIF upright rotation (`0`, `90`, `180`, `270`), aspect-preserving bilinear
 * downscale (`maxEdgePx = 2048` for map snapshots, `1920` for front-camera photos), and exact
 * Rec. 709 monochrome conversion (`R = G = B = round(0.2126*R + 0.7152*G + 0.0722*B)`) WITHOUT
 * the 768px high-pass edge convolution filter used for cloud `maya-spatial-edge` uploads.
 */
class FullTonalGrayscaleProcessor(
    private val jpegEncoder: GrayscaleJpegEncoder
) {

    /**
     * Converts [frame] into a quality-90 B&W JPEG [MayaSendMeImageAttachment] clamped to [maxEdgePx]
     * alongside a compact preview ARGB buffer (`<= 320px`) for composer rendering.
     */
    fun process(
        frame: RgbImageFrame,
        maxEdgePx: Int,
        fileName: String
    ): GuidanceResult<MayaSendMeImageAttachment> {
        val validationError = validateInputs(frame, maxEdgePx, fileName)
        return if (validationError != null) {
            GuidanceResult.Failure(GuidanceError.ImageProcessingFailed(validationError))
        } else {
            encodeGrayscaleAttachment(frame, maxEdgePx, fileName)
        }
    }

    private fun encodeGrayscaleAttachment(
        frame: RgbImageFrame,
        maxEdgePx: Int,
        fileName: String
    ): GuidanceResult<MayaSendMeImageAttachment> {
        val upright = rotateIfNeeded(frame)
        val scaled = downscaleIfNeeded(upright, maxEdgePx)
        val grayPixels = toFullTonalRec709Argb(scaled.argbPixels)
        val grayFrame = RgbImageFrame(
            width = scaled.width,
            height = scaled.height,
            argbPixels = grayPixels
        )
        val previewFrame = downscaleIfNeeded(grayFrame, PREVIEW_MAX_EDGE_PX)
        val jpegBytes = jpegEncoder.encodeJpeg(
            width = scaled.width,
            height = scaled.height,
            argbPixels = grayPixels,
            quality = JPEG_QUALITY_90
        )
        return if (jpegBytes == null || jpegBytes.isEmpty()) {
            GuidanceResult.Failure(
                GuidanceError.ImageProcessingFailed("Full-tonal B&W JPEG encoding failed")
            )
        } else {
            GuidanceResult.Success(
                MayaSendMeImageAttachment(
                    bytes = jpegBytes,
                    widthPx = scaled.width,
                    heightPx = scaled.height,
                    previewArgbPixels = previewFrame.argbPixels,
                    fileName = fileName,
                    previewWidthPx = previewFrame.width,
                    previewHeightPx = previewFrame.height
                )
            )
        }
    }

    private fun validateInputs(
        frame: RgbImageFrame,
        maxEdgePx: Int,
        fileName: String
    ): String? {
        val expectedPixels = frame.width.toLong() * frame.height.toLong()
        return when {
            maxEdgePx <= 0 -> "maxEdgePx must be positive"
            fileName.isBlank() -> "Attachment fileName must not be blank"
            frame.width <= 0 || frame.height <= 0 -> "Image dimensions must be positive"
            frame.argbPixels.isEmpty() || frame.argbPixels.size.toLong() != expectedPixels ->
                "Image pixel buffer size does not match width * height"
            frame.rotationDegrees !in VALID_ROTATIONS ->
                "Unsupported EXIF rotation: ${frame.rotationDegrees}"
            else -> null
        }
    }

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
                dst[y * dstW + x] = sampleBilinear(frame, BilinearBounds(x0, x1, y0, y1, wx, wy))
            }
        }
        return RgbImageFrame(width = dstW, height = dstH, argbPixels = dst)
    }

    private fun sampleBilinear(frame: RgbImageFrame, bounds: BilinearBounds): Int {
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

    private fun toFullTonalRec709Argb(argbPixels: IntArray): IntArray =
        IntArray(argbPixels.size) { idx ->
            val pixel = argbPixels[idx]
            val r = (pixel shr SHIFT_RED) and CHANNEL_MASK
            val g = (pixel shr SHIFT_GREEN) and CHANNEL_MASK
            val b = pixel and CHANNEL_MASK
            val luma = (LUMA_RED * r + LUMA_GREEN * g + LUMA_BLUE * b)
                .roundToInt()
                .coerceIn(0, MAX_CHANNEL_VALUE)
            OPAQUE_ALPHA or (luma shl SHIFT_RED) or (luma shl SHIFT_GREEN) or luma
        }

    private data class BilinearBounds(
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

    companion object {
        const val MAP_SNAPSHOT_MAX_EDGE_PX = 2048
        const val FRONT_CAMERA_MAX_EDGE_PX = 1920
        const val PREVIEW_MAX_EDGE_PX = 320
        const val JPEG_QUALITY_90 = 90

        private const val ROTATION_0 = 0
        private const val ROTATION_90 = 90
        private const val ROTATION_180 = 180
        private const val ROTATION_270 = 270
        private val VALID_ROTATIONS = setOf(ROTATION_0, ROTATION_90, ROTATION_180, ROTATION_270)
        private const val CHANNEL_MASK = 0xFF
        private const val MAX_CHANNEL_VALUE = 255
        private const val OPAQUE_ALPHA = 0xFF shl 24
        private const val SHIFT_RED = 16
        private const val SHIFT_GREEN = 8
        private const val SHIFT_BLUE = 0
        private const val LUMA_RED = 0.2126
        private const val LUMA_GREEN = 0.7152
        private const val LUMA_BLUE = 0.0722
    }
}

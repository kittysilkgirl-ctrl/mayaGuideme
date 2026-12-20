package maya.domain.share

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import maya.domain.image.RgbImageFrame

/**
 * Monochrome B&W high-pass frame ready for EXIF-free JPEG encoding.
 */
data class HighPassGrayscaleFrame(
    val width: Int,
    val height: Int,
    val argbPixels: IntArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is HighPassGrayscaleFrame) return false
        return width == other.width &&
            height == other.height &&
            argbPixels.contentEquals(other.argbPixels)
    }

    override fun hashCode(): Int {
        var result = width
        result = HASH_MULTIPLIER * result + height
        result = HASH_MULTIPLIER * result + argbPixels.contentHashCode()
        return result
    }

    private companion object {
        private const val HASH_MULTIPLIER = 31
    }
}

/**
 * Encoded JPEG bytes for an optional map snapshot and optional front-camera frame.
 */
class EncodedShareImages(
    val mapJpegBytes: ByteArray?,
    val frontJpegBytes: ByteArray?,
    val appliedJpegQuality: Int
) {
    val combinedBytes: Int
        get() = (mapJpegBytes?.size ?: 0) + (frontJpegBytes?.size ?: 0)
}

/**
 * Pure-Kotlin B&W high-pass snapshot processor enforcing Section 2.D's strict pipeline order:
 * 1. Orientation normalization (`0`, `90`, `180`, `270` degrees).
 * 2. Native-resolution luminance grayscale (`Y = 0.299R + 0.587G + 0.114B`).
 * 3. Full-resolution 3x3 high-pass structural edge filter + dynamic-range contrast stretch.
 * 4. High-quality bilinear downscale to `profile.maxEdgePx` (`768px` MMS / `1080px < 2160px` Email).
 * 5. Raw EXIF metadata stripped by encoding fresh monochrome pixel buffers with adaptive carrier
 *    budgeting (`Q80..Q60` keeping combined MMS size `<= 300 KB`).
 */
class HighPassShareImageProcessor(
    private val jpegEncoder: ShareJpegEncoder
) {

    fun preprocessFrame(frame: RgbImageFrame, maxEdgePx: Int): HighPassGrayscaleFrame? {
        if (!isValidFrame(frame) || maxEdgePx <= 0) return null
        val upright = HighPassPixelOps.rotateIfNeeded(frame)
        val nativeLuma = HighPassPixelOps.toLuminance(upright.argbPixels)
        val highPassLuma = HighPassPixelOps.applyHighPassAndStretch(
            luma = nativeLuma,
            width = upright.width,
            height = upright.height
        )
        return HighPassPixelOps.downscaleLumaToArgb(
            luma = highPassLuma,
            srcWidth = upright.width,
            srcHeight = upright.height,
            maxEdgePx = maxEdgePx
        )
    }

    fun encodeBundle(
        mapFrame: RgbImageFrame?,
        frontFrame: RgbImageFrame?,
        profile: ShareImageProfile
    ): EncodedShareImages {
        val processedMap = mapFrame?.let { preprocessFrame(it, profile.maxEdgePx) }
        val processedFront = frontFrame?.let { preprocessFrame(it, profile.maxEdgePx) }
        val budgetLimit = profile.maxCombinedBytes
        return if (budgetLimit == null) {
            encodeAtQuality(processedMap, processedFront, profile.initialJpegQuality)
        } else {
            encodeWithinBudget(processedMap, processedFront, profile, budgetLimit)
        }
    }

    private fun encodeWithinBudget(
        mapFrame: HighPassGrayscaleFrame?,
        frontFrame: HighPassGrayscaleFrame?,
        profile: ShareImageProfile,
        budgetLimit: Int
    ): EncodedShareImages {
        var quality = profile.initialJpegQuality
        val step = max(1, profile.jpegQualityStep)
        var candidate = encodeAtQuality(mapFrame, frontFrame, quality)
        while (candidate.combinedBytes > budgetLimit && quality - step >= profile.minJpegQuality) {
            quality -= step
            candidate = encodeAtQuality(mapFrame, frontFrame, quality)
        }
        return if (candidate.combinedBytes <= budgetLimit) {
            candidate
        } else {
            shrinkFurtherToFitBudget(mapFrame, frontFrame, profile.minJpegQuality, budgetLimit, candidate)
        }
    }

    private fun shrinkFurtherToFitBudget(
        mapFrame: HighPassGrayscaleFrame?,
        frontFrame: HighPassGrayscaleFrame?,
        minQuality: Int,
        budgetLimit: Int,
        fallback: EncodedShareImages
    ): EncodedShareImages {
        var current = fallback
        for (edge in EMERGENCY_BUDGET_EDGES) {
            if (current.combinedBytes <= budgetLimit) break
            val shrunkMap = mapFrame?.let { HighPassPixelOps.rescaleGrayscaleArgb(it, edge) }
            val shrunkFront = frontFrame?.let { HighPassPixelOps.rescaleGrayscaleArgb(it, edge) }
            current = encodeAtQuality(shrunkMap, shrunkFront, minQuality)
        }
        return current
    }

    private fun encodeAtQuality(
        mapFrame: HighPassGrayscaleFrame?,
        frontFrame: HighPassGrayscaleFrame?,
        quality: Int
    ): EncodedShareImages = EncodedShareImages(
        mapJpegBytes = mapFrame?.let {
            jpegEncoder.encodeGrayscaleArgb(it.width, it.height, it.argbPixels, quality)
        },
        frontJpegBytes = frontFrame?.let {
            jpegEncoder.encodeGrayscaleArgb(it.width, it.height, it.argbPixels, quality)
        },
        appliedJpegQuality = quality
    )

    private fun isValidFrame(frame: RgbImageFrame): Boolean {
        val expected = frame.width.toLong() * frame.height.toLong()
        return frame.width > 0 &&
            frame.height > 0 &&
            frame.argbPixels.isNotEmpty() &&
            frame.argbPixels.size.toLong() == expected &&
            frame.rotationDegrees in VALID_ROTATIONS
    }

    companion object {
        const val MAX_EMAIL_ALLOWED_EDGE_PX = 2160
        private val VALID_ROTATIONS = setOf(0, 90, 180, 270)
        private val EMERGENCY_BUDGET_EDGES = intArrayOf(600, 480, 360, 256)
    }
}

private object HighPassPixelOps {

    private const val LUMA_RED = 0.299
    private const val LUMA_GREEN = 0.587
    private const val LUMA_BLUE = 0.114
    private const val KERNEL_CENTER_WEIGHT = 5
    private const val MAX_CHANNEL = 255
    private const val CHANNEL_MASK = 0xFF
    private const val SHIFT_ALPHA = 24
    private const val SHIFT_RED = 16
    private const val SHIFT_GREEN = 8
    private const val ROTATION_90 = 90
    private const val ROTATION_180 = 180
    private const val ROTATION_270 = 270
    private const val OPAQUE_ALPHA = CHANNEL_MASK shl SHIFT_ALPHA

    fun rotateIfNeeded(frame: RgbImageFrame): RgbImageFrame {
        if (frame.rotationDegrees == 0) return frame
        val srcW = frame.width
        val srcH = frame.height
        val swap = frame.rotationDegrees == ROTATION_90 || frame.rotationDegrees == ROTATION_270
        val dstW = if (swap) srcH else srcW
        val dstH = if (swap) srcW else srcH
        val dst = IntArray(dstW * dstH)
        for (y in 0 until srcH) {
            for (x in 0 until srcW) {
                val dstIdx = when (frame.rotationDegrees) {
                    ROTATION_90 -> x * dstW + (srcH - 1 - y)
                    ROTATION_180 -> (srcH - 1 - y) * dstW + (srcW - 1 - x)
                    else -> (srcW - 1 - x) * dstW + y
                }
                dst[dstIdx] = frame.argbPixels[y * srcW + x]
            }
        }
        return RgbImageFrame(width = dstW, height = dstH, argbPixels = dst)
    }

    fun toLuminance(argbPixels: IntArray): IntArray = IntArray(argbPixels.size) { idx ->
        val px = argbPixels[idx]
        val r = (px shr SHIFT_RED) and CHANNEL_MASK
        val g = (px shr SHIFT_GREEN) and CHANNEL_MASK
        val b = px and CHANNEL_MASK
        (LUMA_RED * r + LUMA_GREEN * g + LUMA_BLUE * b).roundToInt().coerceIn(0, MAX_CHANNEL)
    }

    fun applyHighPassAndStretch(luma: IntArray, width: Int, height: Int): IntArray {
        val sharpened = IntArray(luma.size)
        var minVal = MAX_CHANNEL
        var maxVal = 0
        for (y in 0 until height) {
            val yUp = max(0, y - 1)
            val yDown = min(height - 1, y + 1)
            for (x in 0 until width) {
                val xLeft = max(0, x - 1)
                val xRight = min(width - 1, x + 1)
                val value = (
                    KERNEL_CENTER_WEIGHT * luma[y * width + x] -
                        luma[yUp * width + x] -
                        luma[yDown * width + x] -
                        luma[y * width + xLeft] -
                        luma[y * width + xRight]
                    ).coerceIn(0, MAX_CHANNEL)
                sharpened[y * width + x] = value
                if (value < minVal) minVal = value
                if (value > maxVal) maxVal = value
            }
        }
        val span = maxVal - minVal
        return if (span <= 0) {
            sharpened
        } else {
            IntArray(sharpened.size) { idx ->
                (((sharpened[idx] - minVal) * MAX_CHANNEL.toDouble()) / span.toDouble())
                    .roundToInt()
                    .coerceIn(0, MAX_CHANNEL)
            }
        }
    }

    fun downscaleLumaToArgb(
        luma: IntArray,
        srcWidth: Int,
        srcHeight: Int,
        maxEdgePx: Int
    ): HighPassGrayscaleFrame {
        val longest = max(srcWidth, srcHeight)
        if (longest <= maxEdgePx) {
            val packed = IntArray(luma.size) { idx -> packGray(luma[idx]) }
            return HighPassGrayscaleFrame(width = srcWidth, height = srcHeight, argbPixels = packed)
        }
        val scale = maxEdgePx.toDouble() / longest.toDouble()
        val dstW = max(1, (srcWidth * scale).roundToInt())
        val dstH = max(1, (srcHeight * scale).roundToInt())
        val xRatio = if (dstW > 1) (srcWidth - 1).toDouble() / (dstW - 1).toDouble() else 0.0
        val yRatio = if (dstH > 1) (srcHeight - 1).toDouble() / (dstH - 1).toDouble() else 0.0
        val dst = IntArray(dstW * dstH)
        for (y in 0 until dstH) {
            val srcY = y * yRatio
            val y0 = srcY.toInt()
            val y1 = min(y0 + 1, srcHeight - 1)
            val wy = srcY - y0
            for (x in 0 until dstW) {
                val srcX = x * xRatio
                val x0 = srcX.toInt()
                val x1 = min(x0 + 1, srcWidth - 1)
                val wx = srcX - x0
                val top = luma[y0 * srcWidth + x0] * (1.0 - wx) + luma[y0 * srcWidth + x1] * wx
                val bot = luma[y1 * srcWidth + x0] * (1.0 - wx) + luma[y1 * srcWidth + x1] * wx
                val v = (top * (1.0 - wy) + bot * wy).roundToInt().coerceIn(0, MAX_CHANNEL)
                dst[y * dstW + x] = packGray(v)
            }
        }
        return HighPassGrayscaleFrame(width = dstW, height = dstH, argbPixels = dst)
    }

    fun rescaleGrayscaleArgb(
        source: HighPassGrayscaleFrame,
        maxEdgePx: Int
    ): HighPassGrayscaleFrame {
        val luma = IntArray(source.argbPixels.size) { idx -> source.argbPixels[idx] and CHANNEL_MASK }
        return downscaleLumaToArgb(luma, source.width, source.height, maxEdgePx)
    }

    private fun packGray(v: Int): Int {
        val clamped = v and CHANNEL_MASK
        return OPAQUE_ALPHA or (clamped shl SHIFT_RED) or (clamped shl SHIFT_GREEN) or clamped
    }
}

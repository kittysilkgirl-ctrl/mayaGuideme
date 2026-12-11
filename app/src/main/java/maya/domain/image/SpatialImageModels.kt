package maya.domain.image

const val SPATIAL_PREPROCESSING_TAG = "high-pass-grayscale-768"
const val SPATIAL_MAX_EDGE_PX = 768
const val SPATIAL_JPEG_MIME_TYPE = "image/jpeg"

/**
 * Platform-independent ARGB pixel buffer representing a raw captured camera frame.
 */
data class RgbImageFrame(
    val width: Int,
    val height: Int,
    val argbPixels: IntArray,
    val rotationDegrees: Int = 0
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RgbImageFrame) return false
        return width == other.width &&
            height == other.height &&
            rotationDegrees == other.rotationDegrees &&
            argbPixels.contentEquals(other.argbPixels)
    }

    override fun hashCode(): Int {
        var result = width
        result = 31 * result + height
        result = 31 * result + rotationDegrees
        result = 31 * result + argbPixels.contentHashCode()
        return result
    }
}

/**
 * Output of the 768px Rec. 709 high-pass grayscale spatial preprocessing pipeline.
 */
data class ProcessedGrayscaleFrame(
    val width: Int,
    val height: Int,
    val lumaBytes: ByteArray,
    val argbPixels: IntArray,
    val preprocessingTag: String = SPATIAL_PREPROCESSING_TAG
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ProcessedGrayscaleFrame) return false
        return width == other.width &&
            height == other.height &&
            preprocessingTag == other.preprocessingTag &&
            lumaBytes.contentEquals(other.lumaBytes) &&
            argbPixels.contentEquals(other.argbPixels)
    }

    override fun hashCode(): Int {
        var result = width
        result = 31 * result + height
        result = 31 * result + preprocessingTag.hashCode()
        result = 31 * result + lumaBytes.contentHashCode()
        result = 31 * result + argbPixels.contentHashCode()
        return result
    }
}

/**
 * Encoded spatial capture payload ready for edge dispatch and UI 100.dp grayscale thumbnail display.
 */
data class EncodedSpatialImage(
    val mimeType: String = SPATIAL_JPEG_MIME_TYPE,
    val widthPx: Int,
    val heightPx: Int,
    val preprocessing: String = SPATIAL_PREPROCESSING_TAG,
    val base64Data: String,
    val thumbnailArgbPixels: IntArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EncodedSpatialImage) return false
        return mimeType == other.mimeType &&
            widthPx == other.widthPx &&
            heightPx == other.heightPx &&
            preprocessing == other.preprocessing &&
            base64Data == other.base64Data &&
            thumbnailArgbPixels.contentEquals(other.thumbnailArgbPixels)
    }

    override fun hashCode(): Int {
        var result = mimeType.hashCode()
        result = 31 * result + widthPx
        result = 31 * result + heightPx
        result = 31 * result + preprocessing.hashCode()
        result = 31 * result + base64Data.hashCode()
        result = 31 * result + thumbnailArgbPixels.contentHashCode()
        return result
    }
}

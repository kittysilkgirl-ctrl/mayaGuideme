package maya.data.sendme

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import maya.domain.sendme.GrayscaleJpegEncoder

/**
 * Android [Bitmap]-backed implementation of [GrayscaleJpegEncoder] encoding ARGB monochrome pixels
 * into a JPEG byte stream and recycling the transient [Bitmap] immediately.
 */
object AndroidBitmapJpegEncoder : GrayscaleJpegEncoder {

    override fun encodeJpeg(
        width: Int,
        height: Int,
        argbPixels: IntArray,
        quality: Int
    ): ByteArray? {
        if (width <= 0 || height <= 0 || argbPixels.size != width * height) return null
        val bitmap = Bitmap.createBitmap(argbPixels, width, height, Bitmap.Config.ARGB_8888)
        return try {
            val out = ByteArrayOutputStream()
            val ok = bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
            if (ok) out.toByteArray() else null
        } finally {
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }
}

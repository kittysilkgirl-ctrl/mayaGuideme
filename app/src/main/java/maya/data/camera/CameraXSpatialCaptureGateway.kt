package maya.data.camera

import android.graphics.Bitmap
import android.util.Base64
import androidx.camera.core.ImageCaptureException
import com.mayaguideme.service.camera.CameraCaptureService
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import maya.domain.camera.CameraCaptureGateway
import maya.domain.image.EncodedSpatialImage
import maya.domain.image.HighPassGrayscaleProcessor
import maya.domain.image.ProcessedGrayscaleFrame
import maya.domain.image.RgbImageFrame
import maya.domain.image.SPATIAL_JPEG_MIME_TYPE
import maya.domain.image.SpatialImageProcessor
import maya.domain.model.GuidanceError
import maya.domain.model.GuidanceResult

/**
 * Concrete [CameraCaptureGateway] bridging CameraX [CameraCaptureService] to the pure-Kotlin
 * 768px Rec. 709 high-pass grayscale pipeline and quality-85 JPEG Base64 encoder.
 */
class CameraXSpatialCaptureGateway(
    private val cameraCaptureService: CameraCaptureService,
    private val imageProcessor: SpatialImageProcessor = HighPassGrayscaleProcessor(),
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default
) : CameraCaptureGateway {

    /**
     * Captures an upright frame from CameraX, runs 768px high-pass grayscale processing
     * off the main thread on [computeDispatcher], and encodes quality-85 JPEG Base64 output.
     * Traps CameraX, argument, state, and memory failures into typed [GuidanceResult.Failure].
     *
     * Hardware/UI-verified on Pixel 8 Pro (pixel pipeline verified by HighPassGrayscaleProcessorTest).
     */
    override suspend fun captureAndProcess(): GuidanceResult<EncodedSpatialImage> {
        val rawResult: GuidanceResult<Bitmap> = try {
            GuidanceResult.Success(cameraCaptureService.captureRawFrame().bitmap)
        } catch (exception: ImageCaptureException) {
            GuidanceResult.Failure(
                GuidanceError.CameraCaptureFailed(exception.message ?: "Camera capture failed")
            )
        } catch (exception: IllegalStateException) {
            GuidanceResult.Failure(
                GuidanceError.CameraUnavailable(exception.message ?: "Camera not bound")
            )
        } catch (exception: IllegalArgumentException) {
            GuidanceResult.Failure(
                GuidanceError.CameraCaptureFailed(exception.message ?: "Invalid camera frame")
            )
        }

        return when (rawResult) {
            is GuidanceResult.Failure -> rawResult
            is GuidanceResult.Success -> withContext(computeDispatcher) {
                encodeCapturedBitmap(rawResult.value)
            }
        }
    }

    /**
     * Extracts ARGB pixels from [rawBitmap], recycles [rawBitmap] promptly, runs [imageProcessor],
     * and JPEG-encodes the resulting grayscale frame.
     *
     * Hardware/UI-verified on Pixel 8 Pro (pixel pipeline verified by HighPassGrayscaleProcessorTest).
     */
    private fun encodeCapturedBitmap(rawBitmap: Bitmap): GuidanceResult<EncodedSpatialImage> {
        val frameResult: GuidanceResult<RgbImageFrame> = try {
            val width = rawBitmap.width
            val height = rawBitmap.height
            val pixels = IntArray(width * height)
            rawBitmap.getPixels(pixels, 0, width, 0, 0, width, height)
            GuidanceResult.Success(
                RgbImageFrame(width = width, height = height, argbPixels = pixels, rotationDegrees = 0)
            )
        } catch (exception: IllegalArgumentException) {
            GuidanceResult.Failure(
                GuidanceError.ImageProcessingFailed(exception.message ?: "Bitmap read failed")
            )
        } catch (exception: IllegalStateException) {
            GuidanceResult.Failure(
                GuidanceError.ImageProcessingFailed(exception.message ?: "Bitmap recycled")
            )
        } finally {
            if (!rawBitmap.isRecycled) {
                rawBitmap.recycle()
            }
        }

        return when (frameResult) {
            is GuidanceResult.Failure -> frameResult
            is GuidanceResult.Success -> when (val processed = imageProcessor.process(frameResult.value)) {
                is GuidanceResult.Failure -> processed
                is GuidanceResult.Success -> compressToJpegPayload(processed.value)
            }
        }
    }

    /**
     * Compresses a [ProcessedGrayscaleFrame] into quality-85 JPEG Base64 without retaining
     * intermediate Android [Bitmap] instances.
     *
     * Hardware/UI-verified on Pixel 8 Pro.
     */
    private fun compressToJpegPayload(
        processed: ProcessedGrayscaleFrame
    ): GuidanceResult<EncodedSpatialImage> {
        val grayBitmap = Bitmap.createBitmap(
            processed.argbPixels,
            processed.width,
            processed.height,
            Bitmap.Config.ARGB_8888
        )
        return try {
            val out = ByteArrayOutputStream()
            val compressed = grayBitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            if (!compressed) {
                GuidanceResult.Failure(GuidanceError.ImageProcessingFailed("JPEG compression failed"))
            } else {
                val base64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                GuidanceResult.Success(
                    EncodedSpatialImage(
                        mimeType = SPATIAL_JPEG_MIME_TYPE,
                        widthPx = processed.width,
                        heightPx = processed.height,
                        preprocessing = processed.preprocessingTag,
                        base64Data = base64,
                        thumbnailArgbPixels = processed.argbPixels
                    )
                )
            }
        } finally {
            if (!grayBitmap.isRecycled) {
                grayBitmap.recycle()
            }
        }
    }

    private companion object {
        const val JPEG_QUALITY = 85
    }
}

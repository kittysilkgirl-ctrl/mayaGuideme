package maya.data.sendme

import android.graphics.Bitmap
import androidx.camera.core.CameraInfoUnavailableException
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCaptureException
import androidx.lifecycle.LifecycleOwner
import com.mayaguideme.service.camera.CameraCaptureService
import java.lang.ref.WeakReference
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import maya.domain.image.RgbImageFrame
import maya.domain.model.GuidanceResult
import maya.domain.sendme.FrontCameraCaptureResult
import maya.domain.sendme.FrontCameraSnapshotGateway
import maya.domain.sendme.FullTonalGrayscaleProcessor
import maya.domain.sendme.MayaSendMeImageAttachment

/**
 * CameraX-backed [FrontCameraSnapshotGateway] capturing an upright front-camera frame
 * ([CameraSelector.DEFAULT_FRONT_CAMERA]) within a `5_000ms` timeout and converting it into a
 * hi-res full-tonal Rec. 709 B&W quality-90 JPEG (`<= 1920px`).
 *
 * Degrades cleanly to `attachment = null` + calm notice whenever `CAMERA` permission is denied,
 * no front camera exists, or capture fails (`maya-send-me.yaml` Scenario 5).
 */
class CameraXFrontSnapshotGateway(
    private val cameraCaptureService: CameraCaptureService,
    private val grayscaleProcessor: FullTonalGrayscaleProcessor = FullTonalGrayscaleProcessor(
        jpegEncoder = AndroidBitmapJpegEncoder
    ),
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val timeoutMs: Long = DEFAULT_FRONT_CAPTURE_TIMEOUT_MS
) : FrontCameraSnapshotGateway {

    @Volatile
    private var lifecycleOwnerRef: WeakReference<LifecycleOwner>? = null

    /**
     * Attaches the foreground [LifecycleOwner] via [WeakReference] so Activity instances never leak.
     */
    fun attachLifecycleOwner(owner: LifecycleOwner) {
        lifecycleOwnerRef = WeakReference(owner)
    }

    /**
     * Clears the [LifecycleOwner] reference when destroyed.
     */
    fun detachLifecycleOwner(owner: LifecycleOwner) {
        if (lifecycleOwnerRef?.get() === owner) {
            lifecycleOwnerRef = null
        }
    }

    override suspend fun captureFrontPhoto(
        hasCameraPermission: Boolean
    ): FrontCameraCaptureResult {
        val owner = lifecycleOwnerRef?.get()
        return when {
            !hasCameraPermission -> FrontCameraCaptureResult(
                attachment = null,
                notice = CAMERA_PERMISSION_DENIED_NOTICE
            )
            owner == null -> FrontCameraCaptureResult(
                attachment = null,
                notice = FRONT_CAMERA_UNAVAILABLE_NOTICE
            )
            else -> captureBoundedFrontPhoto(owner)
        }
    }

    private suspend fun captureBoundedFrontPhoto(
        owner: LifecycleOwner
    ): FrontCameraCaptureResult {
        val rawFrame = try {
            withTimeoutOrNull(timeoutMs) {
                cameraCaptureService.captureOneShotFrame(
                    lifecycleOwner = owner,
                    cameraSelector = CameraSelector.DEFAULT_FRONT_CAMERA
                )
            }
        } catch (_: CameraInfoUnavailableException) {
            null
        } catch (_: ImageCaptureException) {
            null
        } catch (_: IllegalStateException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: SecurityException) {
            null
        }

        val attachment = if (rawFrame != null) {
            withContext(computeDispatcher) {
                convertBitmapToAttachment(rawFrame.bitmap, rawFrame.captureEpochMs)
            }
        } else {
            null
        }

        return if (attachment != null) {
            FrontCameraCaptureResult(attachment = attachment, notice = null)
        } else {
            FrontCameraCaptureResult(attachment = null, notice = FRONT_CAMERA_UNAVAILABLE_NOTICE)
        }
    }

    private fun convertBitmapToAttachment(
        bitmap: Bitmap,
        captureEpochMs: Long
    ): MayaSendMeImageAttachment? {
        val rgbFrame = try {
            val width = bitmap.width
            val height = bitmap.height
            val pixels = IntArray(width * height)
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
            RgbImageFrame(width = width, height = height, argbPixels = pixels)
        } finally {
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
        val result = grayscaleProcessor.process(
            frame = rgbFrame,
            maxEdgePx = FullTonalGrayscaleProcessor.FRONT_CAMERA_MAX_EDGE_PX,
            fileName = "maya_front_${captureEpochMs}.jpg"
        )
        return (result as? GuidanceResult.Success)?.value
    }

    companion object {
        const val DEFAULT_FRONT_CAPTURE_TIMEOUT_MS = 5_000L
        const val CAMERA_PERMISSION_DENIED_NOTICE =
            "Front-camera photo unavailable (Camera permission not granted) — sharing map and coordinates."
        const val FRONT_CAMERA_UNAVAILABLE_NOTICE =
            "Front-camera photo unavailable — sharing map and coordinates."
    }
}

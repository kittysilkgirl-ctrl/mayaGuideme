package maya.data.share

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import android.view.PixelCopy
import android.view.Window
import androidx.camera.core.CameraInfoUnavailableException
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCaptureException
import androidx.lifecycle.LifecycleOwner
import com.mayaguideme.service.camera.CameraCapturePort
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.lang.ref.WeakReference
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import maya.domain.cache.ColdStartCacheSweeper
import maya.domain.image.RgbImageFrame
import maya.domain.share.CapturedShareBundle
import maya.domain.share.HighPassShareImageProcessor
import maya.domain.share.ShareImageProfile
import maya.domain.share.ShareJpegEncoder
import maya.domain.share.ShareSnapshotCapturer
import org.osmdroid.views.MapView

/**
 * Android `Bitmap.CompressFormat.JPEG` implementation of [ShareJpegEncoder].
 * Always recycles transient [Bitmap] allocations in a `finally` block and emits zero camera EXIF.
 */
object AndroidShareJpegEncoder : ShareJpegEncoder {
    private const val MIN_JPEG_QUALITY = 1
    private const val MAX_JPEG_QUALITY = 100

    override fun encodeGrayscaleArgb(
        width: Int,
        height: Int,
        argbPixels: IntArray,
        quality: Int
    ): ByteArray {
        val bitmap = Bitmap.createBitmap(argbPixels, width, height, Bitmap.Config.ARGB_8888)
        return try {
            val out = ByteArrayOutputStream()
            val clampedQuality = quality.coerceIn(MIN_JPEG_QUALITY, MAX_JPEG_QUALITY)
            bitmap.compress(Bitmap.CompressFormat.JPEG, clampedQuality, out)
            out.toByteArray()
        } finally {
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }
}

/**
 * Dispatcher and clock configuration bundle keeping [AndroidShareSnapshotCapturer] constructor compact.
 */
data class ShareCaptureRuntime(
    val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
    val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
    val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    val clockEpochMs: () -> Long = System::currentTimeMillis
)

/**
 * Narrow ISP contract for registering and unregistering the live OSMDroid [MapView] used by
 * MMS/Email snapshot capture without exposing full [ShareSnapshotCapturer] internals to UI composables.
 */
interface MapViewSnapshotHost {
    fun attachMapView(mapView: MapView)
    fun detachMapView(mapView: MapView)
}

/**
 * Platform implementation of [ShareSnapshotCapturer] (`DEC-009` / Spec `DEC-005` Gate 3):
 * - Captures front camera via single constant [FRONT_CAMERA_SELECTOR] (`DEFAULT_FRONT_CAMERA`).
 * - Captures active OSMDroid [MapView] (including pink `#E91E63` `'X'` marker) via [PixelCopy]
 *   with [Canvas] draw fallback.
 * - Runs strict native-luminance -> full-res high-pass -> downscale -> adaptive EXIF-free JPEG
 *   into `context.cacheDir/share_temp/`.
 * - Recycles all [Bitmap] instances in `finally` blocks and degrades cleanly on camera denial,
 *   missing front lens, [IOException], or [OutOfMemoryError].
 */
class AndroidShareSnapshotCapturer(
    private val appContext: Context,
    private val cameraCaptureService: CameraCapturePort,
    private val processor: HighPassShareImageProcessor = HighPassShareImageProcessor(
        jpegEncoder = AndroidShareJpegEncoder
    ),
    private val runtime: ShareCaptureRuntime = ShareCaptureRuntime()
) : ShareSnapshotCapturer, MapViewSnapshotHost {

    @Volatile
    private var lifecycleOwnerRef: WeakReference<LifecycleOwner>? = null

    @Volatile
    private var activityRef: WeakReference<Activity>? = null

    @Volatile
    private var mapViewRef: WeakReference<MapView>? = null

    fun attachHost(activity: Activity, lifecycleOwner: LifecycleOwner) {
        activityRef = WeakReference(activity)
        lifecycleOwnerRef = WeakReference(lifecycleOwner)
    }

    fun detachHost(activity: Activity, lifecycleOwner: LifecycleOwner) {
        if (activityRef?.get() === activity) activityRef = null
        if (lifecycleOwnerRef?.get() === lifecycleOwner) lifecycleOwnerRef = null
    }

    override fun attachMapView(mapView: MapView) {
        mapViewRef = WeakReference(mapView)
    }

    override fun detachMapView(mapView: MapView) {
        if (mapViewRef?.get() === mapView) mapViewRef = null
    }

    override suspend fun captureShareBundle(
        profile: ShareImageProfile,
        hasCameraPermission: Boolean
    ): CapturedShareBundle = try {
        val mapFrame = withContext(runtime.mainDispatcher) {
            MapViewFrameExtractor.capture(mapViewRef?.get(), activityRef?.get()?.window)
        }
        val frontResult = FrontCameraFrameExtractor.capture(
            cameraCaptureService = cameraCaptureService,
            owner = lifecycleOwnerRef?.get(),
            hasCameraPermission = hasCameraPermission
        )
        val encoded = withContext(runtime.computeDispatcher) {
            processor.encodeBundle(mapFrame, frontResult.first, profile)
        }
        withContext(runtime.ioDispatcher) {
            writeShareTempFiles(encoded.mapJpegBytes, encoded.frontJpegBytes, frontResult.second)
        }
    } catch (_: IOException) {
        CapturedShareBundle(
            degradedToTextOnly = true,
            statusNotice = LOW_STORAGE_OR_MEMORY_NOTICE
        )
    } catch (_: OutOfMemoryError) {
        CapturedShareBundle(
            degradedToTextOnly = true,
            statusNotice = LOW_STORAGE_OR_MEMORY_NOTICE
        )
    }

    private fun writeShareTempFiles(
        mapBytes: ByteArray?,
        frontBytes: ByteArray?,
        cameraNotice: String?
    ): CapturedShareBundle {
        val shareTempDir = File(appContext.cacheDir, ColdStartCacheSweeper.SHARE_TEMP_DIR)
        if (!shareTempDir.exists() && !shareTempDir.mkdirs()) {
            throw IOException("Unable to create cacheDir/share_temp directory")
        }
        val stamp = runtime.clockEpochMs()
        val mapFile = mapBytes?.let { bytes ->
            File(shareTempDir, "maya_share_map_$stamp.jpg").also { it.writeBytes(bytes) }
        }
        val frontFile = frontBytes?.let { bytes ->
            File(shareTempDir, "maya_share_front_$stamp.jpg").also { it.writeBytes(bytes) }
        }
        val totalBytes = (mapFile?.length() ?: 0L) + (frontFile?.length() ?: 0L)
        return CapturedShareBundle(
            mapImageFile = mapFile,
            frontCameraFile = frontFile,
            combinedBytes = totalBytes,
            statusNotice = cameraNotice,
            degradedToTextOnly = mapFile == null && frontFile == null
        )
    }

    companion object {
        internal val FRONT_CAMERA_SELECTOR: CameraSelector = CameraSelector.DEFAULT_FRONT_CAMERA
        internal const val FRONT_CAPTURE_TIMEOUT_MS = 4_500L
        const val CAMERA_UNAVAILABLE_NOTICE =
            "Front camera unavailable — sharing B&W map snapshot and location telemetry."
        const val LOW_STORAGE_OR_MEMORY_NOTICE =
            "Low storage or memory — sharing location telemetry text without photo attachments."
    }
}

private object MapViewFrameExtractor {

    suspend fun capture(mapView: MapView?, window: Window?): RgbImageFrame? {
        val liveView = mapView?.takeIf { it.width > 0 && it.height > 0 } ?: return null
        awaitNextChoreographerFrame()
        val width = liveView.width
        val height = liveView.height
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        return try {
            val copiedViaWindow = tryPixelCopy(liveView, window, bitmap)
            if (!copiedViaWindow) {
                liveView.draw(Canvas(bitmap))
            }
            val pixels = IntArray(width * height)
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
            RgbImageFrame(width = width, height = height, argbPixels = pixels)
        } finally {
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }

    private suspend fun tryPixelCopy(
        mapView: MapView,
        window: Window?,
        destBitmap: Bitmap
    ): Boolean {
        if (window == null || !mapView.isShown) return false
        val loc = IntArray(2)
        mapView.getLocationInWindow(loc)
        val srcRect = Rect(loc[0], loc[1], loc[0] + mapView.width, loc[1] + mapView.height)
        return withTimeoutOrNull(PIXEL_COPY_TIMEOUT_MS) {
            awaitPixelCopy(window, srcRect, destBitmap)
        } ?: false
    }

    private suspend fun awaitPixelCopy(
        window: Window,
        srcRect: Rect,
        destBitmap: Bitmap
    ): Boolean = suspendCancellableCoroutine { cont ->
        val complete: (Boolean) -> Unit = { ok -> if (cont.isActive) cont.resume(ok) }
        try {
            PixelCopy.request(
                window,
                srcRect,
                destBitmap,
                { copyResult -> complete(copyResult == PixelCopy.SUCCESS) },
                Handler(Looper.getMainLooper())
            )
        } catch (_: IllegalArgumentException) {
            complete(false)
        } catch (_: IllegalStateException) {
            complete(false)
        }
    }

    private suspend fun awaitNextChoreographerFrame() {
        suspendCancellableCoroutine { continuation ->
            Choreographer.getInstance().postFrameCallback {
                if (continuation.isActive) {
                    continuation.resume(Unit)
                }
            }
        }
    }

    private const val PIXEL_COPY_TIMEOUT_MS = 1_000L
}

private object FrontCameraFrameExtractor {

    suspend fun capture(
        cameraCaptureService: CameraCapturePort,
        owner: LifecycleOwner?,
        hasCameraPermission: Boolean
    ): Pair<RgbImageFrame?, String?> {
        if (!hasCameraPermission || owner == null) {
            return null to AndroidShareSnapshotCapturer.CAMERA_UNAVAILABLE_NOTICE
        }
        val rawFrame = try {
            withTimeoutOrNull(AndroidShareSnapshotCapturer.FRONT_CAPTURE_TIMEOUT_MS) {
                cameraCaptureService.captureOneShotFrame(
                    lifecycleOwner = owner,
                    cameraSelector = AndroidShareSnapshotCapturer.FRONT_CAMERA_SELECTOR
                )
            }
        } catch (_: CameraInfoUnavailableException) {
            null
        } catch (_: ImageCaptureException) {
            null
        } catch (_: SecurityException) {
            null
        } catch (_: IllegalStateException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }

        val frame = rawFrame?.let { extractAndRecycle(it.bitmap) }
        val notice = if (frame == null) {
            AndroidShareSnapshotCapturer.CAMERA_UNAVAILABLE_NOTICE
        } else {
            null
        }
        return frame to notice
    }

    private fun extractAndRecycle(bitmap: Bitmap): RgbImageFrame = try {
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
}

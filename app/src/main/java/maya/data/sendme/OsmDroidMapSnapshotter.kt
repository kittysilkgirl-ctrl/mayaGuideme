package maya.data.sendme

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.Choreographer
import java.lang.ref.WeakReference
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import maya.domain.image.RgbImageFrame
import maya.domain.model.GuidanceResult
import maya.domain.sendme.FullTonalGrayscaleProcessor
import maya.domain.sendme.MapSnapshotGateway
import maya.domain.sendme.MayaSendMeImageAttachment
import org.osmdroid.views.MapView

/**
 * Captures the live OSMDroid [MapView] (map tiles, geodesic uncertainty circle, comparable
 * waypoints, and `#E91E63` `'X'` marker) on the main thread via [MapView.draw] and converts it
 * off-main-thread into a hi-res full-tonal Rec. 709 B&W quality-90 JPEG (`<= 2048px`).
 */
class OsmDroidMapSnapshotter(
    private val grayscaleProcessor: FullTonalGrayscaleProcessor = FullTonalGrayscaleProcessor(
        jpegEncoder = AndroidBitmapJpegEncoder
    ),
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val clockEpochMs: () -> Long = System::currentTimeMillis
) : MapSnapshotGateway {

    @Volatile
    private var mapViewRef: WeakReference<MapView>? = null

    /**
     * Registers the active [MapView] mounted by `OsmDroidMapHost`.
     */
    fun attachMapView(mapView: MapView) {
        mapViewRef = WeakReference(mapView)
    }

    /**
     * Clears the [WeakReference] when the [MapView] disposes so view hierarchies never leak.
     */
    fun detachMapView(mapView: MapView) {
        val current = mapViewRef?.get()
        if (current === mapView) {
            mapViewRef = null
        }
    }

    override suspend fun captureMapSnapshot(): MayaSendMeImageAttachment? {
        val rawFrame = withContext(mainDispatcher) {
            awaitNextFrame()
            drawLiveMapFrame()
        } ?: return null

        return withContext(computeDispatcher) {
            val fileName = "maya_map_${clockEpochMs()}.jpg"
            val result = grayscaleProcessor.process(
                frame = rawFrame,
                maxEdgePx = FullTonalGrayscaleProcessor.MAP_SNAPSHOT_MAX_EDGE_PX,
                fileName = fileName
            )
            (result as? GuidanceResult.Success)?.value
        }
    }

    private suspend fun awaitNextFrame() {
        suspendCancellableCoroutine { continuation ->
            Choreographer.getInstance().postFrameCallback {
                if (continuation.isActive) {
                    continuation.resume(Unit)
                }
            }
        }
    }

    private fun drawLiveMapFrame(): RgbImageFrame? {
        val mapView = mapViewRef?.get()
            ?.takeIf { it.width > 0 && it.height > 0 }
            ?: return null
        val width = mapView.width
        val height = mapView.height

        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        return try {
            val canvas = Canvas(bitmap)
            mapView.draw(canvas)
            val pixels = IntArray(width * height)
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
            RgbImageFrame(width = width, height = height, argbPixels = pixels)
        } finally {
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }
}

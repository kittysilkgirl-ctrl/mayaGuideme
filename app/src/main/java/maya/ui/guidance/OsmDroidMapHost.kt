package maya.ui.guidance

import android.annotation.SuppressLint
import android.content.Context
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.File
import kotlin.math.hypot
import maya.data.share.AndroidShareSnapshotCapturer
import maya.domain.spatial.MapCameraAction
import maya.domain.spatial.MapCameraFollowController
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView

/**
 * Optional [AndroidShareSnapshotCapturer] hook provided by `MainActivity` so MMS and Email share
 * flows can snapshot the live [MapView] (`PixelCopy` with `Canvas` fallback) on the main thread.
 */
val LocalShareSnapshotCapturer = staticCompositionLocalOf<AndroidShareSnapshotCapturer?> { null }

/**
 * Measured overlay safe-area geometry in root pixels for vertical OSMDroid camera centering
 * (`MAP-01`, `MAP-02`).
 */
data class MapViewportSafeArea(
    val offsetYPx: Int = 0,
    val topOverlayBottomPx: Float = 0f,
    val bottomOverlayTopPx: Float = 0f
)

private const val NEUTRAL_INITIAL_ZOOM = 3.0
private const val STREET_LEVEL_ZOOM = 17.0
private const val OSMDROID_CACHE_DIR = "osmdroid"
private const val OSMDROID_TILES_DIR = "tiles"
private const val OSMDROID_USER_AGENT = "MayaGuideMe/0.1.0 (+https://maya.codebabe.dev)"

private fun configureOsmDroid(context: Context) {
    val appContext = context.applicationContext
    val basePath = File(appContext.cacheDir, OSMDROID_CACHE_DIR).apply { mkdirs() }
    val tileCache = File(basePath, OSMDROID_TILES_DIR).apply { mkdirs() }
    val config = Configuration.getInstance()
    config.userAgentValue = OSMDROID_USER_AGENT
    config.osmdroidBasePath = basePath
    config.osmdroidTileCache = tileCache
}

@SuppressLint("ClickableViewAccessibility")
private fun createOsmMapHolder(context: Context): OsmMapHolder {
    configureOsmDroid(context)
    val density = context.resources.displayMetrics.density
    val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    val boundingBoxOverlay = MayaAccuracyBoundingBoxOverlay()
    val waypointsOverlay = MayaWaypointsOverlay(density)
    val markerOverlay = MayaCrossMarkerOverlay(density)
    val followController = MapCameraFollowController()
    var downX = 0f
    var downY = 0f

    val mapView = MapView(context).apply {
        setTileSource(TileSourceFactory.MAPNIK)
        setMultiTouchControls(true)
        zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
        controller.setZoom(NEUTRAL_INITIAL_ZOOM)
        controller.setCenter(GeoPoint(0.0, 0.0))
        overlays.add(boundingBoxOverlay)
        overlays.add(waypointsOverlay)
        overlays.add(markerOverlay)
        setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                }
                MotionEvent.ACTION_POINTER_DOWN -> followController.onUserManuallyPanned()
                MotionEvent.ACTION_MOVE -> {
                    if (hypot(event.x - downX, event.y - downY) > touchSlop) {
                        followController.onUserManuallyPanned()
                    }
                }
            }
            false
        }
    }
    return OsmMapHolder(
        mapView = mapView,
        boundingBoxOverlay = boundingBoxOverlay,
        waypointsOverlay = waypointsOverlay,
        markerOverlay = markerOverlay,
        followController = followController
    )
}

/**
 * Compose host for pinned OSMDroid `6.1.20` [MapView] with explicit [LifecycleEventObserver]
 * forwarding, safe-area vertical centering (`setMapCenterOffset`) below the top HUD card without
 * fighting manual user panning, geodesic `2R x 2R` hairline accuracy bounding box with outer
 * dimmed scrim (`>= 2.0` m), offline tile resilience, comparable waypoint markers (`#F48FB1`),
 * and custom Canvas `'X'` marker (`#E91E63`).
 */
@Composable
fun OsmDroidMapHost(
    uiState: GuidanceUiState,
    modifier: Modifier = Modifier,
    safeArea: MapViewportSafeArea = MapViewportSafeArea()
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val snapshotCapturer = LocalShareSnapshotCapturer.current
    val mapHolder = remember(context) { createOsmMapHolder(context) }

    DisposableEffect(lifecycleOwner, mapHolder, snapshotCapturer) {
        snapshotCapturer?.attachMapView(mapHolder.mapView)
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> mapHolder.mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapHolder.mapView.onPause()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            snapshotCapturer?.detachMapView(mapHolder.mapView)
            lifecycleOwner.lifecycle.removeObserver(observer)
            mapHolder.mapView.onDetach()
        }
    }

    AndroidView(
        factory = { mapHolder.mapView },
        modifier = modifier,
        update = { mapView ->
            updateMapView(
                mapHolder = mapHolder,
                mapView = mapView,
                uiState = uiState,
                safeArea = safeArea
            )
        }
    )
}

private fun updateMapView(
    mapHolder: OsmMapHolder,
    mapView: MapView,
    uiState: GuidanceUiState,
    safeArea: MapViewportSafeArea
) {
    mapView.setUseDataConnection(!uiState.isOffline)
    mapView.setMultiTouchControls(true)

    val targetPoint = uiState.resolvedLocation?.let { GeoPoint(it.latitude, it.longitude) }
    val accuracyMeters = uiState.reconciledFix?.accuracyMeters?.toDouble()
        ?: uiState.resolvedLocation?.confidenceMeters
    val previousPoint = mapHolder.markerOverlay.location

    mapHolder.boundingBoxOverlay.center = targetPoint
    mapHolder.boundingBoxOverlay.accuracyMeters = accuracyMeters
    mapHolder.markerOverlay.location = targetPoint
    mapHolder.waypointsOverlay.primaryLocation = targetPoint
    mapHolder.waypointsOverlay.waypoints = uiState.comparableWaypoints
    mapHolder.waypointsOverlay.safeTopPx = safeArea.topOverlayBottomPx.takeIf { it > 0f }
    mapHolder.waypointsOverlay.safeBottomPx = safeArea.bottomOverlayTopPx.takeIf { it > 0f }

    val action = mapHolder.followController.evaluateUpdate(
        hasTargetLocation = targetPoint != null,
        hadPreviousLocation = previousPoint != null,
        locationChanged = targetPoint != previousPoint,
        mapCenterTrigger = uiState.mapCenterTrigger,
        safeAreaOffsetYPx = safeArea.offsetYPx
    )

    if (targetPoint != null) {
        when (action) {
            is MapCameraAction.CenterImmediate -> {
                mapView.setMapCenterOffset(0, action.offsetYPx)
                mapView.controller.setZoom(STREET_LEVEL_ZOOM)
                mapView.controller.setCenter(targetPoint)
            }
            is MapCameraAction.AnimateToCenter -> {
                mapView.setMapCenterOffset(0, action.offsetYPx)
                if (action.resetZoom) {
                    mapView.controller.setZoom(STREET_LEVEL_ZOOM)
                }
                mapView.controller.animateTo(targetPoint)
            }
            MapCameraAction.None -> Unit
        }
    }
    mapView.invalidate()
}

private class OsmMapHolder(
    val mapView: MapView,
    val boundingBoxOverlay: MayaAccuracyBoundingBoxOverlay,
    val waypointsOverlay: MayaWaypointsOverlay,
    val markerOverlay: MayaCrossMarkerOverlay,
    val followController: MapCameraFollowController
)

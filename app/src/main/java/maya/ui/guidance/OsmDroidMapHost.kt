package maya.ui.guidance

import android.content.Context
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
import maya.data.share.AndroidShareSnapshotCapturer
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

private const val NEUTRAL_INITIAL_ZOOM = 3.0
private const val STREET_LEVEL_ZOOM = 17.0
private const val OSMDROID_CACHE_DIR = "osmdroid"
private const val OSMDROID_TILES_DIR = "tiles"

/**
 * Configures OSMDroid's required OpenStreetMap `userAgentValue` and app-private cache paths
 * before any [MapView] is inflated so zero external storage permissions are required.
 *
 * Hardware/UI-verified on Pixel 8 Pro.
 */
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

private fun createOsmMapHolder(context: Context): OsmMapHolder {
    configureOsmDroid(context)
    val density = context.resources.displayMetrics.density
    val uncertaintyOverlay = MayaUncertaintyCircleOverlay(density)
    val waypointsOverlay = MayaWaypointsOverlay(density)
    val markerOverlay = MayaCrossMarkerOverlay(density)
    val mapView = MapView(context).apply {
        setTileSource(TileSourceFactory.MAPNIK)
        setMultiTouchControls(true)
        zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
        controller.setZoom(NEUTRAL_INITIAL_ZOOM)
        controller.setCenter(GeoPoint(0.0, 0.0))
        overlays.add(uncertaintyOverlay)
        overlays.add(waypointsOverlay)
        overlays.add(markerOverlay)
    }
    return OsmMapHolder(
        mapView = mapView,
        uncertaintyOverlay = uncertaintyOverlay,
        waypointsOverlay = waypointsOverlay,
        markerOverlay = markerOverlay
    )
}

/**
 * Compose host for pinned OSMDroid `6.1.20` [MapView] with explicit [LifecycleEventObserver]
 * forwarding, immediate street-level centering (`zoom 17.0`) whenever location or
 * `mapCenterTrigger` updates, offline tile resilience, comparable waypoint markers (`#F48FB1`),
 * and custom Canvas `'X'` marker (`#E91E63`).
 *
 * Hardware/UI-verified on Pixel 8 Pro.
 */
@Composable
fun OsmDroidMapHost(
    uiState: GuidanceUiState,
    modifier: Modifier = Modifier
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
            mapView.setUseDataConnection(!uiState.isOffline)
            mapView.setMultiTouchControls(true)

            val targetPoint = uiState.resolvedLocation?.let { GeoPoint(it.latitude, it.longitude) }
            val accuracyMeters = uiState.reconciledFix?.accuracyMeters?.toDouble()
                ?: uiState.resolvedLocation?.confidenceMeters
            val previousPoint = mapHolder.markerOverlay.location
            mapHolder.uncertaintyOverlay.center = targetPoint
            mapHolder.uncertaintyOverlay.accuracyMeters = accuracyMeters
            mapHolder.markerOverlay.location = targetPoint
            mapHolder.waypointsOverlay.primaryLocation = targetPoint
            mapHolder.waypointsOverlay.waypoints = uiState.comparableWaypoints

            if (targetPoint != null &&
                (targetPoint != previousPoint || uiState.mapCenterTrigger != mapHolder.lastCenteredTrigger)
            ) {
                mapHolder.lastCenteredTrigger = uiState.mapCenterTrigger
                mapView.controller.setZoom(STREET_LEVEL_ZOOM)
                if (previousPoint == null) {
                    mapView.controller.setCenter(targetPoint)
                } else {
                    mapView.controller.animateTo(targetPoint)
                }
            }
            mapView.invalidate()
        }
    )
}

private class OsmMapHolder(
    val mapView: MapView,
    val uncertaintyOverlay: MayaUncertaintyCircleOverlay,
    val waypointsOverlay: MayaWaypointsOverlay,
    val markerOverlay: MayaCrossMarkerOverlay,
    var lastCenteredTrigger: Long = 0L
)

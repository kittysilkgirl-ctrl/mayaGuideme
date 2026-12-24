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
import maya.domain.emergency.EmergencyRoute
import maya.domain.emergency.EmergencyServicePlace
import maya.domain.spatial.MapCameraAction
import maya.domain.spatial.MapCameraFollowController
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.BoundingBox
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

/**
 * State and tap handler for interactive Police Station & A&E pins and active emergency route
 * polyline rendered on [OsmDroidMapHost].
 */
data class EmergencyMapOverlayState(
    val places: List<EmergencyServicePlace> = emptyList(),
    val activeRoute: EmergencyRoute? = null,
    val mapFitTrigger: Long = 0L,
    val routeFitTrigger: Long = 0L,
    val onPlaceTapped: (EmergencyServicePlace) -> Unit = {}
)

private const val NEUTRAL_INITIAL_ZOOM = 3.0
private const val STREET_LEVEL_ZOOM = 17.0
private const val EMERGENCY_FIT_PADDING_DP = 88f
private const val EMERGENCY_FIT_ANIMATION_MS = 650L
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
    val routeOverlay = MayaEmergencyRouteOverlay(density)
    val markerOverlay = MayaCrossMarkerOverlay(density)
    val emergencyOverlay = MayaEmergencyServicesOverlay(density)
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
        overlays.add(routeOverlay)
        overlays.add(markerOverlay)
        overlays.add(emergencyOverlay)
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
        overlays = OsmMapOverlays(
            boundingBox = boundingBoxOverlay,
            waypoints = waypointsOverlay,
            route = routeOverlay,
            marker = markerOverlay,
            emergency = emergencyOverlay
        ),
        followController = followController
    )
}

/**
 * Compose host for pinned OSMDroid `6.1.20` [MapView] with explicit [LifecycleEventObserver]
 * forwarding, safe-area vertical centering (`setMapCenterOffset`) below the top HUD card without
 * fighting manual user panning, geodesic `2R x 2R` hairline accuracy bounding box with outer
 * dimmed scrim (`>= 2.0` m), offline tile resilience, comparable waypoint markers (`#F48FB1`),
 * active Police/A&E route polyline, interactive Police & A&E pins, and custom Canvas `'X'` marker
 * (`#E91E63`).
 */
@Composable
fun OsmDroidMapHost(
    uiState: GuidanceUiState,
    modifier: Modifier = Modifier,
    safeArea: MapViewportSafeArea = MapViewportSafeArea(),
    emergencyOverlay: EmergencyMapOverlayState = EmergencyMapOverlayState()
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
                safeArea = safeArea,
                emergencyOverlay = emergencyOverlay
            )
        }
    )
}

private fun updateMapView(
    mapHolder: OsmMapHolder,
    mapView: MapView,
    uiState: GuidanceUiState,
    safeArea: MapViewportSafeArea,
    emergencyOverlay: EmergencyMapOverlayState
) {
    mapView.setUseDataConnection(!uiState.isOffline)
    mapView.setMultiTouchControls(true)

    val targetPoint = uiState.resolvedLocation?.let { GeoPoint(it.latitude, it.longitude) }
    val accuracyMeters = uiState.reconciledFix?.accuracyMeters?.toDouble()
        ?: uiState.resolvedLocation?.confidenceMeters
    val previousPoint = mapHolder.overlays.marker.location

    mapHolder.overlays.boundingBox.center = targetPoint
    mapHolder.overlays.boundingBox.accuracyMeters = accuracyMeters
    mapHolder.overlays.marker.location = targetPoint
    mapHolder.overlays.waypoints.primaryLocation = targetPoint
    mapHolder.overlays.waypoints.waypoints = uiState.comparableWaypoints
    mapHolder.overlays.waypoints.safeTopPx = safeArea.topOverlayBottomPx.takeIf { it > 0f }
    mapHolder.overlays.waypoints.safeBottomPx = safeArea.bottomOverlayTopPx.takeIf { it > 0f }
    mapHolder.overlays.route.route = emergencyOverlay.activeRoute
    mapHolder.overlays.emergency.places = emergencyOverlay.places
    mapHolder.overlays.emergency.onPlaceTapped = emergencyOverlay.onPlaceTapped

    val fittedRoute = fitEmergencyRouteIfTriggered(mapHolder, emergencyOverlay)
    val fittedPins = if (!fittedRoute) {
        fitEmergencyPinsIfTriggered(mapHolder, targetPoint, emergencyOverlay)
    } else {
        false
    }
    if (!fittedRoute && !fittedPins && targetPoint != null) {
        applyFollowCameraAction(mapHolder, targetPoint, previousPoint, uiState, safeArea)
    }
    mapView.invalidate()
}

private fun fitEmergencyRouteIfTriggered(
    mapHolder: OsmMapHolder,
    emergencyOverlay: EmergencyMapOverlayState
): Boolean {
    val route = emergencyOverlay.activeRoute
    val hasNewTrigger = emergencyOverlay.routeFitTrigger != mapHolder.lastRouteFitTrigger &&
        route != null &&
        route.waypoints.size >= 2
    if (!hasNewTrigger) return false

    mapHolder.lastRouteFitTrigger = emergencyOverlay.routeFitTrigger
    mapHolder.followController.onUserManuallyPanned()

    val points = requireNotNull(route).waypoints.map { GeoPoint(it.latitude, it.longitude) }
    fitMapToPoints(mapHolder.mapView, points)
    return true
}

private fun fitEmergencyPinsIfTriggered(
    mapHolder: OsmMapHolder,
    targetPoint: GeoPoint?,
    emergencyOverlay: EmergencyMapOverlayState
): Boolean {
    val hasNewTrigger = emergencyOverlay.mapFitTrigger != mapHolder.lastEmergencyFitTrigger &&
        emergencyOverlay.places.isNotEmpty()
    if (!hasNewTrigger) return false

    mapHolder.lastEmergencyFitTrigger = emergencyOverlay.mapFitTrigger
    mapHolder.followController.onUserManuallyPanned()

    val points = buildList {
        targetPoint?.let(::add)
        emergencyOverlay.places.forEach { add(GeoPoint(it.latitude, it.longitude)) }
    }
    fitMapToPoints(mapHolder.mapView, points)
    return true
}

private fun fitMapToPoints(mapView: MapView, points: List<GeoPoint>) {
    val density = mapView.resources.displayMetrics.density
    val paddingPx = (EMERGENCY_FIT_PADDING_DP * density).toInt()
    mapView.post {
        mapView.setMapCenterOffset(0, 0)
        if (points.size == 1) {
            mapView.controller.setZoom(STREET_LEVEL_ZOOM)
            mapView.controller.animateTo(points.first())
        } else {
            val bbox = BoundingBox.fromGeoPointsSafe(points)
            mapView.zoomToBoundingBox(bbox, true, paddingPx, STREET_LEVEL_ZOOM, EMERGENCY_FIT_ANIMATION_MS)
        }
    }
}

private fun applyFollowCameraAction(
    mapHolder: OsmMapHolder,
    targetPoint: GeoPoint,
    previousPoint: GeoPoint?,
    uiState: GuidanceUiState,
    safeArea: MapViewportSafeArea
) {
    val mapView = mapHolder.mapView
    val action = mapHolder.followController.evaluateUpdate(
        hasTargetLocation = true,
        hadPreviousLocation = previousPoint != null,
        locationChanged = targetPoint != previousPoint,
        mapCenterTrigger = uiState.mapCenterTrigger,
        safeAreaOffsetYPx = safeArea.offsetYPx
    )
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

private data class OsmMapOverlays(
    val boundingBox: MayaAccuracyBoundingBoxOverlay,
    val waypoints: MayaWaypointsOverlay,
    val route: MayaEmergencyRouteOverlay,
    val marker: MayaCrossMarkerOverlay,
    val emergency: MayaEmergencyServicesOverlay
)

private class OsmMapHolder(
    val mapView: MapView,
    val overlays: OsmMapOverlays,
    val followController: MapCameraFollowController
) {
    var lastEmergencyFitTrigger: Long = 0L
    var lastRouteFitTrigger: Long = 0L
}

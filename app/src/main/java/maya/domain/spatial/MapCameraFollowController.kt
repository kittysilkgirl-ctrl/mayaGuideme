package maya.domain.spatial

/**
 * Pure-Kotlin state machine governing OSMDroid auto-centering and manual pan preservation
 * (`MAP-01`, `MAP-02`, `MAP-06`).
 *
 * - An explicit fix trigger (`mapCenterTrigger` increment, e.g., `'Find Me'` or `'Take Picture'`)
 *   or initial location arrival resets [hasUserManuallyPanned] to `false` and centers the map
 *   with the current `safeAreaOffsetYPx`.
 * - Once active and un-panned, layout changes that alter `safeAreaOffsetYPx` (e.g. toggling
 *   exact location text or showing/hiding the grayscale thumbnail) smoothly re-center the fix
 *   in the updated unobstructed band (`MAP-02`).
 * - Once [onUserManuallyPanned] fires, minor layout recompositions or offset updates never snap
 *   the camera back until a new explicit `mapCenterTrigger` arrives (`MAP-06`).
 */
class MapCameraFollowController {

    var hasUserManuallyPanned: Boolean = false
        private set

    var lastCenteredTrigger: Long = 0L
        private set

    var lastAppliedOffsetYPx: Int = 0
        private set

    private var hasEverCentered: Boolean = false

    fun onUserManuallyPanned() {
        hasUserManuallyPanned = true
    }

    fun evaluateUpdate(
        hasTargetLocation: Boolean,
        hadPreviousLocation: Boolean,
        locationChanged: Boolean,
        mapCenterTrigger: Long,
        safeAreaOffsetYPx: Int
    ): MapCameraAction {
        if (!hasTargetLocation) {
            return MapCameraAction.None
        }

        val triggerChanged = mapCenterTrigger != lastCenteredTrigger
        val explicitOrInitial = !hasEverCentered || triggerChanged || locationChanged
        return when {
            explicitOrInitial -> {
                hasUserManuallyPanned = false
                hasEverCentered = true
                lastCenteredTrigger = mapCenterTrigger
                lastAppliedOffsetYPx = safeAreaOffsetYPx
                if (!hadPreviousLocation) {
                    MapCameraAction.CenterImmediate(safeAreaOffsetYPx)
                } else {
                    MapCameraAction.AnimateToCenter(safeAreaOffsetYPx, resetZoom = true)
                }
            }
            !hasUserManuallyPanned && safeAreaOffsetYPx != lastAppliedOffsetYPx -> {
                lastAppliedOffsetYPx = safeAreaOffsetYPx
                MapCameraAction.AnimateToCenter(safeAreaOffsetYPx, resetZoom = false)
            }
            else -> MapCameraAction.None
        }
    }
}

/**
 * Camera recenter directive emitted by [MapCameraFollowController.evaluateUpdate].
 */
sealed interface MapCameraAction {
    data object None : MapCameraAction
    data class CenterImmediate(val offsetYPx: Int) : MapCameraAction
    data class AnimateToCenter(val offsetYPx: Int, val resetZoom: Boolean) : MapCameraAction
}

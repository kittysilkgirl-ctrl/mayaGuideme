package maya.domain.spatial

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [MapCameraFollowController] mapped to
 * `map-usability-and-accuracy-bounding-box.yaml` scenarios `MAP-01`, `MAP-02`, and `MAP-06`.
 */
class MapCameraFollowControllerTest {

    @Test
    fun `initial fix centers immediately with safe-area offset and Find Me re-engages after manual pan`() {
        val controller = MapCameraFollowController()

        // First fix arrives -> centers immediately with measured offsetY
        val initial = controller.evaluateUpdate(
            hasTargetLocation = true,
            hadPreviousLocation = false,
            locationChanged = true,
            mapCenterTrigger = 1L,
            safeAreaOffsetYPx = 180
        )
        assertEquals(MapCameraAction.CenterImmediate(180), initial)
        assertFalse(controller.hasUserManuallyPanned)

        // Overlay height changes (e.g. camera thumbnail appears or location text toggles) -> smooth re-center
        val shiftAfterToggle = controller.evaluateUpdate(
            hasTargetLocation = true,
            hadPreviousLocation = true,
            locationChanged = false,
            mapCenterTrigger = 1L,
            safeAreaOffsetYPx = 240
        )
        assertEquals(MapCameraAction.AnimateToCenter(240, resetZoom = false), shiftAfterToggle)

        // User manually pans map -> layout changes must NOT snap camera back (MAP-06)
        controller.onUserManuallyPanned()
        assertTrue(controller.hasUserManuallyPanned)

        val duringManualPan = controller.evaluateUpdate(
            hasTargetLocation = true,
            hadPreviousLocation = true,
            locationChanged = false,
            mapCenterTrigger = 1L,
            safeAreaOffsetYPx = 120
        )
        assertEquals(MapCameraAction.None, duringManualPan)

        // User taps Find Me (mapCenterTrigger increments) -> explicitly re-engages auto-centering
        val afterFindMe = controller.evaluateUpdate(
            hasTargetLocation = true,
            hadPreviousLocation = true,
            locationChanged = false,
            mapCenterTrigger = 2L,
            safeAreaOffsetYPx = 120
        )
        assertEquals(MapCameraAction.AnimateToCenter(120, resetZoom = true), afterFindMe)
        assertFalse(controller.hasUserManuallyPanned)
    }

    @Test
    fun `no target location produces None without changing state`() {
        val controller = MapCameraFollowController()
        val action = controller.evaluateUpdate(
            hasTargetLocation = false,
            hadPreviousLocation = false,
            locationChanged = false,
            mapCenterTrigger = 0L,
            safeAreaOffsetYPx = 150
        )
        assertEquals(MapCameraAction.None, action)
    }
}

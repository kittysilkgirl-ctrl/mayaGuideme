package maya.ui.emergency

import maya.domain.emergency.EmergencyRoute
import maya.domain.emergency.EmergencyServicePlace
import maya.domain.emergency.NearbyEmergencyServices

/**
 * Immutable UDF state for the map-plotted Nearby Emergency Services (Police & A&E) overlay.
 *
 * Pressing the `+` EMS button plots the nearest Police Station and A&E pins directly on the map
 * sorted nearest-first; tapping a pin populates [selectedPlace] to show its address/location and
 * non-emergency phone number (enriched online when available). Clicking the dialog creates an
 * [activeRoute] on the map that stays in place until `Find Me` or `Camera` is pressed again.
 * When all mirrors fail and no local cache exists, [isOverlayActive] remains `true` with
 * [canRetry] enabled so either a manual tap or a validated Wi-Fi -> 5G transition refreshes
 * the overlay automatically (`DEC-013` / Spec `DEC-007`).
 */
data class EmergencyServicesUiState(
    val isOverlayVisible: Boolean = false,
    val isOverlayActive: Boolean = false,
    val isLoading: Boolean = false,
    val isStaleCache: Boolean = false,
    val canRetry: Boolean = false,
    val services: NearbyEmergencyServices? = null,
    val selectedPlace: EmergencyServicePlace? = null,
    val isEnrichingSelectedPlace: Boolean = false,
    val activeRoute: EmergencyRoute? = null,
    val isLoadingRoute: Boolean = false,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val mapFitTrigger: Long = 0L,
    val routeFitTrigger: Long = 0L
) {
    val visiblePlaces: List<EmergencyServicePlace>
        get() = if (!isOverlayVisible && activeRoute == null) {
            emptyList()
        } else {
            services?.sortedPlaces().orEmpty().ifEmpty { listOfNotNull(activeRoute?.destination) }
        }
}

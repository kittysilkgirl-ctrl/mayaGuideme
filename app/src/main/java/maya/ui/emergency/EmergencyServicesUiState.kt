package maya.ui.emergency

import maya.domain.emergency.EmergencyServicePlace
import maya.domain.emergency.NearbyEmergencyServices

/**
 * Immutable UDF state for the map-plotted Nearby Emergency Services (Police & A&E) overlay.
 *
 * Pressing the `+` EMS button plots the nearest Police Station and A&E pins directly on the map;
 * tapping a pin on the map populates [selectedPlace] to show its address/location and phone number.
 */
data class EmergencyServicesUiState(
    val isOverlayVisible: Boolean = false,
    val isLoading: Boolean = false,
    val services: NearbyEmergencyServices? = null,
    val selectedPlace: EmergencyServicePlace? = null,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val mapFitTrigger: Long = 0L
) {
    val visiblePlaces: List<EmergencyServicePlace>
        get() = if (!isOverlayVisible) {
            emptyList()
        } else {
            listOfNotNull(services?.policeStation, services?.accidentAndEmergency)
        }
}

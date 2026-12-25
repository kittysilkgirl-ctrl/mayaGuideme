package maya.ui.emergency

import maya.domain.emergency.EmergencyPoiPhoneSanitizer
import maya.domain.emergency.EmergencyRoute
import maya.domain.emergency.EmergencyServicePlace
import maya.domain.emergency.EmergencyTravelMode
import maya.domain.emergency.NearbyEmergencyServices
import maya.domain.emergency.PoiFieldState
import maya.domain.emergency.deriveLookupProgressText
import maya.domain.usecase.ResolveEmergencyPoiDetailsUseCase

/**
 * Immutable per-field UI state for the Emergency POI Detail Sheet (`DEC-014` / Spec `DEC-008`).
 *
 * Models [addressState] and [phoneState] as independent sealed states and derives the top loading
 * subtitle purely from those two states via [deriveLookupProgressText].
 */
data class EmergencyPoiDetailUiState(
    val poi: EmergencyServicePlace,
    val addressState: PoiFieldState,
    val phoneState: PoiFieldState,
    val dialerNotice: String? = null
) {
    val lookupProgressText: String?
        get() = deriveLookupProgressText(addressState = addressState, phoneState = phoneState)

    val isStillLoading: Boolean
        get() = addressState is PoiFieldState.Loading || phoneState is PoiFieldState.Loading

    companion object {
        fun initialFor(poi: EmergencyServicePlace): EmergencyPoiDetailUiState {
            val initialAddress = poi.address?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { PoiFieldState.Resolved(value = it) }
                ?: PoiFieldState.Loading
            val validPhone = EmergencyPoiPhoneSanitizer.sanitizeDirectPhone(poi.phoneNumber)
            val initialPhone = validPhone?.let { phone ->
                PoiFieldState.Resolved(
                    value = phone,
                    label = poi.phoneLabel ?: ResolveEmergencyPoiDetailsUseCase.DIRECT_PHONE_LABEL,
                    dialUri = EmergencyPoiPhoneSanitizer.formatDialUri(phone),
                    ctaLabel = "Dial $phone"
                )
            } ?: PoiFieldState.Loading
            return EmergencyPoiDetailUiState(
                poi = poi,
                addressState = initialAddress,
                phoneState = initialPhone
            )
        }
    }
}

/**
 * Immutable UDF state for the map-plotted Nearby Emergency Services (Police & A&E) overlay.
 *
 * Pressing the `+` EMS button plots the nearest Police Station and A&E pins directly on the map
 * sorted nearest-first; tapping a pin populates [selectedPlace] and [selectedPlaceDetail] with
 * independent per-field resolution (`DEC-014` / Spec `DEC-008`). Clicking the dialog creates an
 * [activeRoute] on the map that stays in place until `Find Me` or `Camera` is pressed again.
 */
data class EmergencyServicesUiState(
    val isOverlayVisible: Boolean = false,
    val isOverlayActive: Boolean = false,
    val isLoading: Boolean = false,
    val isStaleCache: Boolean = false,
    val canRetry: Boolean = false,
    val services: NearbyEmergencyServices? = null,
    val selectedPlace: EmergencyServicePlace? = null,
    val selectedPlaceDetail: EmergencyPoiDetailUiState? = null,
    val isEnrichingSelectedPlace: Boolean = false,
    val activeRoute: EmergencyRoute? = null,
    val selectedTravelMode: EmergencyTravelMode = EmergencyTravelMode.PEDESTRIAN,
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

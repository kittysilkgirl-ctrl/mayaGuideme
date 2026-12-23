package maya.ui.emergency

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import maya.domain.emergency.EmergencyServicePlace
import maya.domain.emergency.EmergencyServicesResult
import maya.domain.emergency.NearbyEmergencyServices
import maya.domain.location.LocationProvider
import maya.domain.model.GuidanceResult
import maya.domain.model.TelemetryValidators
import maya.domain.usecase.FindNearestEmergencyServicesUseCase

/**
 * MVVM + UDF ViewModel driving the map-plotted Nearest Police Station & Nearest A&E pins.
 *
 * Pressing the EMS button toggles pins on the map (fetching on demand if not yet shown).
 * Tapping a pin on the map selects that [EmergencyServicePlace] to reveal its address and phone.
 */
class EmergencyServicesViewModel(
    private val findNearestUseCase: FindNearestEmergencyServicesUseCase,
    private val locationProvider: LocationProvider? = null,
    externalScope: CoroutineScope? = null
) : ViewModel() {

    private val scope: CoroutineScope = externalScope ?: viewModelScope
    private val mutableUiState = MutableStateFlow(EmergencyServicesUiState())
    val uiState: StateFlow<EmergencyServicesUiState> = mutableUiState.asStateFlow()

    private var activeSearchJob: Job? = null

    fun onToggleOverlay(
        knownLatitude: Double?,
        knownLongitude: Double?
    ) {
        val current = mutableUiState.value
        if (current.isOverlayVisible && !current.isLoading) {
            onHideOverlay()
        } else {
            searchAndPlotOnMap(knownLatitude, knownLongitude)
        }
    }

    fun onSelectPlace(place: EmergencyServicePlace) {
        mutableUiState.update { state ->
            state.copy(selectedPlace = place)
        }
    }

    fun onClearSelectedPlace() {
        mutableUiState.update { state ->
            state.copy(selectedPlace = null)
        }
    }

    fun onHideOverlay() {
        activeSearchJob?.cancel()
        mutableUiState.update { state ->
            state.copy(
                isOverlayVisible = false,
                isLoading = false,
                selectedPlace = null,
                statusMessage = null,
                errorMessage = null
            )
        }
    }

    private fun searchAndPlotOnMap(
        knownLatitude: Double?,
        knownLongitude: Double?
    ) {
        activeSearchJob?.cancel()
        mutableUiState.update {
            it.copy(
                isOverlayVisible = true,
                isLoading = true,
                selectedPlace = null,
                statusMessage = LOADING_MESSAGE,
                errorMessage = null
            )
        }
        activeSearchJob = scope.launch {
            val coords = resolveCoordinates(knownLatitude, knownLongitude)
            when (val result = findNearestUseCase.execute(coords?.first, coords?.second)) {
                is EmergencyServicesResult.Success -> applySuccess(result.services)
                EmergencyServicesResult.NoLocationAvailable -> applyFailure(NO_LOCATION_MESSAGE)
                is EmergencyServicesResult.Unavailable -> applyFailure(result.message)
            }
        }
    }

    private fun applySuccess(services: NearbyEmergencyServices) {
        val foundAny = services.policeStation != null || services.accidentAndEmergency != null
        mutableUiState.update { state ->
            state.copy(
                isOverlayVisible = foundAny,
                isLoading = false,
                services = services,
                statusMessage = if (foundAny) PINS_SHOWN_HINT else null,
                errorMessage = if (foundAny) null else NONE_FOUND_MESSAGE,
                mapFitTrigger = if (foundAny) state.mapFitTrigger + 1L else state.mapFitTrigger
            )
        }
    }

    private fun applyFailure(message: String) {
        mutableUiState.update { state ->
            state.copy(
                isOverlayVisible = false,
                isLoading = false,
                statusMessage = null,
                errorMessage = message
            )
        }
    }

    private suspend fun resolveCoordinates(
        knownLatitude: Double?,
        knownLongitude: Double?
    ): Pair<Double, Double>? {
        val validKnown = knownLatitude != null &&
            knownLongitude != null &&
            TelemetryValidators.areValidCoordinates(knownLatitude, knownLongitude)
        return if (validKnown) {
            requireNotNull(knownLatitude) to requireNotNull(knownLongitude)
        } else {
            val fix = locationProvider?.takeIf { it.isLocationEnabled() }?.getCurrentFix()
            (fix as? GuidanceResult.Success)?.value?.let { it.latitude to it.longitude }
        }
    }

    companion object {
        const val LOADING_MESSAGE = "Finding nearest Police & A&E…"
        const val PINS_SHOWN_HINT = "Police & A&E shown on map — tap a pin for address & phone"
        const val NONE_FOUND_MESSAGE = "No Police Station or A&E found nearby."
        const val NO_LOCATION_MESSAGE =
            "No GPS location available yet. Enable Location or tap Find Me first."
    }
}

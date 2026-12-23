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
import maya.domain.location.LocationProvider
import maya.domain.model.GuidanceResult
import maya.domain.model.TelemetryValidators
import maya.domain.usecase.FindNearestEmergencyServicesUseCase

/**
 * MVVM + UDF ViewModel driving the Nearest Police Station & Nearest A&E dialog.
 *
 * Uses the latest known coordinates when available, or requests a single on-demand GPS fix via
 * [LocationProvider] if the user taps the Emergency button before tapping Find Me.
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

    fun onOpenAndSearch(
        knownLatitude: Double?,
        knownLongitude: Double?
    ) {
        activeSearchJob?.cancel()
        mutableUiState.update {
            it.copy(
                isDialogVisible = true,
                isLoading = true,
                selectedPlace = null,
                errorMessage = null
            )
        }
        activeSearchJob = scope.launch {
            val coords = resolveCoordinates(knownLatitude, knownLongitude)
            when (val result = findNearestUseCase.execute(coords?.first, coords?.second)) {
                is EmergencyServicesResult.Success -> {
                    mutableUiState.update { state ->
                        state.copy(
                            isLoading = false,
                            services = result.services,
                            errorMessage = null
                        )
                    }
                }
                EmergencyServicesResult.NoLocationAvailable -> {
                    mutableUiState.update { state ->
                        state.copy(
                            isLoading = false,
                            errorMessage = NO_LOCATION_MESSAGE
                        )
                    }
                }
                is EmergencyServicesResult.Unavailable -> {
                    mutableUiState.update { state ->
                        state.copy(
                            isLoading = false,
                            errorMessage = result.message
                        )
                    }
                }
            }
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

    fun onDismiss() {
        activeSearchJob?.cancel()
        mutableUiState.update { state ->
            state.copy(
                isDialogVisible = false,
                isLoading = false,
                selectedPlace = null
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
        const val NO_LOCATION_MESSAGE =
            "No GPS location available yet. Enable Location or tap Find Me first."
    }
}

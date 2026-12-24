package maya.ui.emergency

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import maya.domain.emergency.EmergencyDelayProvider
import maya.domain.emergency.EmergencyPlaceDetailsEnricher
import maya.domain.emergency.EmergencyPoiDataSourceType
import maya.domain.emergency.EmergencyRoute
import maya.domain.emergency.EmergencyRouteRepository
import maya.domain.emergency.EmergencyServicePlace
import maya.domain.emergency.EmergencyServicesResult
import maya.domain.emergency.NearbyEmergencyServices
import maya.domain.emergency.NetworkTransitionObserver
import maya.domain.location.LocationProvider
import maya.domain.model.GuidanceResult
import maya.domain.model.TelemetryValidators
import maya.domain.usecase.FindNearestEmergencyServicesUseCase
import maya.domain.usecase.LoadNearbyEmergencyServicesUseCase

private typealias EmergencyLookupAction = suspend (Double?, Double?, Boolean) -> EmergencyServicesResult

/**
 * Optional collaborators for [EmergencyServicesViewModel] keeping constructor arity compact.
 */
data class EmergencyServicesAssistDeps(
    val locationProvider: LocationProvider? = null,
    val networkTransitionObserver: NetworkTransitionObserver? = null,
    val placeDetailsEnricher: EmergencyPlaceDetailsEnricher? = null,
    val routeRepository: EmergencyRouteRepository? = null,
    val delayProvider: EmergencyDelayProvider = EmergencyDelayProvider { delay(it) }
)

/**
 * MVVM + UDF ViewModel driving the resilient map-plotted Police Station & A&E overlay
 * (`DEC-013` / Spec `DEC-007`), web-gated A&E/Police detail enrichment, and persistent map
 * routing until `Find Me` or `Camera` is pressed again.
 */
class EmergencyServicesViewModel private constructor(
    private val lookupAction: EmergencyLookupAction,
    private val deps: EmergencyServicesAssistDeps,
    externalScope: CoroutineScope?
) : ViewModel() {

    constructor(
        loadNearbyUseCase: LoadNearbyEmergencyServicesUseCase,
        deps: EmergencyServicesAssistDeps,
        externalScope: CoroutineScope? = null
    ) : this(
        lookupAction = { lat, lon, forceRefresh ->
            loadNearbyUseCase.execute(lat, lon, forceRefresh)
        },
        deps = deps,
        externalScope = externalScope
    )

    constructor(
        loadNearbyUseCase: LoadNearbyEmergencyServicesUseCase,
        locationProvider: LocationProvider? = null,
        networkTransitionObserver: NetworkTransitionObserver? = null,
        delayProvider: EmergencyDelayProvider = EmergencyDelayProvider { delay(it) },
        externalScope: CoroutineScope? = null
    ) : this(
        lookupAction = { lat, lon, forceRefresh ->
            loadNearbyUseCase.execute(lat, lon, forceRefresh)
        },
        deps = EmergencyServicesAssistDeps(
            locationProvider = locationProvider,
            networkTransitionObserver = networkTransitionObserver,
            delayProvider = delayProvider
        ),
        externalScope = externalScope
    )

    constructor(
        findNearestUseCase: FindNearestEmergencyServicesUseCase,
        locationProvider: LocationProvider? = null,
        externalScope: CoroutineScope? = null
    ) : this(
        lookupAction = { lat, lon, _ ->
            findNearestUseCase.execute(lat, lon)
        },
        deps = EmergencyServicesAssistDeps(locationProvider = locationProvider),
        externalScope = externalScope
    )

    private val scope: CoroutineScope = externalScope ?: viewModelScope
    private val mutableUiState = MutableStateFlow(EmergencyServicesUiState())
    val uiState: StateFlow<EmergencyServicesUiState> = mutableUiState.asStateFlow()

    private var activeSearchJob: Job? = null
    private var autoRefreshJob: Job? = null
    private var enrichJob: Job? = null
    private var routeJob: Job? = null
    private var lastKnownLatitude: Double? = null
    private var lastKnownLongitude: Double? = null

    init {
        deps.networkTransitionObserver?.let { observer ->
            scope.launch {
                observer.validatedNetworkTransitions().collect {
                    val state = mutableUiState.value
                    if (state.isOverlayActive && (state.errorMessage != null || state.isStaleCache)) {
                        scheduleDebouncedAutoRefresh()
                    }
                }
            }
        }
    }

    fun onToggleOverlay(
        knownLatitude: Double?,
        knownLongitude: Double?
    ) {
        if (knownLatitude != null && knownLongitude != null &&
            TelemetryValidators.areValidCoordinates(knownLatitude, knownLongitude)
        ) {
            lastKnownLatitude = knownLatitude
            lastKnownLongitude = knownLongitude
        }
        val current = mutableUiState.value
        val canHideCleanly = current.isOverlayVisible &&
            !current.isLoading &&
            !current.isStaleCache &&
            current.errorMessage == null
        if (canHideCleanly) {
            onHideOverlay()
        } else {
            val shouldForceRefresh = current.errorMessage != null || current.isStaleCache
            searchAndPlotOnMap(
                knownLatitude = knownLatitude ?: lastKnownLatitude,
                knownLongitude = knownLongitude ?: lastKnownLongitude,
                forceRefresh = shouldForceRefresh
            )
        }
    }

    fun onRetry(
        knownLatitude: Double? = lastKnownLatitude,
        knownLongitude: Double? = lastKnownLongitude
    ) {
        if (knownLatitude != null && knownLongitude != null &&
            TelemetryValidators.areValidCoordinates(knownLatitude, knownLongitude)
        ) {
            lastKnownLatitude = knownLatitude
            lastKnownLongitude = knownLongitude
        }
        searchAndPlotOnMap(
            knownLatitude = knownLatitude ?: lastKnownLatitude,
            knownLongitude = knownLongitude ?: lastKnownLongitude,
            forceRefresh = true
        )
    }

    fun onSelectPlace(place: EmergencyServicePlace) {
        enrichJob?.cancel()
        val latestPlace = EmergencyStateReducer.findLatestPlace(mutableUiState.value, place)
        val needsEnrichment = deps.placeDetailsEnricher != null &&
            (latestPlace.address.isNullOrBlank() || latestPlace.phoneNumber.isNullOrBlank())

        mutableUiState.update { state ->
            state.copy(
                selectedPlace = latestPlace,
                isEnrichingSelectedPlace = needsEnrichment
            )
        }
        if (needsEnrichment) {
            val enricher = requireNotNull(deps.placeDetailsEnricher)
            enrichJob = scope.launch {
                val enriched = enricher.enrichIfNeeded(latestPlace)
                mutableUiState.update { state ->
                    EmergencyStateReducer.applyEnrichedPlace(state, latestPlace.id, enriched)
                }
            }
        }
    }

    fun onClearSelectedPlace() {
        enrichJob?.cancel()
        mutableUiState.update { state ->
            state.copy(selectedPlace = null, isEnrichingSelectedPlace = false)
        }
    }

    fun onShowRouteToPlace(
        place: EmergencyServicePlace,
        knownLatitude: Double? = lastKnownLatitude,
        knownLongitude: Double? = lastKnownLongitude
    ) {
        if (knownLatitude != null && knownLongitude != null &&
            TelemetryValidators.areValidCoordinates(knownLatitude, knownLongitude)
        ) {
            lastKnownLatitude = knownLatitude
            lastKnownLongitude = knownLongitude
        }
        enrichJob?.cancel()
        routeJob?.cancel()
        val target = EmergencyStateReducer.findLatestPlace(mutableUiState.value, place)
        mutableUiState.update { state ->
            state.copy(
                selectedPlace = null,
                isEnrichingSelectedPlace = false,
                isLoadingRoute = true,
                statusMessage = "Building route to ${target.name}…",
                errorMessage = null
            )
        }
        routeJob = scope.launch {
            val coords = resolveCoordinates(
                knownLatitude = knownLatitude ?: lastKnownLatitude,
                knownLongitude = knownLongitude ?: lastKnownLongitude
            )
            if (coords == null) {
                mutableUiState.update { state ->
                    state.copy(
                        isLoadingRoute = false,
                        statusMessage = null,
                        errorMessage = NO_LOCATION_MESSAGE
                    )
                }
            } else {
                val route = deps.routeRepository?.buildRoute(coords.first, coords.second, target)
                    ?: EmergencyRoute.directFallback(coords.first, coords.second, target)
                mutableUiState.update { state -> EmergencyStateReducer.applyRoute(state, route) }
            }
        }
    }

    fun onClearRoute() {
        val current = mutableUiState.value
        if (current.activeRoute == null && !current.isLoadingRoute) return
        routeJob?.cancel()
        mutableUiState.update(EmergencyStateReducer::clearRoute)
    }

    fun onHideOverlay() {
        activeSearchJob?.cancel()
        autoRefreshJob?.cancel()
        enrichJob?.cancel()
        routeJob?.cancel()
        mutableUiState.update { state ->
            state.copy(
                isOverlayVisible = false,
                isOverlayActive = false,
                isLoading = false,
                isStaleCache = false,
                canRetry = false,
                selectedPlace = null,
                isEnrichingSelectedPlace = false,
                activeRoute = null,
                isLoadingRoute = false,
                statusMessage = null,
                errorMessage = null
            )
        }
    }

    private fun scheduleDebouncedAutoRefresh() {
        autoRefreshJob?.cancel()
        autoRefreshJob = scope.launch {
            deps.delayProvider.delayMillis(AUTO_REFRESH_DEBOUNCE_MS)
            val state = mutableUiState.value
            val stillNeedsRecovery = state.isOverlayActive &&
                !state.isLoading &&
                (state.errorMessage != null || state.isStaleCache)
            if (stillNeedsRecovery) {
                searchAndPlotOnMap(
                    knownLatitude = lastKnownLatitude,
                    knownLongitude = lastKnownLongitude,
                    forceRefresh = true
                )
            }
        }
    }

    private fun searchAndPlotOnMap(
        knownLatitude: Double?,
        knownLongitude: Double?,
        forceRefresh: Boolean
    ) {
        activeSearchJob?.cancel()
        mutableUiState.update { state ->
            val keepExistingPins = state.isOverlayVisible && state.visiblePlaces.isNotEmpty()
            state.copy(
                isOverlayVisible = true,
                isOverlayActive = true,
                isLoading = true,
                canRetry = false,
                selectedPlace = if (keepExistingPins) state.selectedPlace else null,
                statusMessage = LOADING_MESSAGE,
                errorMessage = null
            )
        }
        activeSearchJob = scope.launch {
            val coords = resolveCoordinates(knownLatitude, knownLongitude)
            val result = lookupAction(coords?.first, coords?.second, forceRefresh)
            mutableUiState.update { state ->
                when (result) {
                    is EmergencyServicesResult.Success ->
                        EmergencyStateReducer.applySuccess(state, result.services)
                    EmergencyServicesResult.NoLocationAvailable ->
                        EmergencyStateReducer.applyFailure(state, NO_LOCATION_MESSAGE)
                    is EmergencyServicesResult.Unavailable ->
                        EmergencyStateReducer.applyFailure(state, result.message)
                }
            }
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
            val fix = deps.locationProvider?.takeIf { it.isLocationEnabled() }?.getCurrentFix()
            (fix as? GuidanceResult.Success)?.value?.let { it.latitude to it.longitude }
        }
    }

    companion object {
        const val AUTO_REFRESH_DEBOUNCE_MS = 1_500L
        const val LOADING_MESSAGE = "Finding nearest Police & A&E…"
        const val PINS_SHOWN_HINT = "Police & A&E shown on map — tap a pin for address & phone"
        const val STALE_CACHE_NOTICE = "Showing saved nearby Police & A&E (offline/cached)"
        const val NONE_FOUND_MESSAGE = "No Police Station or A&E found nearby."
        const val NO_LOCATION_MESSAGE =
            "No GPS location available yet. Enable Location or tap Find Me first."
    }
}

private object EmergencyStateReducer {
    fun findLatestPlace(
        state: EmergencyServicesUiState,
        fallback: EmergencyServicePlace
    ): EmergencyServicePlace {
        val services = state.services
        return when (fallback.id) {
            services?.policeStation?.id -> services.policeStation
            services?.accidentAndEmergency?.id -> services.accidentAndEmergency
            else -> fallback
        }
    }

    fun applySuccess(
        state: EmergencyServicesUiState,
        services: NearbyEmergencyServices
    ): EmergencyServicesUiState {
        val foundAny = services.hasAnyPlace()
        val isStale = foundAny && services.source == EmergencyPoiDataSourceType.STALE_CACHE
        val statusText = when {
            state.activeRoute != null -> state.activeRoute.formatSummary()
            !foundAny -> null
            isStale -> EmergencyServicesViewModel.STALE_CACHE_NOTICE
            else -> EmergencyServicesViewModel.PINS_SHOWN_HINT
        }
        return state.copy(
            isOverlayVisible = foundAny,
            isOverlayActive = true,
            isLoading = false,
            isStaleCache = isStale,
            canRetry = !foundAny || isStale,
            services = services,
            statusMessage = statusText,
            errorMessage = if (foundAny) null else EmergencyServicesViewModel.NONE_FOUND_MESSAGE,
            mapFitTrigger = if (foundAny) state.mapFitTrigger + 1L else state.mapFitTrigger
        )
    }

    fun applyFailure(
        state: EmergencyServicesUiState,
        message: String
    ): EmergencyServicesUiState = state.copy(
        isOverlayVisible = false,
        isOverlayActive = true,
        isLoading = false,
        isStaleCache = false,
        canRetry = true,
        statusMessage = null,
        errorMessage = message
    )

    fun applyEnrichedPlace(
        state: EmergencyServicesUiState,
        placeId: String,
        enriched: EmergencyServicePlace
    ): EmergencyServicesUiState {
        val updatedServices = state.services?.let { s ->
            s.copy(
                policeStation = if (s.policeStation?.id == placeId) enriched else s.policeStation,
                accidentAndEmergency = if (s.accidentAndEmergency?.id == placeId) {
                    enriched
                } else {
                    s.accidentAndEmergency
                }
            )
        }
        val updatedSelected = if (state.selectedPlace?.id == placeId) enriched else state.selectedPlace
        val updatedRoute = state.activeRoute?.let { r ->
            if (r.destination.id == placeId) r.copy(destination = enriched) else r
        }
        return state.copy(
            services = updatedServices,
            selectedPlace = updatedSelected,
            isEnrichingSelectedPlace = false,
            activeRoute = updatedRoute
        )
    }

    fun applyRoute(
        state: EmergencyServicesUiState,
        route: EmergencyRoute
    ): EmergencyServicesUiState = state.copy(
        activeRoute = route,
        isOverlayVisible = true,
        isOverlayActive = true,
        isLoadingRoute = false,
        statusMessage = route.formatSummary(),
        errorMessage = null,
        routeFitTrigger = state.routeFitTrigger + 1L
    )

    fun clearRoute(state: EmergencyServicesUiState): EmergencyServicesUiState {
        val restoredStatus = when {
            !state.isOverlayVisible || state.services?.hasAnyPlace() != true -> null
            state.isStaleCache -> EmergencyServicesViewModel.STALE_CACHE_NOTICE
            else -> EmergencyServicesViewModel.PINS_SHOWN_HINT
        }
        return state.copy(
            activeRoute = null,
            isLoadingRoute = false,
            statusMessage = restoredStatus
        )
    }
}

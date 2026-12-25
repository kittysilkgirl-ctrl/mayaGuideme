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
import maya.domain.emergency.EmergencyPoiContactDetails
import maya.domain.emergency.EmergencyPoiDataSourceType
import maya.domain.emergency.EmergencyRoute
import maya.domain.emergency.EmergencyRouteRepository
import maya.domain.emergency.EmergencyServicePlace
import maya.domain.emergency.EmergencyServicesResult
import maya.domain.emergency.EmergencyTravelMode
import maya.domain.emergency.NearbyEmergencyServices
import maya.domain.emergency.NetworkTransitionObserver
import maya.domain.emergency.PoiFieldState
import maya.domain.location.LocationProvider
import maya.domain.model.GuidanceResult
import maya.domain.model.TelemetryValidators
import maya.domain.usecase.LoadNearbyEmergencyServicesInteractor
import maya.domain.usecase.ResolveEmergencyPoiDetailsInteractor
import maya.domain.usecase.ResolveEmergencyPoiDetailsUseCase

private data class EmergencyLookupHooks(
    val lookup: suspend (Double?, Double?, Boolean) -> EmergencyServicesResult,
    val peekCached: (Double?, Double?) -> NearbyEmergencyServices? = { _, _ -> null },
    val preCache: suspend (Double?, Double?) -> EmergencyServicesResult = { lat, lon ->
        lookup(lat, lon, false)
    }
)

/**
 * Optional collaborators for [EmergencyServicesViewModel] keeping constructor arity compact.
 */
data class EmergencyServicesAssistDeps(
    val locationProvider: LocationProvider? = null,
    val networkTransitionObserver: NetworkTransitionObserver? = null,
    val placeDetailsEnricher: EmergencyPlaceDetailsEnricher? = null,
    val resolvePoiDetailsUseCase: ResolveEmergencyPoiDetailsInteractor? = null,
    val routeRepository: EmergencyRouteRepository? = null,
    val delayProvider: EmergencyDelayProvider = EmergencyDelayProvider { delay(it) }
)

/**
 * MVVM + UDF ViewModel driving the resilient map-plotted Police Station & A&E overlay
 * (`DEC-013`, `DEC-014`, `DEC-015`):
 * - `0 ms` synchronous first-frame pin rendering from in-memory / DataStore+Tink pre-cache
 * - Silent `8,000 m` background pre-caching with `1,500 m` Haversine drift invalidation
 * - Per-field bounded detail sheet resolution with UK `101`/`111` fallback
 * - Valhalla/OSRM pedestrian routing with offline bearing fallback & Bus/Transit toggle hook.
 */
class EmergencyServicesViewModel private constructor(
    private val hooks: EmergencyLookupHooks,
    private val deps: EmergencyServicesAssistDeps,
    externalScope: CoroutineScope?
) : ViewModel() {

    constructor(
        loadNearbyUseCase: LoadNearbyEmergencyServicesInteractor,
        deps: EmergencyServicesAssistDeps,
        externalScope: CoroutineScope? = null
    ) : this(
        hooks = EmergencyLookupHooks(
            lookup = loadNearbyUseCase::execute,
            peekCached = loadNearbyUseCase::peekCachedForImmediateRender,
            preCache = loadNearbyUseCase::preCache
        ),
        deps = deps,
        externalScope = externalScope
    )

    constructor(
        loadNearbyUseCase: LoadNearbyEmergencyServicesInteractor,
        locationProvider: LocationProvider? = null,
        networkTransitionObserver: NetworkTransitionObserver? = null,
        delayProvider: EmergencyDelayProvider = EmergencyDelayProvider { delay(it) },
        externalScope: CoroutineScope? = null
    ) : this(
        hooks = EmergencyLookupHooks(
            lookup = loadNearbyUseCase::execute,
            peekCached = loadNearbyUseCase::peekCachedForImmediateRender,
            preCache = loadNearbyUseCase::preCache
        ),
        deps = EmergencyServicesAssistDeps(
            locationProvider = locationProvider,
            networkTransitionObserver = networkTransitionObserver,
            delayProvider = delayProvider
        ),
        externalScope = externalScope
    )

    private val scope: CoroutineScope = externalScope ?: viewModelScope
    private val mutableUiState = MutableStateFlow(EmergencyServicesUiState())
    val uiState: StateFlow<EmergencyServicesUiState> = mutableUiState.asStateFlow()

    private var activeSearchJob: Job? = null
    private var preCacheJob: Job? = null
    private var autoRefreshJob: Job? = null
    private var activePoiLookupId: String? = null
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
                        autoRefreshJob?.cancel()
                        autoRefreshJob = scope.launch {
                            deps.delayProvider.delayMillis(AUTO_REFRESH_DEBOUNCE_MS)
                            val latest = mutableUiState.value
                            val needsRecovery = latest.isOverlayActive &&
                                !latest.isLoading &&
                                (latest.errorMessage != null || latest.isStaleCache)
                            if (needsRecovery) {
                                launchSearchAction(lastKnownLatitude, lastKnownLongitude, true)
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Silently warms the `8,000 m` DataStore + Tink AES-256 cache and in-memory hot snapshot
     * when a valid GPS fix arrives so tapping the EMS button renders pins in `0 ms`.
     */
    fun preCacheForLocation(latitude: Double?, longitude: Double?) {
        val valid = latitude != null &&
            longitude != null &&
            TelemetryValidators.areValidCoordinates(latitude, longitude)
        if (valid) {
            lastKnownLatitude = latitude
            lastKnownLongitude = longitude
            if (hooks.peekCached(latitude, longitude) == null && preCacheJob?.isActive != true) {
                preCacheJob = scope.launch {
                    hooks.preCache(latitude, longitude)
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
            val lat = knownLatitude ?: lastKnownLatitude
            val lon = knownLongitude ?: lastKnownLongitude
            val shouldForceRefresh = current.errorMessage != null || current.isStaleCache
            val instantCached = if (!shouldForceRefresh) hooks.peekCached(lat, lon) else null
            if (instantCached != null) {
                activeSearchJob?.cancel()
                mutableUiState.update { state -> EmergencyStateReducer.applySuccess(state, instantCached) }
            } else {
                launchSearchAction(lat, lon, shouldForceRefresh)
            }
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
        launchSearchAction(
            knownLatitude ?: lastKnownLatitude,
            knownLongitude ?: lastKnownLongitude,
            true
        )
    }

    fun onSelectTravelMode(mode: EmergencyTravelMode) {
        val previous = mutableUiState.value.selectedTravelMode
        if (previous == mode) return
        mutableUiState.update { state -> state.copy(selectedTravelMode = mode) }
        val activeDestination = mutableUiState.value.activeRoute?.destination
        if (activeDestination != null) {
            onShowRouteToPlace(activeDestination, lastKnownLatitude, lastKnownLongitude)
        }
    }

    fun onSelectPlace(place: EmergencyServicePlace) {
        enrichJob?.cancel()
        val latestPlace = EmergencyStateReducer.findLatestPlace(mutableUiState.value, place)
        activePoiLookupId = latestPlace.id

        val useCase = deps.resolvePoiDetailsUseCase
        if (useCase != null) {
            val initialDetail = EmergencyPoiDetailUiState.initialFor(latestPlace)
            mutableUiState.update { state ->
                state.copy(
                    selectedPlace = latestPlace,
                    selectedPlaceDetail = initialDetail,
                    isEnrichingSelectedPlace = initialDetail.isStillLoading
                )
            }
            enrichJob = scope.launch {
                useCase.resolveAsFlow(latestPlace).collect { details ->
                    if (activePoiLookupId == latestPlace.id) {
                        mutableUiState.update { state ->
                            EmergencyStateReducer.applyContactDetails(state, latestPlace.id, details)
                        }
                    }
                }
            }
            return
        }

        val enricher = deps.placeDetailsEnricher
        val needsEnrichment = enricher != null &&
            (latestPlace.address.isNullOrBlank() || latestPlace.phoneNumber.isNullOrBlank())
        val initialDetail = EmergencyPoiDetailUiState.initialFor(latestPlace)
        mutableUiState.update { state ->
            state.copy(
                selectedPlace = latestPlace,
                selectedPlaceDetail = initialDetail,
                isEnrichingSelectedPlace = needsEnrichment
            )
        }
        if (needsEnrichment) {
            enrichJob = scope.launch {
                val enriched = requireNotNull(enricher).enrichIfNeeded(latestPlace)
                if (activePoiLookupId == latestPlace.id) {
                    mutableUiState.update { state ->
                        EmergencyStateReducer.applyEnrichedPlace(state, latestPlace.id, enriched)
                    }
                }
            }
        }
    }

    fun onClearSelectedPlace() {
        activePoiLookupId = null
        enrichJob?.cancel()
        mutableUiState.update { state ->
            state.copy(
                selectedPlace = null,
                selectedPlaceDetail = null,
                isEnrichingSelectedPlace = false
            )
        }
    }

    fun onDialerUnavailable(displayNumber: String) {
        val message = "No phone dialer app available on this device — number: $displayNumber"
        mutableUiState.update { state ->
            state.copy(
                selectedPlaceDetail = state.selectedPlaceDetail?.copy(dialerNotice = message)
            )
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
        activePoiLookupId = null
        enrichJob?.cancel()
        routeJob?.cancel()
        val target = EmergencyStateReducer.findLatestPlace(mutableUiState.value, place)
        val travelMode = mutableUiState.value.selectedTravelMode
        mutableUiState.update { state ->
            state.copy(
                selectedPlace = null,
                selectedPlaceDetail = null,
                isEnrichingSelectedPlace = false,
                isLoadingRoute = true,
                statusMessage = "Building ${travelMode.displayLabel.lowercase()} route to ${target.name}…",
                errorMessage = null
            )
        }
        routeJob = scope.launch {
            val coords = EmergencyStateReducer.resolveCoordinates(
                locationProvider = deps.locationProvider,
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
                val route = deps.routeRepository?.buildRoute(
                    originLat = coords.first,
                    originLon = coords.second,
                    destination = target,
                    travelMode = travelMode
                ) ?: EmergencyRoute.directFallback(coords.first, coords.second, target, travelMode)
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
        activePoiLookupId = null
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
                selectedPlaceDetail = null,
                isEnrichingSelectedPlace = false,
                activeRoute = null,
                isLoadingRoute = false,
                statusMessage = null,
                errorMessage = null
            )
        }
    }

    private val launchSearchAction: (Double?, Double?, Boolean) -> Unit = { knownLat, knownLon, forceRefresh ->
        activeSearchJob?.cancel()
        mutableUiState.update { state ->
            val keepExistingPins = state.isOverlayVisible && state.visiblePlaces.isNotEmpty()
            state.copy(
                isOverlayVisible = true,
                isOverlayActive = true,
                isLoading = true,
                canRetry = false,
                selectedPlace = if (keepExistingPins) state.selectedPlace else null,
                selectedPlaceDetail = if (keepExistingPins) state.selectedPlaceDetail else null,
                statusMessage = LOADING_MESSAGE,
                errorMessage = null
            )
        }
        activeSearchJob = scope.launch {
            val coords = EmergencyStateReducer.resolveCoordinates(
                locationProvider = deps.locationProvider,
                knownLatitude = knownLat,
                knownLongitude = knownLon
            )
            val result = hooks.lookup(coords?.first, coords?.second, forceRefresh)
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
    suspend fun resolveCoordinates(
        locationProvider: LocationProvider?,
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

    fun applyContactDetails(
        state: EmergencyServicesUiState,
        placeId: String,
        details: EmergencyPoiContactDetails
    ): EmergencyServicesUiState {
        val basePlace = state.selectedPlace?.takeIf { it.id == placeId } ?: return state
        val resolvedAddr = (details.addressState as? PoiFieldState.Resolved)?.value
        val resolvedPhone = details.phoneState as? PoiFieldState.Resolved
        val updatedPlace = basePlace.copy(
            address = resolvedAddr ?: basePlace.address,
            phoneNumber = resolvedPhone?.value ?: basePlace.phoneNumber,
            phoneLabel = resolvedPhone?.label ?: basePlace.phoneLabel
        )
        val detailUi = EmergencyPoiDetailUiState(
            poi = updatedPlace,
            addressState = details.addressState,
            phoneState = details.phoneState,
            dialerNotice = state.selectedPlaceDetail?.takeIf { it.poi.id == placeId }?.dialerNotice
        )
        return replaceCachedPlace(state, placeId, updatedPlace).copy(
            selectedPlace = updatedPlace,
            selectedPlaceDetail = detailUi,
            isEnrichingSelectedPlace = detailUi.isStillLoading
        )
    }

    fun applyEnrichedPlace(
        state: EmergencyServicesUiState,
        placeId: String,
        enriched: EmergencyServicePlace
    ): EmergencyServicesUiState {
        val isCurrent = state.selectedPlace?.id == placeId
        val updatedDetail = if (isCurrent) {
            EmergencyPoiDetailUiState(
                poi = enriched,
                addressState = enriched.address?.let { PoiFieldState.Resolved(it) }
                    ?: PoiFieldState.Unavailable(ResolveEmergencyPoiDetailsUseCase.ADDRESS_UNAVAILABLE_TEXT),
                phoneState = enriched.phoneNumber?.let { phone ->
                    PoiFieldState.Resolved(
                        value = phone,
                        label = enriched.phoneLabel ?: ResolveEmergencyPoiDetailsUseCase.DIRECT_PHONE_LABEL,
                        dialUri = maya.domain.emergency.EmergencyPoiPhoneSanitizer.formatDialUri(phone),
                        ctaLabel = "Dial $phone"
                    )
                } ?: PoiFieldState.Unavailable(ResolveEmergencyPoiDetailsUseCase.PHONE_UNAVAILABLE_TEXT)
            )
        } else {
            state.selectedPlaceDetail
        }
        return replaceCachedPlace(state, placeId, enriched).copy(
            selectedPlace = if (isCurrent) enriched else state.selectedPlace,
            selectedPlaceDetail = updatedDetail,
            isEnrichingSelectedPlace = false
        )
    }

    private fun replaceCachedPlace(
        state: EmergencyServicesUiState,
        placeId: String,
        updated: EmergencyServicePlace
    ): EmergencyServicesUiState {
        val updatedServices = state.services?.let { s ->
            s.copy(
                policeStation = if (s.policeStation?.id == placeId) updated else s.policeStation,
                accidentAndEmergency = if (s.accidentAndEmergency?.id == placeId) {
                    updated
                } else {
                    s.accidentAndEmergency
                }
            )
        }
        val updatedRoute = state.activeRoute?.let { r ->
            if (r.destination.id == placeId) r.copy(destination = updated) else r
        }
        return state.copy(services = updatedServices, activeRoute = updatedRoute)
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

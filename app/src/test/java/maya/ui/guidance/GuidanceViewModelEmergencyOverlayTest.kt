package maya.ui.guidance

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import maya.domain.emergency.EmergencyDelayProvider
import maya.domain.emergency.EmergencyFetchOutcome
import maya.domain.emergency.EmergencyLookupFailure
import maya.domain.emergency.EmergencyPlaceDetailsEnricher
import maya.domain.emergency.EmergencyPoiDataSourceType
import maya.domain.emergency.EmergencyRoute
import maya.domain.emergency.EmergencyRouteRepository
import maya.domain.emergency.EmergencyServicePlace
import maya.domain.emergency.EmergencyServiceType
import maya.domain.emergency.EmergencyServicesRepository
import maya.domain.emergency.NearbyEmergencyServices
import maya.domain.emergency.NetworkTransitionObserver
import maya.domain.emergency.RouteCoordinate
import maya.domain.usecase.LoadNearbyEmergencyServicesUseCase
import maya.ui.emergency.EmergencyServicesAssistDeps
import maya.ui.emergency.EmergencyServicesViewModel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 1:1 BDD unit tests for the Police & A&E overlay ViewModel behavior covering
 * `emergency-services-overlay-resilience-and-caching.yaml` Scenarios 1, 4, 5, and 6.
 */
class GuidanceViewModelEmergencyOverlayTest {

    private lateinit var testScope: CoroutineScope
    private val originLat = 51.79477
    private val originLon = -1.28262

    @Before
    fun setUp() {
        testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        testScope.cancel()
    }

    @Test
    fun `Scenario 1 - live lookup renders Police and A&E sorted nearest-first with exact status pill`() {
        val repo = ScriptedEmergencyRepository(
            sequenceOf(EmergencyFetchOutcome.Success(sampleServices(EmergencyPoiDataSourceType.LIVE)))
        )
        val vm = EmergencyServicesViewModel(
            loadNearbyUseCase = LoadNearbyEmergencyServicesUseCase(repo),
            delayProvider = EmergencyDelayProvider { },
            externalScope = testScope
        )

        vm.onToggleOverlay(originLat, originLon)

        val state = vm.uiState.value
        assertTrue(state.isOverlayVisible)
        assertTrue(state.isOverlayActive)
        assertFalse(state.isStaleCache)
        assertFalse(state.canRetry)
        assertNull(state.errorMessage)
        assertEquals(
            "Police & A&E shown on map — tap a pin for address & phone",
            state.statusMessage
        )
        // Sorted nearest-first: Kidlington Police (3.2 km) before John Radcliffe A&E (5.5 km)
        assertEquals(2, state.visiblePlaces.size)
        assertEquals("Kidlington Police Station", state.visiblePlaces[0].name)
        assertEquals("John Radcliffe Hospital", state.visiblePlaces[1].name)

        // Tapping a pin opens its address & phone details cleanly
        vm.onSelectPlace(state.visiblePlaces[0])
        assertEquals("101", vm.uiState.value.selectedPlace?.phoneNumber)
    }

    @Test
    fun `Scenario 4 - stale local cache keeps pins rendered with honest offline cached notice`() {
        val repo = ScriptedEmergencyRepository(
            sequenceOf(EmergencyFetchOutcome.Success(sampleServices(EmergencyPoiDataSourceType.STALE_CACHE)))
        )
        val vm = EmergencyServicesViewModel(
            loadNearbyUseCase = LoadNearbyEmergencyServicesUseCase(repo),
            delayProvider = EmergencyDelayProvider { },
            externalScope = testScope
        )

        vm.onToggleOverlay(originLat, originLon)

        val state = vm.uiState.value
        assertTrue(state.isOverlayVisible)
        assertTrue(state.isStaleCache)
        assertTrue(state.canRetry)
        assertNull(state.errorMessage)
        assertEquals(
            "Showing saved nearby Police & A&E (offline/cached)",
            state.statusMessage
        )
        assertEquals(2, state.visiblePlaces.size)
    }

    @Test
    fun `Scenario 5 - unreachable banner surfaces with tap-to-retry when mirrors and cache both miss`() {
        val repo = ScriptedEmergencyRepository(
            sequenceOf(
                EmergencyFetchOutcome.Failure(
                    EmergencyLookupFailure.HttpRateLimited(429, "https://overpass-api.de/api/interpreter")
                ),
                EmergencyFetchOutcome.Success(sampleServices(EmergencyPoiDataSourceType.LIVE))
            )
        )
        val vm = EmergencyServicesViewModel(
            loadNearbyUseCase = LoadNearbyEmergencyServicesUseCase(repo),
            delayProvider = EmergencyDelayProvider { },
            externalScope = testScope
        )

        vm.onToggleOverlay(originLat, originLon)

        val failed = vm.uiState.value
        assertFalse(failed.isOverlayVisible)
        assertTrue(failed.isOverlayActive)
        assertTrue(failed.canRetry)
        assertEquals(
            "Emergency services directory temporarily unreachable.",
            failed.errorMessage
        )

        // Manual tap-to-retry recovers cleanly
        vm.onRetry()

        val recovered = vm.uiState.value
        assertTrue(recovered.isOverlayVisible)
        assertNull(recovered.errorMessage)
        assertEquals(EmergencyServicesViewModel.PINS_SHOWN_HINT, recovered.statusMessage)
        assertEquals(2, recovered.visiblePlaces.size)
    }

    @Test
    fun `Scenario 6 - validated Wi-Fi to 5G transition triggers 1500ms debounced refresh and clears banner`() {
        val transitions = MutableSharedFlow<String>(extraBufferCapacity = 4)
        val recordedDelays = mutableListOf<Long>()
        val repo = ScriptedEmergencyRepository(
            sequenceOf(
                EmergencyFetchOutcome.Failure(
                    EmergencyLookupFailure.NetworkTimeout("https://overpass-api.de/api/interpreter")
                ),
                EmergencyFetchOutcome.Success(sampleServices(EmergencyPoiDataSourceType.LIVE))
            )
        )

        val vm = EmergencyServicesViewModel(
            loadNearbyUseCase = LoadNearbyEmergencyServicesUseCase(repo),
            networkTransitionObserver = NetworkTransitionObserver { transitions },
            delayProvider = EmergencyDelayProvider { millis -> recordedDelays += millis },
            externalScope = testScope
        )

        // 1. User enables overlay on rate-limited hotel Wi-Fi -> unreachable banner shown
        vm.onToggleOverlay(originLat, originLon)
        assertEquals(
            "Emergency services directory temporarily unreachable.",
            vm.uiState.value.errorMessage
        )

        // 2. ConnectivityManager reports validated transition to 5G (CELLULAR)
        assertTrue(transitions.tryEmit("CELLULAR"))

        // 3. Single 1500ms debounced refresh runs automatically, clears banner, and plots pins
        assertEquals(listOf(EmergencyServicesViewModel.AUTO_REFRESH_DEBOUNCE_MS), recordedDelays)
        assertEquals(2, repo.calls)
        val recovered = vm.uiState.value
        assertTrue(recovered.isOverlayVisible)
        assertNull(recovered.errorMessage)
        assertFalse(recovered.isStaleCache)
        assertEquals(EmergencyServicesViewModel.PINS_SHOWN_HINT, recovered.statusMessage)
        assertEquals(2, recovered.visiblePlaces.size)
    }

    @Test
    fun `tapping A&E pin enriches missing address and non-emergency phone online and caches on state`() {
        var enrichCalls = 0
        val sparseAe = EmergencyServicePlace(
            id = "way/202",
            type = EmergencyServiceType.ACCIDENT_AND_EMERGENCY,
            name = "John Radcliffe Hospital",
            latitude = 51.7638,
            longitude = -1.2198,
            distanceMeters = 5_520.0,
            address = null,
            phoneNumber = null,
            hasConfirmedAeDepartment = true
        )
        val services = NearbyEmergencyServices(
            policeStation = sampleServices(EmergencyPoiDataSourceType.LIVE).policeStation,
            accidentAndEmergency = sparseAe,
            searchRadiusMeters = 10_000,
            source = EmergencyPoiDataSourceType.LIVE
        )
        val repo = ScriptedEmergencyRepository(sequenceOf(EmergencyFetchOutcome.Success(services)))
        val enricher = object : EmergencyPlaceDetailsEnricher {
            override suspend fun enrichIfNeeded(place: EmergencyServicePlace): EmergencyServicePlace {
                enrichCalls++
                return place.copy(
                    address = "Headley Way, Headington, Oxford, OX3 9DU",
                    phoneNumber = "+44 1865 741166",
                    phoneLabel = "Non-emergency hospital switchboard"
                )
            }
        }
        val vm = EmergencyServicesViewModel(
            loadNearbyUseCase = LoadNearbyEmergencyServicesUseCase(repo),
            deps = EmergencyServicesAssistDeps(
                placeDetailsEnricher = enricher,
                delayProvider = EmergencyDelayProvider { }
            ),
            externalScope = testScope
        )

        vm.onToggleOverlay(originLat, originLon)
        vm.onSelectPlace(sparseAe)

        assertEquals(1, enrichCalls)
        assertFalse(vm.uiState.value.isEnrichingSelectedPlace)
        assertEquals("Headley Way, Headington, Oxford, OX3 9DU", vm.uiState.value.selectedPlace?.address)
        assertEquals("+44 1865 741166", vm.uiState.value.selectedPlace?.phoneNumber)
        assertEquals(
            "Headley Way, Headington, Oxford, OX3 9DU",
            vm.uiState.value.services?.accidentAndEmergency?.address
        )

        // Dismissing and re-tapping the same pin reuses cached enriched details without re-fetching
        vm.onClearSelectedPlace()
        vm.onSelectPlace(sparseAe)
        assertEquals(1, enrichCalls)
        assertEquals("+44 1865 741166", vm.uiState.value.selectedPlace?.phoneNumber)
    }

    @Test
    fun `clicking dialog plots route on map and keeps it until Find Me or Camera clears it`() {
        val repo = ScriptedEmergencyRepository(
            sequenceOf(EmergencyFetchOutcome.Success(sampleServices(EmergencyPoiDataSourceType.LIVE)))
        )
        val routeRepo = object : EmergencyRouteRepository {
            override suspend fun buildRoute(
                originLat: Double,
                originLon: Double,
                destination: EmergencyServicePlace
            ): EmergencyRoute = EmergencyRoute(
                destination = destination,
                waypoints = listOf(
                    RouteCoordinate(originLat, originLon),
                    RouteCoordinate(51.78, -1.25),
                    RouteCoordinate(destination.latitude, destination.longitude)
                ),
                distanceMeters = 6_100.0,
                durationSeconds = 660,
                isOfflineDirectLine = false
            )
        }
        val vm = EmergencyServicesViewModel(
            loadNearbyUseCase = LoadNearbyEmergencyServicesUseCase(repo),
            deps = EmergencyServicesAssistDeps(
                routeRepository = routeRepo,
                delayProvider = EmergencyDelayProvider { }
            ),
            externalScope = testScope
        )

        vm.onToggleOverlay(originLat, originLon)
        val ae = requireNotNull(vm.uiState.value.services?.accidentAndEmergency)
        vm.onSelectPlace(ae)
        vm.onShowRouteToPlace(ae, originLat, originLon)

        val routedState = vm.uiState.value
        assertNull(routedState.selectedPlace)
        assertNotNull(routedState.activeRoute)
        assertEquals(3, routedState.activeRoute?.waypoints?.size)
        assertEquals(1L, routedState.routeFitTrigger)
        assertTrue(routedState.statusMessage.orEmpty().contains("Route to John Radcliffe Hospital"))

        // Clearing dialog selection does NOT remove the active route
        vm.onClearSelectedPlace()
        assertNotNull(vm.uiState.value.activeRoute)

        // Pressing Find Me or Camera invokes onClearRoute(), removing the route cleanly
        vm.onClearRoute()
        assertNull(vm.uiState.value.activeRoute)
        assertEquals(EmergencyServicesViewModel.PINS_SHOWN_HINT, vm.uiState.value.statusMessage)
    }

    private fun sampleServices(source: EmergencyPoiDataSourceType): NearbyEmergencyServices =
        NearbyEmergencyServices(
            policeStation = EmergencyServicePlace(
                id = "relation/501",
                type = EmergencyServiceType.POLICE,
                name = "Kidlington Police Station",
                latitude = 51.8230,
                longitude = -1.2925,
                distanceMeters = 3_210.0,
                address = "Oxford Road, Kidlington",
                phoneNumber = "101"
            ),
            accidentAndEmergency = EmergencyServicePlace(
                id = "way/202",
                type = EmergencyServiceType.ACCIDENT_AND_EMERGENCY,
                name = "John Radcliffe Hospital",
                latitude = 51.7638,
                longitude = -1.2198,
                distanceMeters = 5_520.0,
                address = "Headley Way, Oxford OX3 9DU",
                phoneNumber = "+44 1865 741166",
                hasConfirmedAeDepartment = true
            ),
            searchRadiusMeters = 10_000,
            source = source
        )

    private class ScriptedEmergencyRepository(
        outcomes: Sequence<EmergencyFetchOutcome>
    ) : EmergencyServicesRepository {
        private val iterator = outcomes.iterator()
        var calls: Int = 0

        override suspend fun findNearestServices(
            latitude: Double,
            longitude: Double
        ): Result<NearbyEmergencyServices> = when (val o = loadNearbyServices(latitude, longitude)) {
            is EmergencyFetchOutcome.Success -> Result.success(o.services)
            is EmergencyFetchOutcome.Failure -> Result.failure(IllegalStateException(o.failure.toString()))
        }

        override suspend fun loadNearbyServices(
            latitude: Double,
            longitude: Double,
            forceRefresh: Boolean
        ): EmergencyFetchOutcome {
            calls++
            return iterator.next()
        }
    }
}

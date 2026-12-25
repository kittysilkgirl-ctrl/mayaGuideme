package maya.ui.emergency

import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import maya.domain.emergency.EmergencyServicePlace
import maya.domain.emergency.EmergencyServiceType
import maya.domain.emergency.EmergencyServicesRepository
import maya.domain.emergency.NearbyEmergencyServices
import maya.domain.location.LocationProvider
import maya.domain.model.GpsFix
import maya.domain.model.GuidanceResult
import maya.domain.usecase.LoadNearbyEmergencyServicesUseCase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class EmergencyServicesViewModelTest {

    private lateinit var testScope: CoroutineScope

    @Before
    fun setUp() {
        testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        testScope.cancel()
    }

    @Test
    fun `pressing EMS button plots police and A&E on map and tapping pin reveals phone and address`() {
        val sample = sampleServices()
        val vm = EmergencyServicesViewModel(
            loadNearbyUseCase = LoadNearbyEmergencyServicesUseCase(FakeRepo(Result.success(sample))),
            externalScope = testScope
        )

        // Pressing EMS button plots both pins on the map without opening a detail popup
        vm.onToggleOverlay(knownLatitude = 51.7533, knownLongitude = -1.2540)

        val plotted = vm.uiState.value
        assertTrue(plotted.isOverlayVisible)
        assertFalse(plotted.isLoading)
        assertNull(plotted.errorMessage)
        assertNull(plotted.selectedPlace)
        assertEquals(2, plotted.visiblePlaces.size)
        assertEquals(1L, plotted.mapFitTrigger)

        // Tapping the Police pin on the map brings up its address & phone number
        val police = requireNotNull(sample.policeStation)
        vm.onSelectPlace(police)
        assertEquals(police, vm.uiState.value.selectedPlace)
        assertEquals("St Aldate's, Oxford OX1 1SZ", vm.uiState.value.selectedPlace?.address)
        assertEquals("101", vm.uiState.value.selectedPlace?.phoneNumber)

        // Closing the detail popup keeps the pins visible on the map
        vm.onClearSelectedPlace()
        assertNull(vm.uiState.value.selectedPlace)
        assertTrue(vm.uiState.value.isOverlayVisible)

        // Pressing the EMS button again toggles pins off the map
        vm.onToggleOverlay(knownLatitude = 51.7533, knownLongitude = -1.2540)
        assertFalse(vm.uiState.value.isOverlayVisible)
        assertTrue(vm.uiState.value.visiblePlaces.isEmpty())
    }

    @Test
    fun `falls back to LocationProvider when known coordinates are null`() {
        val sample = sampleServices()
        var queriedLat: Double? = null
        val repo = object : EmergencyServicesRepository {
            override suspend fun findNearestServices(
                latitude: Double,
                longitude: Double
            ): Result<NearbyEmergencyServices> {
                queriedLat = latitude
                return Result.success(sample)
            }
        }
        val provider = object : LocationProvider {
            override fun isLocationEnabled(): Boolean = true
            override suspend fun getCurrentFix(maxAgeMs: Long, timeoutMs: Long): GuidanceResult<GpsFix> =
                GuidanceResult.Success(
                    GpsFix(
                        latitude = 51.7533,
                        longitude = -1.2540,
                        horizontalAccuracyM = 8.0f,
                        timestampEpochMs = 1_000L,
                        fixAgeMs = 100L
                    )
                )
        }
        val vm = EmergencyServicesViewModel(
            loadNearbyUseCase = LoadNearbyEmergencyServicesUseCase(repo),
            locationProvider = provider,
            externalScope = testScope
        )

        vm.onToggleOverlay(knownLatitude = null, knownLongitude = null)

        assertEquals(51.7533, queriedLat)
        assertTrue(vm.uiState.value.isOverlayVisible)
        assertEquals(2, vm.uiState.value.visiblePlaces.size)
    }

    @Test
    fun `surfaces calm error message and hides overlay when repository fails`() {
        val vm = EmergencyServicesViewModel(
            loadNearbyUseCase = LoadNearbyEmergencyServicesUseCase(
                FakeRepo(Result.failure(IOException("Offline")))
            ),
            externalScope = testScope
        )

        vm.onToggleOverlay(51.7533, -1.2540)

        assertFalse(vm.uiState.value.isOverlayVisible)
        assertFalse(vm.uiState.value.isLoading)
        assertEquals(
            LoadNearbyEmergencyServicesUseCase.UNREACHABLE_BANNER_MESSAGE,
            vm.uiState.value.errorMessage
        )
    }

    private fun sampleServices(): NearbyEmergencyServices = NearbyEmergencyServices(
        policeStation = EmergencyServicePlace(
            id = "node/1",
            type = EmergencyServiceType.POLICE,
            name = "St Aldates Police Station",
            latitude = 51.7501,
            longitude = -1.2577,
            distanceMeters = 435.0,
            address = "St Aldate's, Oxford OX1 1SZ",
            phoneNumber = "101"
        ),
        accidentAndEmergency = EmergencyServicePlace(
            id = "way/2",
            type = EmergencyServiceType.ACCIDENT_AND_EMERGENCY,
            name = "John Radcliffe Hospital",
            latitude = 51.7638,
            longitude = -1.2198,
            distanceMeters = 2_630.0,
            address = "Headley Way, Headington, Oxford OX3 9DU",
            phoneNumber = "+44 1865 741166",
            hasConfirmedAeDepartment = true
        ),
        searchRadiusMeters = 15_000
    )

    private class FakeRepo(
        private val response: Result<NearbyEmergencyServices>
    ) : EmergencyServicesRepository {
        override suspend fun findNearestServices(
            latitude: Double,
            longitude: Double
        ): Result<NearbyEmergencyServices> = response
    }
}

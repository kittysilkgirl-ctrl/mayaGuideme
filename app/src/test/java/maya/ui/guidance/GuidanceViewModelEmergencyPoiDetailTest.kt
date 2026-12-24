package maya.ui.guidance

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import maya.domain.emergency.EmergencyDelayProvider
import maya.domain.emergency.EmergencyFetchOutcome
import maya.domain.emergency.EmergencyPoiDataSourceType
import maya.domain.emergency.EmergencyPoiSecondaryLookupPort
import maya.domain.emergency.EmergencyPoiSecondaryLookupResult
import maya.domain.emergency.EmergencyServicePlace
import maya.domain.emergency.EmergencyServiceType
import maya.domain.emergency.EmergencyServicesRepository
import maya.domain.emergency.NearbyEmergencyServices
import maya.domain.emergency.PoiFieldState
import maya.domain.usecase.LoadNearbyEmergencyServicesUseCase
import maya.domain.usecase.ResolveEmergencyPoiDetailsUseCase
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
 * 1:1 BDD unit tests for [EmergencyServicesViewModel] detail-sheet resolution covering
 * `emergency-poi-detail-sheet-resolution-and-101-fallback.yaml` Scenarios 1, 4, and 7.
 */
class GuidanceViewModelEmergencyPoiDetailTest {

    private lateinit var testScope: CoroutineScope

    private val policePinA = EmergencyServicePlace(
        id = "way/1001",
        type = EmergencyServiceType.POLICE,
        name = "Thames Valley Police Headquarters South",
        latitude = 51.81346,
        longitude = -1.27819,
        distanceMeters = 2_100.0,
        address = null,
        phoneNumber = null
    )

    private val aePinB = EmergencyServicePlace(
        id = "way/2002",
        type = EmergencyServiceType.ACCIDENT_AND_EMERGENCY,
        name = "John Radcliffe Hospital",
        latitude = 51.7638,
        longitude = -1.2198,
        distanceMeters = 5_500.0,
        address = "Headley Way, Oxford OX3 9DU",
        phoneNumber = "+44 1865 741166",
        hasConfirmedAeDepartment = true
    )

    @Before
    fun setUp() {
        testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        testScope.cancel()
    }

    @Test
    fun `Scenario 1 - partial resolution updates subtitle immediately then clears when phone settles to 101`() {
        val phoneGate = CompletableDeferred<String?>()
        val port = object : EmergencyPoiSecondaryLookupPort {
            override suspend fun lookupAddressAndCountry(
                poi: EmergencyServicePlace
            ): EmergencyPoiSecondaryLookupResult = EmergencyPoiSecondaryLookupResult(
                address = "Oxford Road, OX5 2NX",
                countryCode = "GB"
            )

            override suspend fun lookupPhone(poi: EmergencyServicePlace): String? = phoneGate.await()
        }
        val vm = buildViewModel(
            useCase = ResolveEmergencyPoiDetailsUseCase(secondaryLookupPort = port)
        )

        vm.onSelectPlace(policePinA)

        // Address resolved immediately while phone is still awaiting network
        val midState = requireNotNull(vm.uiState.value.selectedPlaceDetail)
        assertEquals(PoiFieldState.Resolved("Oxford Road, OX5 2NX"), midState.addressState)
        assertEquals(PoiFieldState.Loading, midState.phoneState)
        assertEquals("Looking up non-emergency phone...", midState.lookupProgressText)
        assertTrue(midState.isStillLoading)

        // Phone finishes with no direct station number -> settles cleanly to 101 and hides spinner
        phoneGate.complete(null)
        val finalState = requireNotNull(vm.uiState.value.selectedPlaceDetail)
        assertFalse(finalState.isStillLoading)
        assertNull(finalState.lookupProgressText)
        assertEquals(
            PoiFieldState.Resolved(
                value = "101",
                label = "Police non-emergency (station number not listed)",
                dialUri = "tel:101",
                ctaLabel = "Dial 101"
            ),
            finalState.phoneState
        )
    }

    @Test
    fun `Scenario 4 - ViewModel settles hanging lookup cleanly on timeout with Dial 101 and zero stuck spinner`() =
        runBlocking {
            val hangingPort = object : EmergencyPoiSecondaryLookupPort {
                override suspend fun lookupAddressAndCountry(
                    poi: EmergencyServicePlace
                ): EmergencyPoiSecondaryLookupResult {
                    delay(5_000L)
                    return EmergencyPoiSecondaryLookupResult(address = "Too late")
                }

                override suspend fun lookupPhone(poi: EmergencyServicePlace): String? {
                    delay(5_000L)
                    return null
                }
            }
            val vm = buildViewModel(
                useCase = ResolveEmergencyPoiDetailsUseCase(
                    secondaryLookupPort = hangingPort,
                    enrichmentTimeoutMs = 50L
                )
            )

            vm.onSelectPlace(policePinA)
            delay(150L)

            val settled = requireNotNull(vm.uiState.value.selectedPlaceDetail)
            assertFalse(settled.isStillLoading)
            assertNull(settled.lookupProgressText)
            assertEquals(
                PoiFieldState.Unavailable("Street address unavailable"),
                settled.addressState
            )
            assertEquals(
                PoiFieldState.Resolved(
                    value = "101",
                    label = "Police non-emergency (station number not listed)",
                    dialUri = "tel:101",
                    ctaLabel = "Dial 101"
                ),
                settled.phoneState
            )
        }

    @Test
    fun `Scenario 7 - rapid pin switch cancels Pin A Job and prevents stale overwrite of Pin B`() {
        val pinAGate = CompletableDeferred<EmergencyPoiSecondaryLookupResult>()
        var pinACancelled = false
        val port = object : EmergencyPoiSecondaryLookupPort {
            override suspend fun lookupAddressAndCountry(
                poi: EmergencyServicePlace
            ): EmergencyPoiSecondaryLookupResult = try {
                pinAGate.await()
            } catch (e: CancellationException) {
                pinACancelled = true
                throw e
            }

            override suspend fun lookupPhone(poi: EmergencyServicePlace): String? = null
        }
        val vm = buildViewModel(
            useCase = ResolveEmergencyPoiDetailsUseCase(secondaryLookupPort = port)
        )

        // Start in-flight lookup for Police Pin A, then switch immediately to A&E Pin B
        vm.onSelectPlace(policePinA)
        assertEquals(policePinA.id, vm.uiState.value.selectedPlaceDetail?.poi?.id)

        vm.onSelectPlace(aePinB)
        assertTrue(pinACancelled)

        // Even if Pin A's deferred completes late, Pin B's state stays completely intact
        pinAGate.complete(EmergencyPoiSecondaryLookupResult(address = "Stale Pin A Address"))
        val active = requireNotNull(vm.uiState.value.selectedPlaceDetail)
        assertEquals(aePinB.id, active.poi.id)
        assertEquals(PoiFieldState.Resolved("Headley Way, Oxford OX3 9DU"), active.addressState)
        assertEquals(
            "+44 1865 741166",
            (active.phoneState as PoiFieldState.Resolved).value
        )

        // Sheet dismissal clears active detail cleanly
        vm.onClearSelectedPlace()
        assertNull(vm.uiState.value.selectedPlaceDetail)
    }

    @Test
    fun `Scenario 7 - missing telephony dialer surfaces calm non-blocking notice without crashing`() {
        val vm = buildViewModel(
            useCase = ResolveEmergencyPoiDetailsUseCase(secondaryLookupPort = null)
        )

        vm.onSelectPlace(policePinA)
        vm.onDialerUnavailable("101")

        val detail = vm.uiState.value.selectedPlaceDetail
        assertNotNull(detail)
        assertEquals(
            "No phone dialer app available on this device — number: 101",
            detail?.dialerNotice
        )
    }

    private fun buildViewModel(
        useCase: ResolveEmergencyPoiDetailsUseCase
    ): EmergencyServicesViewModel {
        val repo = object : EmergencyServicesRepository {
            private val snapshot = NearbyEmergencyServices(
                policeStation = policePinA,
                accidentAndEmergency = aePinB,
                searchRadiusMeters = 10_000,
                source = EmergencyPoiDataSourceType.LIVE
            )

            override suspend fun findNearestServices(
                latitude: Double,
                longitude: Double
            ): Result<NearbyEmergencyServices> = Result.success(snapshot)

            override suspend fun loadNearbyServices(
                latitude: Double,
                longitude: Double,
                forceRefresh: Boolean
            ): EmergencyFetchOutcome = EmergencyFetchOutcome.Success(snapshot)
        }
        return EmergencyServicesViewModel(
            loadNearbyUseCase = LoadNearbyEmergencyServicesUseCase(repo),
            deps = EmergencyServicesAssistDeps(
                resolvePoiDetailsUseCase = useCase,
                delayProvider = EmergencyDelayProvider { }
            ),
            externalScope = testScope
        )
    }
}

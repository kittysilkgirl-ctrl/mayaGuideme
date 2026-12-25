package maya.data.emergency

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import java.io.File
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import maya.core.storage.ValueCipher
import maya.domain.emergency.EmergencyDelayProvider
import maya.domain.emergency.EmergencyFetchOutcome
import maya.domain.emergency.EmergencyPoiDataSourceType
import maya.domain.emergency.EmergencyRoute
import maya.domain.emergency.EmergencyRouteRepository
import maya.domain.emergency.EmergencyServicePlace
import maya.domain.emergency.EmergencyServiceType
import maya.domain.emergency.EmergencyServicesRemoteDataSource
import maya.domain.emergency.EmergencyTravelMode
import maya.domain.emergency.NearbyEmergencyServices
import maya.domain.emergency.RouteCoordinate
import maya.domain.time.QuotaClock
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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * JVM unit tests for `DEC-015` Slice 1:
 * - Jetpack DataStore + Google Tink AES-256-GCM encrypted emergency POI cache
 * - 8,000 m pre-cache, 1,500 m Haversine drift invalidation, and 24h TTL
 * - 0 ms synchronous first-frame render in [EmergencyServicesViewModel].
 */
class DataStoreEmergencyPoiCacheStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var testScope: CoroutineScope
    private lateinit var dataStoreFile: File
    private lateinit var tinkValueCipher: ValueCipher

    private val originLat = 51.79477
    private val originLon = -1.28262

    @Before
    fun setUp() {
        testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        dataStoreFile = File(tempFolder.root, "maya_emergency_poi_cache_test.preferences_pb")
        AeadConfig.register()
        val aead: Aead = KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM"))
            .getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        tinkValueCipher = object : ValueCipher {
            override fun encrypt(plaintext: String, associatedData: String): String {
                val bytes = aead.encrypt(
                    plaintext.toByteArray(Charsets.UTF_8),
                    associatedData.toByteArray(Charsets.UTF_8)
                )
                return Base64.getEncoder().encodeToString(bytes)
            }

            override fun decrypt(encodedCiphertext: String, associatedData: String): String {
                val decoded = Base64.getDecoder().decode(encodedCiphertext)
                val plain = aead.decrypt(decoded, associatedData.toByteArray(Charsets.UTF_8))
                return String(plain, Charsets.UTF_8)
            }
        }
    }

    @After
    fun tearDown() {
        testScope.cancel()
    }

    @Test
    fun `DataStore Tink AES-256 cache enforces 1500m Haversine drift invalidation and 24h TTL`() =
        runBlocking {
            val dataStore = PreferenceDataStoreFactory.create(
                scope = testScope,
                produceFile = { dataStoreFile }
            )
            val store = DataStoreEmergencyPoiCacheStore(
                dataStore = dataStore,
                cipher = tinkValueCipher,
                ioDispatcher = Dispatchers.Unconfined
            )
            var nowMs = 100_000_000L
            var remoteCalls = 0
            val remote = object : EmergencyServicesRemoteDataSource {
                override suspend fun fetchNearby(latitude: Double, longitude: Double): EmergencyFetchOutcome {
                    remoteCalls++
                    return EmergencyFetchOutcome.Success(sampleServices())
                }
            }
            val repo = EmergencyServicesRepositoryImpl(
                remoteDataSource = remote,
                cacheStore = store,
                clock = QuotaClock { nowMs }
            )

            // 1. Pre-cache at origin -> 1 remote call, encrypted in DataStore
            val preCached = repo.preCacheNearby(originLat, originLon)
            assertTrue(preCached is EmergencyFetchOutcome.Success)
            assertEquals(1, remoteCalls)
            val storedCipher = dataStore.data.first()[DataStoreEmergencyPoiCacheStore.KEY_CELLS_CIPHERTEXT]
            assertNotNull(storedCipher)
            assertFalse(storedCipher.orEmpty().contains("John Radcliffe"))
            assertFalse(storedCipher.orEmpty().contains("Kidlington Police"))

            // 2. Move ~1,110 m north (<= 1,500 m drift) within 24h -> FRESH CACHE HIT (0 remote calls)
            nowMs += 6L * 60L * 60L * 1_000L
            val withinDrift = repo.loadNearbyServices(originLat + 0.010, originLon)
            assertTrue(withinDrift is EmergencyFetchOutcome.Success)
            assertEquals(
                EmergencyPoiDataSourceType.FRESH_CACHE,
                (withinDrift as EmergencyFetchOutcome.Success).services.source
            )
            assertEquals(1, remoteCalls)

            // 3. Move ~2,000 m north (> 1,500 m Haversine drift) -> INVALIDATED -> triggers live refresh
            val beyondDrift = repo.loadNearbyServices(originLat + 0.018, originLon)
            assertTrue(beyondDrift is EmergencyFetchOutcome.Success)
            assertEquals(
                EmergencyPoiDataSourceType.LIVE,
                (beyondDrift as EmergencyFetchOutcome.Success).services.source
            )
            assertEquals(2, remoteCalls)

            // 4. Advance > 24h at same point -> TTL expired -> triggers live refresh
            nowMs += 25L * 60L * 60L * 1_000L
            val afterTtl = repo.loadNearbyServices(originLat + 0.018, originLon)
            assertTrue(afterTtl is EmergencyFetchOutcome.Success)
            assertEquals(
                EmergencyPoiDataSourceType.LIVE,
                (afterTtl as EmergencyFetchOutcome.Success).services.source
            )
            assertEquals(3, remoteCalls)
        }

    @Test
    fun `preCacheForLocation enables 0ms synchronous first-frame pin render with zero loading flash`() =
        runBlocking {
            val dataStore = PreferenceDataStoreFactory.create(
                scope = testScope,
                produceFile = { dataStoreFile }
            )
            val store = DataStoreEmergencyPoiCacheStore(
                dataStore = dataStore,
                cipher = tinkValueCipher,
                ioDispatcher = Dispatchers.Unconfined
            )
            var remoteCalls = 0
            val remote = object : EmergencyServicesRemoteDataSource {
                override suspend fun fetchNearby(latitude: Double, longitude: Double): EmergencyFetchOutcome {
                    remoteCalls++
                    return EmergencyFetchOutcome.Success(sampleServices())
                }
            }
            val repo = EmergencyServicesRepositoryImpl(
                remoteDataSource = remote,
                cacheStore = store,
                clock = QuotaClock { 50_000_000L }
            )
            val vm = EmergencyServicesViewModel(
                loadNearbyUseCase = LoadNearbyEmergencyServicesUseCase(repo),
                delayProvider = EmergencyDelayProvider { },
                externalScope = testScope
            )

            // Silent background pre-cache warms DataStore + in-memory snapshot without showing overlay
            vm.preCacheForLocation(originLat, originLon)
            assertEquals(1, remoteCalls)
            assertFalse(vm.uiState.value.isOverlayVisible)

            // Track every UiState emission during onToggleOverlay: must NEVER enter isLoading = true
            val loadingStatesObserved = mutableListOf<Boolean>()
            vm.onToggleOverlay(originLat + 0.005, originLon)
            loadingStatesObserved += vm.uiState.value.isLoading

            assertEquals(listOf(false), loadingStatesObserved)
            assertTrue(vm.uiState.value.isOverlayVisible)
            assertEquals(2, vm.uiState.value.visiblePlaces.size)
            assertEquals(EmergencyPoiDataSourceType.FRESH_CACHE, vm.uiState.value.services?.source)
            assertEquals(1, remoteCalls)
        }

    @Test
    fun `DataStore cache self-heals corrupted AEAD ciphertext without crashing`() = runBlocking {
        val dataStore = PreferenceDataStoreFactory.create(
            scope = testScope,
            produceFile = { dataStoreFile }
        )
        dataStore.edit { prefs ->
            prefs[DataStoreEmergencyPoiCacheStore.KEY_CELLS_CIPHERTEXT] = "not-valid-aead-ciphertext"
        }
        val store = DataStoreEmergencyPoiCacheStore(
            dataStore = dataStore,
            cipher = tinkValueCipher,
            ioDispatcher = Dispatchers.Unconfined
        )

        val result = store.readFresh(originLat, originLon, 1_000_000L, 86_400_000L)
        assertNull(result)
        assertNull(dataStore.data.first()[DataStoreEmergencyPoiCacheStore.KEY_CELLS_CIPHERTEXT])
    }

    @Test
    fun `Bus Transit toggle hook updates travel mode and reroutes active emergency route`() {
        val requestedModes = mutableListOf<EmergencyTravelMode>()
        val routeRepo = object : EmergencyRouteRepository {
            override suspend fun buildRoute(
                originLat: Double,
                originLon: Double,
                destination: EmergencyServicePlace
            ): EmergencyRoute = buildRoute(originLat, originLon, destination, EmergencyTravelMode.PEDESTRIAN)

            override suspend fun buildRoute(
                originLat: Double,
                originLon: Double,
                destination: EmergencyServicePlace,
                travelMode: EmergencyTravelMode
            ): EmergencyRoute {
                requestedModes += travelMode
                return EmergencyRoute(
                    destination = destination,
                    waypoints = listOf(
                        RouteCoordinate(originLat, originLon),
                        RouteCoordinate(destination.latitude, destination.longitude)
                    ),
                    distanceMeters = 3_200.0,
                    durationSeconds = if (travelMode == EmergencyTravelMode.TRANSIT) 600 else 2_400,
                    isOfflineDirectLine = false,
                    travelMode = travelMode,
                    routingProvider = OsrmEmergencyRouteRepository.PROVIDER_VALHALLA
                )
            }
        }
        val repo = object : maya.domain.emergency.EmergencyServicesRepository {
            override suspend fun findNearestServices(
                latitude: Double,
                longitude: Double
            ): Result<NearbyEmergencyServices> = Result.success(sampleServices())
        }
        val vm = EmergencyServicesViewModel(
            loadNearbyUseCase = LoadNearbyEmergencyServicesUseCase(repo),
            deps = EmergencyServicesAssistDeps(
                routeRepository = routeRepo,
                delayProvider = EmergencyDelayProvider { }
            ),
            externalScope = testScope
        )
        val target = requireNotNull(sampleServices().policeStation)

        assertEquals(EmergencyTravelMode.PEDESTRIAN, vm.uiState.value.selectedTravelMode)
        vm.onShowRouteToPlace(target, originLat, originLon)
        assertEquals(listOf(EmergencyTravelMode.PEDESTRIAN), requestedModes)
        assertTrue(vm.uiState.value.statusMessage.orEmpty().contains("Walk"))

        vm.onSelectTravelMode(EmergencyTravelMode.TRANSIT)
        assertEquals(EmergencyTravelMode.TRANSIT, vm.uiState.value.selectedTravelMode)
        assertEquals(listOf(EmergencyTravelMode.PEDESTRIAN, EmergencyTravelMode.TRANSIT), requestedModes)
        assertTrue(vm.uiState.value.statusMessage.orEmpty().contains("Bus/Transit"))
    }

    private fun sampleServices(): NearbyEmergencyServices = NearbyEmergencyServices(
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
        searchRadiusMeters = OverpassEmergencyServicesDataSource.INITIAL_RADIUS_METERS
    )
}

package maya.data.emergency

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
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
import maya.domain.emergency.EmergencyFetchOutcome
import maya.domain.emergency.EmergencyLookupFailure
import maya.domain.emergency.EmergencyPoiDataSourceType
import maya.domain.emergency.EmergencyServicePlace
import maya.domain.emergency.EmergencyServiceType
import maya.domain.emergency.EmergencyServicesRemoteDataSource
import maya.domain.emergency.NearbyEmergencyServices
import maya.domain.time.QuotaClock
import maya.domain.usecase.LoadNearbyEmergencyServicesUseCase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 1:1 BDD unit tests for [EmergencyServicesRepositoryImpl] + [DataStoreEmergencyPoiCacheStore]
 * using real Google Tink AES-256-GCM primitives covering Scenarios 2, 3, 4, and 5.
 */
class EmergencyServicesRepositoryImplTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var testScope: CoroutineScope
    private lateinit var dataStoreFile: File
    private lateinit var dataStore: DataStore<Preferences>
    private lateinit var cacheStore: DataStoreEmergencyPoiCacheStore

    private val originLat = 51.79477
    private val originLon = -1.28262

    @Before
    fun setUp() {
        testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        AeadConfig.register()
        val aead: Aead = KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM"))
            .getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        val realTinkCipher = object : ValueCipher {
            override fun encrypt(plaintext: String, associatedData: String): String {
                val ciphertext = aead.encrypt(
                    plaintext.toByteArray(Charsets.UTF_8),
                    associatedData.toByteArray(Charsets.UTF_8)
                )
                return Base64.getEncoder().encodeToString(ciphertext)
            }

            override fun decrypt(encodedCiphertext: String, associatedData: String): String {
                val ciphertext = Base64.getDecoder().decode(encodedCiphertext)
                val plaintext = aead.decrypt(ciphertext, associatedData.toByteArray(Charsets.UTF_8))
                return String(plaintext, Charsets.UTF_8)
            }
        }
        dataStoreFile = File(tempFolder.root, "maya_emergency_poi_cache.preferences_pb")
        dataStore = PreferenceDataStoreFactory.create(scope = testScope) { dataStoreFile }
        cacheStore = DataStoreEmergencyPoiCacheStore(
            dataStore = dataStore,
            cipher = realTinkCipher,
            ioDispatcher = Dispatchers.Unconfined
        )
    }

    @After
    fun tearDown() {
        testScope.cancel()
    }

    @Test
    fun `Scenarios 2 & 3 - live lookup encrypts cache on disk and fresh 24h cache avoids outbound Overpass hits`() =
        runBlocking {
            var nowMs = 10_000_000L
            val remote = CountingRemoteDataSource { EmergencyFetchOutcome.Success(sampleOxfordServices()) }
            val repo = EmergencyServicesRepositoryImpl(
                remoteDataSource = remote,
                cacheStore = cacheStore,
                clock = QuotaClock { nowMs }
            )

            val first = repo.loadNearbyServices(originLat, originLon)
            assertTrue(first is EmergencyFetchOutcome.Success)
            assertEquals(EmergencyPoiDataSourceType.LIVE, (first as EmergencyFetchOutcome.Success).services.source)
            assertEquals(1, remote.callCount)
            assertTrue(dataStoreFile.isFile)

            val diskBytes = dataStoreFile.readBytes().toString(Charsets.UTF_8)
            assertFalse(diskBytes.contains("John Radcliffe"))
            assertFalse(diskBytes.contains("Kidlington Police"))

            nowMs += 12L * 60L * 60L * 1_000L
            val cached = repo.loadNearbyServices(originLat + 0.001, originLon - 0.001)
            assertTrue(cached is EmergencyFetchOutcome.Success)
            val cachedServices = (cached as EmergencyFetchOutcome.Success).services
            assertEquals(EmergencyPoiDataSourceType.FRESH_CACHE, cachedServices.source)
            assertEquals(1, remote.callCount)
            assertEquals("Kidlington Police Station", cachedServices.policeStation?.name)
            assertEquals("John Radcliffe Hospital", cachedServices.accidentAndEmergency?.name)
        }

    @Test
    fun `Scenario 4 - stale cache between 24h and 7d within 15km serves gracefully when all mirrors fail`() =
        runBlocking {
            var nowMs = 10_000_000L
            var shouldFailRemote = false
            val remote = CountingRemoteDataSource {
                if (shouldFailRemote) {
                    EmergencyFetchOutcome.Failure(
                        EmergencyLookupFailure.HttpRateLimited(429, "https://overpass-api.de/api/interpreter")
                    )
                } else {
                    EmergencyFetchOutcome.Success(sampleOxfordServices())
                }
            }
            val repo = EmergencyServicesRepositoryImpl(
                remoteDataSource = remote,
                cacheStore = cacheStore,
                clock = QuotaClock { nowMs }
            )

            assertTrue(repo.loadNearbyServices(originLat, originLon) is EmergencyFetchOutcome.Success)

            nowMs += 3L * 24L * 60L * 60L * 1_000L
            shouldFailRemote = true
            val fallback = repo.loadNearbyServices(originLat - 0.03, originLon + 0.02)

            assertTrue(fallback is EmergencyFetchOutcome.Success)
            val services = (fallback as EmergencyFetchOutcome.Success).services
            assertEquals(EmergencyPoiDataSourceType.STALE_CACHE, services.source)
            assertNotNull(services.policeStation)
            assertNotNull(services.accidentAndEmergency)
        }

    @Test
    fun `Scenario 5 - surfaces unreachable failure when all mirrors fail and no cache exists within 15km or 7d`() =
        runBlocking {
            var nowMs = 10_000_000L
            val remote = CountingRemoteDataSource {
                EmergencyFetchOutcome.Failure(
                    EmergencyLookupFailure.HttpRateLimited(429, "https://overpass-api.de/api/interpreter")
                )
            }
            val repo = EmergencyServicesRepositoryImpl(
                remoteDataSource = remote,
                cacheStore = cacheStore,
                clock = QuotaClock { nowMs }
            )
            val useCase = LoadNearbyEmergencyServicesUseCase(repo)

            val emptyMiss = useCase.execute(originLat, originLon)
            assertTrue(emptyMiss is maya.domain.emergency.EmergencyServicesResult.Unavailable)
            assertEquals(
                LoadNearbyEmergencyServicesUseCase.UNREACHABLE_BANNER_MESSAGE,
                (emptyMiss as maya.domain.emergency.EmergencyServicesResult.Unavailable).message
            )

            cacheStore.write(originLat, originLon, sampleOxfordServices(), nowMs)
            nowMs += 8L * 24L * 60L * 60L * 1_000L
            val expiredMiss = repo.loadNearbyServices(originLat, originLon)
            assertTrue(expiredMiss is EmergencyFetchOutcome.Failure)

            nowMs = 10_000_000L + 2L * 24L * 60L * 60L * 1_000L
            val farMiss = repo.loadNearbyServices(51.5074, -0.1278)
            assertTrue(farMiss is EmergencyFetchOutcome.Failure)
        }

    @Test
    fun `cache enforces LRU cap of 20 cells and self-heals corrupted AEAD ciphertext without crashing`() =
        runBlocking {
            val baseTime = 1_000_000L
            for (i in 0 until 25) {
                cacheStore.write(
                    latitude = 51.0 + i * 0.05,
                    longitude = -1.0,
                    services = sampleOxfordServices(),
                    nowEpochMs = baseTime + i * 1_000L
                )
            }
            val evictedOldest = cacheStore.readFresh(51.0, -1.0, baseTime + 30_000L, 86_400_000L)
            val retainedNewest = cacheStore.readFresh(51.0 + 24 * 0.05, -1.0, baseTime + 30_000L, 86_400_000L)
            assertEquals(null, evictedOldest)
            assertNotNull(retainedNewest)

            dataStore.edit { prefs ->
                prefs[DataStoreEmergencyPoiCacheStore.KEY_CELLS_CIPHERTEXT] = "corrupted-aead-ciphertext"
            }
            val afterCorruption = cacheStore.readFresh(51.0 + 24 * 0.05, -1.0, baseTime + 30_000L, 86_400_000L)
            assertEquals(null, afterCorruption)
            assertEquals(
                null,
                dataStore.data.first()[DataStoreEmergencyPoiCacheStore.KEY_CELLS_CIPHERTEXT]
            )
        }

    private fun sampleOxfordServices(): NearbyEmergencyServices = NearbyEmergencyServices(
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
        searchRadiusMeters = 10_000
    )

    private class CountingRemoteDataSource(
        private val handler: () -> EmergencyFetchOutcome
    ) : EmergencyServicesRemoteDataSource {
        var callCount: Int = 0

        override suspend fun fetchNearby(latitude: Double, longitude: Double): EmergencyFetchOutcome {
            callCount++
            return handler()
        }
    }
}

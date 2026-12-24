package maya.data.emergency

import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import maya.domain.emergency.EmergencyFetchOutcome
import maya.domain.emergency.EmergencyLookupFailure
import maya.domain.emergency.EmergencyPoiDataSourceType
import maya.domain.emergency.EmergencyServicePlace
import maya.domain.emergency.EmergencyServiceType
import maya.domain.emergency.EmergencyServicesRemoteDataSource
import maya.domain.emergency.NearbyEmergencyServices
import maya.domain.time.QuotaClock
import maya.domain.usecase.LoadNearbyEmergencyServicesUseCase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 1:1 BDD unit tests for [EmergencyServicesRepositoryImpl] + [EncryptedEmergencyPoiCacheStore]
 * using real Google Tink AES-256-GCM primitives covering Scenarios 2, 3, 4, and 5.
 */
class EmergencyServicesRepositoryImplTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var cacheFile: File
    private lateinit var realTinkCipher: EmergencyPoiAeadCipher
    private lateinit var cacheStore: EncryptedEmergencyPoiCacheStore

    private val originLat = 51.79477
    private val originLon = -1.28262

    @Before
    fun setUp() {
        AeadConfig.register()
        val aead: Aead = KeysetHandle.generateNew(KeyTemplates.get("AES256_GCM"))
            .getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        realTinkCipher = object : EmergencyPoiAeadCipher {
            override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray =
                aead.encrypt(plaintext, associatedData)

            override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray =
                aead.decrypt(ciphertext, associatedData)
        }
        cacheFile = File(tempFolder.root, "encrypted_emergency_cache/poi_cache.enc")
        cacheStore = EncryptedEmergencyPoiCacheStore(
            cacheFile = cacheFile,
            aeadCipher = realTinkCipher,
            ioDispatcher = Dispatchers.Unconfined
        )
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

            // First call hits remote and persists encrypted spatial cell
            val first = repo.loadNearbyServices(originLat, originLon)
            assertTrue(first is EmergencyFetchOutcome.Success)
            assertEquals(EmergencyPoiDataSourceType.LIVE, (first as EmergencyFetchOutcome.Success).services.source)
            assertEquals(1, remote.callCount)
            assertTrue(cacheFile.isFile)

            // Verify on-disk cache is real Tink ciphertext (zero plaintext leakage)
            val diskBytes = cacheFile.readBytes().toString(Charsets.UTF_8)
            assertFalse(diskBytes.contains("John Radcliffe"))
            assertFalse(diskBytes.contains("Kidlington Police"))

            // 12 hours later (< 24h fresh TTL) in the same ~1 km cell -> zero network calls!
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

            // Seed cache on Day 0
            assertTrue(repo.loadNearbyServices(originLat, originLon) is EmergencyFetchOutcome.Success)

            // Advance 3 days (between 24h and 7d) and move ~4 km away (within 15 km radius) while mirrors fail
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

            // Cold empty cache -> unreachable banner
            val emptyMiss = useCase.execute(originLat, originLon)
            assertTrue(emptyMiss is maya.domain.emergency.EmergencyServicesResult.Unavailable)
            assertEquals(
                LoadNearbyEmergencyServicesUseCase.UNREACHABLE_BANNER_MESSAGE,
                (emptyMiss as maya.domain.emergency.EmergencyServicesResult.Unavailable).message
            )

            // Seed cache, then jump > 7 days -> expired stale cache is NOT served
            cacheStore.write(originLat, originLon, sampleOxfordServices(), nowMs)
            nowMs += 8L * 24L * 60L * 60L * 1_000L
            val expiredMiss = repo.loadNearbyServices(originLat, originLon)
            assertTrue(expiredMiss is EmergencyFetchOutcome.Failure)

            // Reset time within 2 days, but move > 50 km away (London) -> outside 15 km radius
            nowMs = 10_000_000L + 2L * 24L * 60L * 60L * 1_000L
            val farMiss = repo.loadNearbyServices(51.5074, -0.1278)
            assertTrue(farMiss is EmergencyFetchOutcome.Failure)
        }

    @Test
    fun `cache enforces LRU cap of 20 cells and self-heals corrupted AEAD ciphertext without crashing`() =
        runBlocking {
            val baseTime = 1_000_000L
            // Write 25 distinct spatial cells -> oldest 5 evicted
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

            // Corrupt the ciphertext file on disk -> self-heals cleanly to cache miss
            cacheFile.writeBytes("corrupted-aead-ciphertext".toByteArray())
            val afterCorruption = cacheStore.readFresh(51.0 + 24 * 0.05, -1.0, baseTime + 30_000L, 86_400_000L)
            assertEquals(null, afterCorruption)
            assertFalse(cacheFile.exists())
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

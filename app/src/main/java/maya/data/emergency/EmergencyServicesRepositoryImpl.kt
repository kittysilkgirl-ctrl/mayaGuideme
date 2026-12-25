package maya.data.emergency

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import maya.domain.emergency.CachedEmergencyCell
import maya.domain.emergency.EmergencyFetchOutcome
import maya.domain.emergency.EmergencyLookupFailure
import maya.domain.emergency.EmergencyPoiCacheStore
import maya.domain.emergency.EmergencyPoiDataSourceType
import maya.domain.emergency.EmergencyServicePlace
import maya.domain.emergency.EmergencyServicesRemoteDataSource
import maya.domain.emergency.EmergencyServicesRepository
import maya.domain.emergency.NearbyEmergencyServices
import maya.domain.emergency.SpatialCellKey
import maya.domain.spatial.GeodesicBoundingBoxCalculator
import maya.domain.time.QuotaClock
import maya.domain.usecase.LoadNearbyEmergencyServicesUseCase

/**
 * Cache-first, mirror-resilient [EmergencyServicesRepository] (`DEC-013`, `DEC-015`):
 * 1. Maintains an in-memory hot snapshot enabling `0 ms` synchronous first-frame pin rendering
 *    when the cached anchor is within `1,500 m` Haversine drift and `< 24 h` TTL.
 * 2. Serves fresh (`< 24 h`, `<= 1,500 m` drift) DataStore + Tink AES-256 encrypted spatial cache
 *    with zero network hits.
 * 3. Deduplicates concurrent in-flight Overpass lookups for the same spatial cell.
 * 4. Falls back gracefully to stale (`24 h..7 d`, `<= 15 km`) cached cells before surfacing errors.
 */
/**
 * Cache TTL and Haversine drift invalidation policy for [EmergencyServicesRepositoryImpl].
 */
data class EmergencyCachePolicy(
    val freshTtlMs: Long = EmergencyServicesRepositoryImpl.FRESH_CACHE_TTL_MS,
    val staleTtlMs: Long = EmergencyServicesRepositoryImpl.STALE_CACHE_TTL_MS,
    val staleMaxDistanceMeters: Double = EmergencyServicesRepositoryImpl.STALE_MAX_DISTANCE_METERS,
    val freshDriftInvalidationMeters: Double = EmergencyServicesRepositoryImpl.FRESH_DRIFT_INVALIDATION_METERS
)

class EmergencyServicesRepositoryImpl(
    private val remoteDataSource: EmergencyServicesRemoteDataSource,
    private val cacheStore: EmergencyPoiCacheStore,
    private val clock: QuotaClock = QuotaClock { System.currentTimeMillis() },
    private val cachePolicy: EmergencyCachePolicy = EmergencyCachePolicy()
) : EmergencyServicesRepository {

    @Volatile
    private var hotCachedCell: CachedEmergencyCell? = null

    private val inflightMutex = Mutex()
    private val inflightRequests = mutableMapOf<String, CompletableDeferred<EmergencyFetchOutcome>>()

    override fun peekFreshInMemory(
        latitude: Double,
        longitude: Double
    ): NearbyEmergencyServices? {
        val snapshot = hotCachedCell
        val ageMs = snapshot?.let { clock.nowEpochMs() - it.savedAtEpochMs } ?: -1L
        val isFresh = snapshot != null &&
            ageMs >= 0L &&
            ageMs < cachePolicy.freshTtlMs &&
            snapshot.services.hasAnyPlace() &&
            GeodesicBoundingBoxCalculator.geodesicDistanceMeters(
                lat1 = latitude,
                lon1 = longitude,
                lat2 = snapshot.anchorLatitude,
                lon2 = snapshot.anchorLongitude
            ) <= cachePolicy.freshDriftInvalidationMeters
        return if (isFresh) {
            val valid = requireNotNull(snapshot)
            valid.services.copy(
                policeStation = valid.services.policeStation?.withDistanceFrom(latitude, longitude),
                accidentAndEmergency = valid.services.accidentAndEmergency?.withDistanceFrom(
                    latitude,
                    longitude
                ),
                source = EmergencyPoiDataSourceType.FRESH_CACHE,
                cachedAtEpochMs = valid.savedAtEpochMs
            )
        } else {
            null
        }
    }

    override suspend fun findNearestServices(
        latitude: Double,
        longitude: Double
    ): Result<NearbyEmergencyServices> = when (val outcome = loadNearbyServices(latitude, longitude)) {
        is EmergencyFetchOutcome.Success -> Result.success(outcome.services)
        is EmergencyFetchOutcome.Failure -> Result.failure(
            IOException(LoadNearbyEmergencyServicesUseCase.UNREACHABLE_BANNER_MESSAGE)
        )
    }

    override suspend fun preCacheNearby(
        latitude: Double,
        longitude: Double
    ): EmergencyFetchOutcome = loadNearbyServices(
        latitude = latitude,
        longitude = longitude,
        forceRefresh = false
    )

    override suspend fun loadNearbyServices(
        latitude: Double,
        longitude: Double,
        forceRefresh: Boolean
    ): EmergencyFetchOutcome {
        val now = clock.nowEpochMs()
        if (!forceRefresh) {
            val freshCell = cacheStore.readFresh(
                latitude = latitude,
                longitude = longitude,
                nowEpochMs = now,
                freshTtlMs = cachePolicy.freshTtlMs,
                maxDriftMeters = cachePolicy.freshDriftInvalidationMeters
            )
            if (freshCell != null) {
                hotCachedCell = freshCell
                return EmergencyFetchOutcome.Success(
                    freshCell.services.copy(
                        source = EmergencyPoiDataSourceType.FRESH_CACHE,
                        cachedAtEpochMs = freshCell.savedAtEpochMs
                    )
                )
            }
        }

        val dedupeKey = "${SpatialCellKey.fromCoordinates(latitude, longitude).encoded}:$forceRefresh"
        var isOwner = false
        val deferred = inflightMutex.withLock {
            val existing = inflightRequests[dedupeKey]
            if (existing != null) {
                existing
            } else {
                isOwner = true
                CompletableDeferred<EmergencyFetchOutcome>().also { inflightRequests[dedupeKey] = it }
            }
        }
        return if (!isOwner) {
            deferred.await()
        } else {
            executeDeduplicatedFetch(dedupeKey, deferred, latitude, longitude)
        }
    }

    private suspend fun executeDeduplicatedFetch(
        dedupeKey: String,
        deferred: CompletableDeferred<EmergencyFetchOutcome>,
        latitude: Double,
        longitude: Double
    ): EmergencyFetchOutcome {
        var completed = false
        try {
            val outcome = fetchRemoteOrFallback(latitude, longitude)
            deferred.complete(outcome)
            completed = true
            return outcome
        } finally {
            if (!completed) {
                deferred.cancel()
            }
            inflightMutex.withLock {
                if (inflightRequests[dedupeKey] === deferred) {
                    inflightRequests.remove(dedupeKey)
                }
            }
        }
    }

    private suspend fun fetchRemoteOrFallback(
        latitude: Double,
        longitude: Double
    ): EmergencyFetchOutcome {
        val now = clock.nowEpochMs()
        return when (val liveOutcome = remoteDataSource.fetchNearby(latitude, longitude)) {
            is EmergencyFetchOutcome.Success -> {
                if (liveOutcome.services.hasAnyPlace()) {
                    cacheStore.write(latitude, longitude, liveOutcome.services, now)
                    hotCachedCell = CachedEmergencyCell(
                        cellKey = SpatialCellKey.fromCoordinates(latitude, longitude).encoded,
                        anchorLatitude = latitude,
                        anchorLongitude = longitude,
                        savedAtEpochMs = now,
                        lastAccessedEpochMs = now,
                        services = liveOutcome.services.copy(cachedAtEpochMs = now)
                    )
                }
                EmergencyFetchOutcome.Success(
                    liveOutcome.services.copy(
                        source = EmergencyPoiDataSourceType.LIVE,
                        cachedAtEpochMs = now
                    )
                )
            }
            is EmergencyFetchOutcome.Failure -> fallbackToStaleOrFailure(
                latitude = latitude,
                longitude = longitude,
                nowEpochMs = now,
                failure = liveOutcome.failure
            )
        }
    }

    private suspend fun fallbackToStaleOrFailure(
        latitude: Double,
        longitude: Double,
        nowEpochMs: Long,
        failure: EmergencyLookupFailure
    ): EmergencyFetchOutcome {
        val staleCell = cacheStore.readStaleWithinRadius(
            latitude = latitude,
            longitude = longitude,
            nowEpochMs = nowEpochMs,
            maxStaleAgeMs = cachePolicy.staleTtlMs,
            maxDistanceMeters = cachePolicy.staleMaxDistanceMeters
        )
        return if (staleCell != null) {
            EmergencyFetchOutcome.Success(
                staleCell.services.copy(
                    source = EmergencyPoiDataSourceType.STALE_CACHE,
                    cachedAtEpochMs = staleCell.savedAtEpochMs
                )
            )
        } else {
            EmergencyFetchOutcome.Failure(failure)
        }
    }

    private fun EmergencyServicePlace.withDistanceFrom(
        originLat: Double,
        originLon: Double
    ): EmergencyServicePlace = copy(
        distanceMeters = GeodesicBoundingBoxCalculator.geodesicDistanceMeters(
            lat1 = originLat,
            lon1 = originLon,
            lat2 = latitude,
            lon2 = longitude
        )
    )

    companion object {
        const val FRESH_CACHE_TTL_MS = 24L * 60L * 60L * 1_000L
        const val STALE_CACHE_TTL_MS = 7L * 24L * 60L * 60L * 1_000L
        const val STALE_MAX_DISTANCE_METERS = 15_000.0
        const val FRESH_DRIFT_INVALIDATION_METERS = EmergencyPoiCacheStore.DEFAULT_DRIFT_INVALIDATION_METERS
    }
}

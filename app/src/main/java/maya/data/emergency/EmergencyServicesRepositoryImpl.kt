package maya.data.emergency

import java.io.IOException
import maya.domain.emergency.EmergencyFetchOutcome
import maya.domain.emergency.EmergencyLookupFailure
import maya.domain.emergency.EmergencyPoiCacheStore
import maya.domain.emergency.EmergencyPoiDataSourceType
import maya.domain.emergency.EmergencyServicesRemoteDataSource
import maya.domain.emergency.EmergencyServicesRepository
import maya.domain.emergency.NearbyEmergencyServices
import maya.domain.time.QuotaClock
import maya.domain.usecase.LoadNearbyEmergencyServicesUseCase

/**
 * Cache-first, mirror-resilient [EmergencyServicesRepository] (`DEC-013` / Spec `DEC-007`):
 * 1. Serves fresh (`< 24 h`) local encrypted spatial cell cache immediately with zero network hits.
 * 2. On cache miss (or explicit `forceRefresh`), queries [remoteDataSource] with ordered Overpass
 *    mirror failover and persists valid results to [cacheStore].
 * 3. When all mirrors fail, falls back gracefully to a stale (`24 h..7 d`) cached cell within
 *    `15 km` tagged as [EmergencyPoiDataSourceType.STALE_CACHE] before ever surfacing an error.
 */
class EmergencyServicesRepositoryImpl(
    private val remoteDataSource: EmergencyServicesRemoteDataSource,
    private val cacheStore: EmergencyPoiCacheStore,
    private val clock: QuotaClock = QuotaClock { System.currentTimeMillis() },
    private val freshTtlMs: Long = FRESH_CACHE_TTL_MS,
    private val staleTtlMs: Long = STALE_CACHE_TTL_MS,
    private val staleMaxDistanceMeters: Double = STALE_MAX_DISTANCE_METERS
) : EmergencyServicesRepository {

    override suspend fun findNearestServices(
        latitude: Double,
        longitude: Double
    ): Result<NearbyEmergencyServices> = when (val outcome = loadNearbyServices(latitude, longitude)) {
        is EmergencyFetchOutcome.Success -> Result.success(outcome.services)
        is EmergencyFetchOutcome.Failure -> Result.failure(
            IOException(LoadNearbyEmergencyServicesUseCase.UNREACHABLE_BANNER_MESSAGE)
        )
    }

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
                freshTtlMs = freshTtlMs
            )
            if (freshCell != null) {
                return EmergencyFetchOutcome.Success(
                    freshCell.services.copy(
                        source = EmergencyPoiDataSourceType.FRESH_CACHE,
                        cachedAtEpochMs = freshCell.savedAtEpochMs
                    )
                )
            }
        }

        val liveOutcome = remoteDataSource.fetchNearby(latitude, longitude)

        return when (liveOutcome) {
            is EmergencyFetchOutcome.Success -> {
                if (liveOutcome.services.hasAnyPlace()) {
                    cacheStore.write(latitude, longitude, liveOutcome.services, now)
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
            maxStaleAgeMs = staleTtlMs,
            maxDistanceMeters = staleMaxDistanceMeters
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

    companion object {
        const val FRESH_CACHE_TTL_MS = 24L * 60L * 60L * 1_000L
        const val STALE_CACHE_TTL_MS = 7L * 24L * 60L * 60L * 1_000L
        const val STALE_MAX_DISTANCE_METERS = 15_000.0
    }
}

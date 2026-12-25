package maya.data.logging

import maya.data.logging.OperationalLogSanitizer.sanitize
import maya.domain.emergency.CachedEmergencyCell
import maya.domain.emergency.EmergencyFetchOutcome
import maya.domain.emergency.EmergencyPoiCacheStore
import maya.domain.emergency.EmergencyServicesRemoteDataSource
import maya.domain.emergency.EmergencyServicesRepository
import maya.domain.emergency.NearbyEmergencyServices

/**
 * Kotlin `by`-delegation logging decorator for [EmergencyServicesRepository].
 */
class LoggingEmergencyServicesRepository(
    private val delegate: EmergencyServicesRepository,
    private val log: OperationalLogSink = DefaultLogcatSink
) : EmergencyServicesRepository by delegate {

    override suspend fun findNearestServices(
        latitude: Double,
        longitude: Double
    ): Result<NearbyEmergencyServices> {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "EmergencyServicesRepository.findNearestServices(latitude=$latitude, longitude=$longitude)"
        )
        return delegate.findNearestServices(latitude, longitude)
    }

    override fun peekFreshInMemory(
        latitude: Double,
        longitude: Double
    ): NearbyEmergencyServices? {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "EmergencyServicesRepository.peekFreshInMemory(latitude=$latitude, longitude=$longitude)"
        )
        return delegate.peekFreshInMemory(latitude, longitude)
    }

    override suspend fun preCacheNearby(
        latitude: Double,
        longitude: Double
    ): EmergencyFetchOutcome {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "EmergencyServicesRepository.preCacheNearby(latitude=$latitude, longitude=$longitude)"
        )
        return delegate.preCacheNearby(latitude, longitude)
    }

    override suspend fun loadNearbyServices(
        latitude: Double,
        longitude: Double,
        forceRefresh: Boolean
    ): EmergencyFetchOutcome {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "EmergencyServicesRepository.loadNearbyServices(" +
                "latitude=$latitude, longitude=$longitude, forceRefresh=$forceRefresh)"
        )
        return delegate.loadNearbyServices(latitude, longitude, forceRefresh)
    }
}

/**
 * Kotlin `by`-delegation logging decorator for [EmergencyServicesRemoteDataSource]
 * (`OverpassEmergencyServicesDataSource`).
 */
class LoggingEmergencyServicesRemoteDataSource(
    private val delegate: EmergencyServicesRemoteDataSource,
    private val log: OperationalLogSink = DefaultLogcatSink
) : EmergencyServicesRemoteDataSource by delegate {

    override suspend fun fetchNearby(
        latitude: Double,
        longitude: Double
    ): EmergencyFetchOutcome {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "OverpassEmergencyServicesDataSource.fetchNearby(latitude=$latitude, longitude=$longitude)"
        )
        return delegate.fetchNearby(latitude, longitude)
    }
}

/**
 * Kotlin `by`-delegation logging decorator for [EmergencyPoiCacheStore]
 * (`DataStoreEmergencyPoiCacheStore`).
 */
class LoggingEmergencyPoiCacheStore(
    private val delegate: EmergencyPoiCacheStore,
    private val log: OperationalLogSink = DefaultLogcatSink
) : EmergencyPoiCacheStore by delegate {

    override suspend fun readFresh(
        latitude: Double,
        longitude: Double,
        nowEpochMs: Long,
        freshTtlMs: Long,
        maxDriftMeters: Double
    ): CachedEmergencyCell? {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "EmergencyPoiCacheStore.readFresh(latitude=$latitude, longitude=$longitude, " +
                "nowEpochMs=$nowEpochMs, freshTtlMs=$freshTtlMs, maxDriftMeters=$maxDriftMeters)"
        )
        return delegate.readFresh(latitude, longitude, nowEpochMs, freshTtlMs, maxDriftMeters)
    }

    override suspend fun readStaleWithinRadius(
        latitude: Double,
        longitude: Double,
        nowEpochMs: Long,
        maxStaleAgeMs: Long,
        maxDistanceMeters: Double
    ): CachedEmergencyCell? {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "EmergencyPoiCacheStore.readStaleWithinRadius(latitude=$latitude, longitude=$longitude, " +
                "nowEpochMs=$nowEpochMs, maxStaleAgeMs=$maxStaleAgeMs, maxDistanceMeters=$maxDistanceMeters)"
        )
        return delegate.readStaleWithinRadius(
            latitude,
            longitude,
            nowEpochMs,
            maxStaleAgeMs,
            maxDistanceMeters
        )
    }

    override suspend fun write(
        latitude: Double,
        longitude: Double,
        services: NearbyEmergencyServices,
        nowEpochMs: Long
    ) {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "EmergencyPoiCacheStore.write(latitude=$latitude, longitude=$longitude, " +
                "services=${sanitize(services)}, nowEpochMs=$nowEpochMs)"
        )
        delegate.write(latitude, longitude, services, nowEpochMs)
    }
}

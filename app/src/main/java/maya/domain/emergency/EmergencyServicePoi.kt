package maya.domain.emergency

import kotlin.math.roundToInt
import kotlinx.coroutines.flow.Flow

/**
 * Provenance of a [NearbyEmergencyServices] snapshot rendered on the map overlay.
 */
enum class EmergencyPoiDataSourceType {
    LIVE,
    FRESH_CACHE,
    STALE_CACHE
}

/**
 * Typed internal failure taxonomy separating network outages, rate limiting, server errors,
 * and JSON parse failures so tests never confuse a parser bug with a network outage.
 */
sealed interface EmergencyLookupFailure {
    data class NetworkTimeout(val endpoint: String) : EmergencyLookupFailure
    data class HttpRateLimited(val statusCode: Int, val endpoint: String) : EmergencyLookupFailure
    data class HttpServerError(val statusCode: Int, val endpoint: String) : EmergencyLookupFailure
    data class OverpassRemarkError(val remark: String, val endpoint: String) : EmergencyLookupFailure
    data class NetworkError(val endpoint: String, val reason: String) : EmergencyLookupFailure
    data class ParseFailure(val reason: String) : EmergencyLookupFailure
    data object NoMirrorsConfigured : EmergencyLookupFailure
}

/**
 * Typed outcome returned by [EmergencyServicesRemoteDataSource] and [EmergencyServicesRepository].
 */
sealed interface EmergencyFetchOutcome {
    data class Success(val services: NearbyEmergencyServices) : EmergencyFetchOutcome
    data class Failure(val failure: EmergencyLookupFailure) : EmergencyFetchOutcome
}

/**
 * Injectable delay seam enabling deterministic retry/backoff and debounce unit tests without
 * real wall-clock sleeps.
 */
fun interface EmergencyDelayProvider {
    suspend fun delayMillis(millis: Long)
}

/**
 * Rounded ~1 km spatial grid cell (`0.01` degree latitude/longitude step) used as the key
 * for on-device encrypted emergency POI caching.
 */
data class SpatialCellKey(
    val latCell: Int,
    val lonCell: Int
) {
    val encoded: String
        get() = "${latCell}_$lonCell"

    val centerLatitude: Double
        get() = latCell / GRID_SCALE

    val centerLongitude: Double
        get() = lonCell / GRID_SCALE

    companion object {
        private const val GRID_SCALE = 100.0

        fun fromCoordinates(latitude: Double, longitude: Double): SpatialCellKey = SpatialCellKey(
            latCell = (latitude * GRID_SCALE).roundToInt(),
            lonCell = (longitude * GRID_SCALE).roundToInt()
        )
    }
}

/**
 * Cached emergency POI snapshot persisted for a rounded ~1 km spatial cell.
 */
data class CachedEmergencyCell(
    val cellKey: String,
    val anchorLatitude: Double,
    val anchorLongitude: Double,
    val savedAtEpochMs: Long,
    val lastAccessedEpochMs: Long,
    val services: NearbyEmergencyServices
)

/**
 * Pure-Kotlin boundary for fetching live Police & A&E POIs from remote OSM Overpass mirrors.
 */
interface EmergencyServicesRemoteDataSource {
    suspend fun fetchNearby(
        latitude: Double,
        longitude: Double
    ): EmergencyFetchOutcome
}

/**
 * Pure-Kotlin boundary for reading and writing the encrypted local spatial POI cache.
 */
interface EmergencyPoiCacheStore {
    suspend fun readFresh(
        latitude: Double,
        longitude: Double,
        nowEpochMs: Long,
        freshTtlMs: Long,
        maxDriftMeters: Double = DEFAULT_DRIFT_INVALIDATION_METERS
    ): CachedEmergencyCell?

    suspend fun readStaleWithinRadius(
        latitude: Double,
        longitude: Double,
        nowEpochMs: Long,
        maxStaleAgeMs: Long,
        maxDistanceMeters: Double
    ): CachedEmergencyCell?

    suspend fun write(
        latitude: Double,
        longitude: Double,
        services: NearbyEmergencyServices,
        nowEpochMs: Long
    )

    companion object {
        const val DEFAULT_DRIFT_INVALIDATION_METERS = 1_500.0
        const val PRECACHE_RADIUS_METERS = 8_000
    }
}

/**
 * Domain boundary observing validated Android network transitions (e.g., hotel Wi-Fi to 5G)
 * without leaking Android `ConnectivityManager` imports into ViewModel/domain code.
 */
fun interface NetworkTransitionObserver {
    fun validatedNetworkTransitions(): Flow<String>
}

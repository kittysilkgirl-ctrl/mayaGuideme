package maya.domain.emergency

/**
 * Domain boundary for resolving the nearest Police Station and nearest A&E department around
 * a WGS84 coordinate pair, supporting both live mirror failover and local encrypted caching.
 */
interface EmergencyServicesRepository {
    suspend fun findNearestServices(
        latitude: Double,
        longitude: Double
    ): Result<NearbyEmergencyServices>

    fun peekFreshInMemory(
        latitude: Double,
        longitude: Double
    ): NearbyEmergencyServices? = null

    suspend fun preCacheNearby(
        latitude: Double,
        longitude: Double
    ): EmergencyFetchOutcome = loadNearbyServices(latitude, longitude, forceRefresh = false)

    suspend fun loadNearbyServices(
        latitude: Double,
        longitude: Double,
        forceRefresh: Boolean = false
    ): EmergencyFetchOutcome = findNearestServices(latitude, longitude).fold(
        onSuccess = { services -> EmergencyFetchOutcome.Success(services) },
        onFailure = { error ->
            EmergencyFetchOutcome.Failure(
                EmergencyLookupFailure.NetworkError(
                    endpoint = "repository",
                    reason = error.message?.takeIf { it.isNotBlank() } ?: "unreachable"
                )
            )
        }
    )
}

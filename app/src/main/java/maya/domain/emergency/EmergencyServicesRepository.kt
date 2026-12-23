package maya.domain.emergency

/**
 * Domain boundary for resolving the nearest Police Station and nearest A&E department around
 * a WGS84 coordinate pair.
 */
interface EmergencyServicesRepository {
    suspend fun findNearestServices(
        latitude: Double,
        longitude: Double
    ): Result<NearbyEmergencyServices>
}

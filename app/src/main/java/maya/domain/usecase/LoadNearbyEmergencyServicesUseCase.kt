package maya.domain.usecase

import maya.domain.emergency.EmergencyFetchOutcome
import maya.domain.emergency.EmergencyServicesRepository
import maya.domain.emergency.EmergencyServicesResult
import maya.domain.model.TelemetryValidators

/**
 * Pure-Kotlin use case validating WGS84 coordinates and loading nearby Police & A&E POIs
 * through [EmergencyServicesRepository] with cache-first resilience and typed failure mapping.
 */
class LoadNearbyEmergencyServicesUseCase(
    private val repository: EmergencyServicesRepository
) {
    suspend fun execute(
        latitude: Double?,
        longitude: Double?,
        forceRefresh: Boolean = false
    ): EmergencyServicesResult {
        val hasValidFix = latitude != null &&
            longitude != null &&
            TelemetryValidators.areValidCoordinates(latitude, longitude)
        return if (!hasValidFix) {
            EmergencyServicesResult.NoLocationAvailable
        } else {
            val lat = requireNotNull(latitude)
            val lon = requireNotNull(longitude)
            when (val outcome = repository.loadNearbyServices(lat, lon, forceRefresh)) {
                is EmergencyFetchOutcome.Success -> EmergencyServicesResult.Success(outcome.services)
                is EmergencyFetchOutcome.Failure -> EmergencyServicesResult.Unavailable(
                    message = UNREACHABLE_BANNER_MESSAGE,
                    failure = outcome.failure
                )
            }
        }
    }

    companion object {
        const val UNREACHABLE_BANNER_MESSAGE =
            "Emergency services directory temporarily unreachable."
    }
}

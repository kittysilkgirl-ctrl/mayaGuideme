package maya.domain.usecase

import maya.domain.emergency.EmergencyServicesRepository
import maya.domain.emergency.EmergencyServicesResult
import maya.domain.model.TelemetryValidators

/**
 * Validates the user's WGS84 coordinates and resolves the nearest Police Station and A&E
 * via [EmergencyServicesRepository] without leaking transport exceptions to the UI layer.
 */
class FindNearestEmergencyServicesUseCase(
    private val repository: EmergencyServicesRepository
) {
    suspend fun execute(
        latitude: Double?,
        longitude: Double?
    ): EmergencyServicesResult {
        val hasValidFix = latitude != null &&
            longitude != null &&
            TelemetryValidators.areValidCoordinates(latitude, longitude)
        return if (!hasValidFix) {
            EmergencyServicesResult.NoLocationAvailable
        } else {
            val lat = requireNotNull(latitude)
            val lon = requireNotNull(longitude)
            repository.findNearestServices(lat, lon).fold(
                onSuccess = { services -> EmergencyServicesResult.Success(services) },
                onFailure = { error ->
                    EmergencyServicesResult.Unavailable(
                        error.message?.takeIf { it.isNotBlank() } ?: DEFAULT_UNAVAILABLE_MESSAGE
                    )
                }
            )
        }
    }

    companion object {
        const val DEFAULT_UNAVAILABLE_MESSAGE =
            "Unable to look up nearby emergency services right now."
    }
}

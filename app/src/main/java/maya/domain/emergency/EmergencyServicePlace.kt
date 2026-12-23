package maya.domain.emergency

import java.util.Locale
import kotlin.math.roundToInt

/**
 * Pure-Kotlin domain record describing a nearby emergency facility (Police Station or A&E)
 * with geodesic distance, street address, and phone number.
 */
data class EmergencyServicePlace(
    val id: String,
    val type: EmergencyServiceType,
    val name: String,
    val latitude: Double,
    val longitude: Double,
    val distanceMeters: Double,
    val address: String? = null,
    val phoneNumber: String? = null,
    val hasConfirmedAeDepartment: Boolean = false
)

/**
 * Supported nearby emergency service categories.
 */
enum class EmergencyServiceType {
    POLICE,
    ACCIDENT_AND_EMERGENCY
}

/**
 * Combined lookup snapshot containing the closest Police Station and closest A&E (or hospital
 * fallback) within [searchRadiusMeters].
 */
data class NearbyEmergencyServices(
    val policeStation: EmergencyServicePlace?,
    val accidentAndEmergency: EmergencyServicePlace?,
    val searchRadiusMeters: Int
)

/**
 * Typed UDF-friendly outcome returned by [maya.domain.usecase.FindNearestEmergencyServicesUseCase].
 */
sealed interface EmergencyServicesResult {
    data class Success(val services: NearbyEmergencyServices) : EmergencyServicesResult
    data object NoLocationAvailable : EmergencyServicesResult
    data class Unavailable(val message: String) : EmergencyServicesResult
}

/**
 * Human-readable geodesic distance formatting shared across domain and Compose UI layers.
 */
object EmergencyDistanceFormatter {
    private const val METERS_PER_KILOMETER = 1_000.0

    fun formatDistance(distanceMeters: Double): String {
        val clamped = distanceMeters.coerceAtLeast(0.0)
        return if (clamped < METERS_PER_KILOMETER) {
            "${clamped.roundToInt()} m"
        } else {
            val km = clamped / METERS_PER_KILOMETER
            String.format(Locale.US, "%.1f km", km)
        }
    }
}

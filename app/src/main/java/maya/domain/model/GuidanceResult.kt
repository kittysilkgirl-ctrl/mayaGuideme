package maya.domain.model

/**
 * Typed result wrapper used across domain, data, and ViewModel boundaries so failures
 * are trapped explicitly and never silently swallowed.
 */
sealed interface GuidanceResult<out T> {
    data class Success<T>(val value: T) : GuidanceResult<T>
    data class Failure(val error: GuidanceError) : GuidanceResult<Nothing>
}

/**
 * Exhaustive sealed hierarchy of recoverable and terminal failure modes in guidance & location resolution.
 */
sealed interface GuidanceError {
    data object ConsentRequired : GuidanceError
    data class PermissionDenied(val missingPermissions: Set<String>) : GuidanceError
    data class PermissionPermanentlyDenied(val missingPermissions: Set<String>) : GuidanceError
    data object GpsDisabled : GuidanceError
    data class GpsUnavailable(val reason: String) : GuidanceError
    data object GpsTimeout : GuidanceError
    data class GpsStale(val fixAgeMs: Long) : GuidanceError
    data class InvalidCoordinates(val latitude: Double, val longitude: Double) : GuidanceError
    data class CameraUnavailable(val reason: String) : GuidanceError
    data class CameraCaptureFailed(val reason: String) : GuidanceError
    data class ImageProcessingFailed(val reason: String) : GuidanceError
    data class SensorUnavailable(val sensorName: String) : GuidanceError
    data object Offline : GuidanceError
    data object EdgeEndpointNotConfigured : GuidanceError
    data class EdgeUnreachable(val host: String) : GuidanceError
    data class NetworkTimeout(val host: String) : GuidanceError
    data class ApiKeyRejected(
        val httpStatus: Int,
        val host: String,
        val googleStatus: String? = null,
        val googleReason: String? = null
    ) : GuidanceError
    data class EdgeQuotaExceeded(
        val keySetupUrl: String,
        val httpStatus: Int = 429,
        val host: String? = null,
        val googleReason: String? = null
    ) : GuidanceError
    data class EdgeResolutionFailed(
        val code: String?,
        val retryable: Boolean,
        val httpStatus: Int? = null,
        val host: String? = null
    ) : GuidanceError
}

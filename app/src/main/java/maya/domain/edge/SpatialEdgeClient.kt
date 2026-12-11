package maya.domain.edge

import maya.domain.image.EncodedSpatialImage
import maya.domain.image.SPATIAL_MAX_EDGE_PX
import maya.domain.image.SPATIAL_PREPROCESSING_TAG
import maya.domain.model.CellularTelemetry
import maya.domain.model.GpsFix
import maya.domain.model.GuidanceError
import maya.domain.model.GuidanceResult
import maya.domain.model.ResolutionSource
import maya.domain.model.ResolvedLocation
import maya.domain.model.TelemetryValidators

/**
 * Atomic telemetry + 768px grayscale capture package matching `edge-service-contract.yaml`.
 */
data class AtomicLocationPayload(
    val captureId: String,
    val timestampEpochMs: Long,
    val gps: GpsFix,
    val cellular: CellularTelemetry?,
    val image: EncodedSpatialImage
)

/**
 * Clean Drop 2 boundary for `POST /v1/resolve-location` (including HTTP 429 quota responses).
 * Drop 1 binds [LocalGpsAnchoredEdgeClient] behind this interface for offline-first navigation.
 */
interface SpatialEdgeClient {
    /**
     * Resolves a verified location from an [AtomicLocationPayload] strictly when [consentGranted] is true.
     *
     * Verified by:
     * - LocalGpsAnchoredEdgeClientTest.`valid atomic payload resolves GPS anchored location with formatted coordinates`
     * - LocalGpsAnchoredEdgeClientTest.`missing consent is rejected with ConsentRequired`
     */
    suspend fun resolveLocation(
        payload: AtomicLocationPayload,
        geminiApiKey: String?,
        what3wordsApiKey: String?,
        consentGranted: Boolean
    ): GuidanceResult<ResolvedLocation>
}

/**
 * Offline-first Drop 1 implementation of [SpatialEdgeClient].
 * Validates hard consent, GPS coordinate bounds/freshness, and 768px grayscale image integrity,
 * then resolves the map marker cleanly from the verified GPS anchor without requiring cloud access.
 */
class LocalGpsAnchoredEdgeClient : SpatialEdgeClient {

    /**
     * Validates consent, GPS integrity, and 768px grayscale image contract before returning
     * a GPS-anchored [ResolvedLocation]. Returns typed [GuidanceResult.Failure] on any violation.
     *
     * Verified by:
     * - LocalGpsAnchoredEdgeClientTest.`valid atomic payload resolves GPS anchored location with formatted coordinates`
     * - LocalGpsAnchoredEdgeClientTest.`missing consent is rejected with ConsentRequired`
     * - LocalGpsAnchoredEdgeClientTest.`blank image data or invalid dimensions fail with ImageProcessingFailed`
     * - LocalGpsAnchoredEdgeClientTest.`invalid GPS coordinates fail with InvalidCoordinates`
     */
    override suspend fun resolveLocation(
        payload: AtomicLocationPayload,
        geminiApiKey: String?,
        what3wordsApiKey: String?,
        consentGranted: Boolean
    ): GuidanceResult<ResolvedLocation> {
        if (!consentGranted) {
            return GuidanceResult.Failure(GuidanceError.ConsentRequired)
        }
        val gpsValidation = TelemetryValidators.validateGpsFix(payload.gps)
        val imageError = validateImagePayload(payload.image)
        return when {
            gpsValidation is GuidanceResult.Failure -> gpsValidation
            imageError != null -> GuidanceResult.Failure(imageError)
            else -> {
                val gps = payload.gps
                GuidanceResult.Success(
                    ResolvedLocation(
                        latitude = gps.latitude,
                        longitude = gps.longitude,
                        confidenceMeters = gps.horizontalAccuracyM.toDouble(),
                        latLonDisplay = TelemetryValidators.formatLatLon(gps.latitude, gps.longitude),
                        streetAddress = null,
                        what3words = null,
                        resolutionSource = ResolutionSource.GPS_ANCHORED
                    )
                )
            }
        }
    }

    /**
     * Validates that the encoded spatial image satisfies the 768px grayscale contract.
     *
     * Verified by:
     * - LocalGpsAnchoredEdgeClientTest.`blank image data or invalid dimensions fail with ImageProcessingFailed`
     */
    private fun validateImagePayload(image: EncodedSpatialImage): GuidanceError? {
        val validBounds = image.widthPx in 1..SPATIAL_MAX_EDGE_PX &&
            image.heightPx in 1..SPATIAL_MAX_EDGE_PX
        return when {
            image.base64Data.isBlank() -> GuidanceError.ImageProcessingFailed("Encoded image payload is blank")
            !validBounds -> GuidanceError.ImageProcessingFailed("Image dimensions exceed 768px contract")
            image.preprocessing != SPATIAL_PREPROCESSING_TAG -> GuidanceError.ImageProcessingFailed(
                "Unexpected image preprocessing tag"
            )
            else -> null
        }
    }
}

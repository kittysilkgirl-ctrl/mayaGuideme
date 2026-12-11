package maya.domain.camera

import maya.domain.image.EncodedSpatialImage
import maya.domain.model.GuidanceResult

/**
 * Domain boundary abstracting CameraX capture and 768px grayscale preprocessing
 * away from ViewModels and UseCases.
 */
interface CameraCaptureGateway {
    /**
     * Captures a single frame from the bound camera and runs the 768px high-pass
     * grayscale encoding pipeline, returning a typed [GuidanceResult].
     */
    suspend fun captureAndProcess(): GuidanceResult<EncodedSpatialImage>
}

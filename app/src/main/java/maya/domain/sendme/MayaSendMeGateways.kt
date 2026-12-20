package maya.domain.sendme

/**
 * Platform-independent JPEG encoder port so [FullTonalGrayscaleProcessor] stays 100% pure Kotlin
 * and deterministic in plain JVM JUnit tests without Robolectric.
 */
fun interface GrayscaleJpegEncoder {
    fun encodeJpeg(
        width: Int,
        height: Int,
        argbPixels: IntArray,
        quality: Int
    ): ByteArray?
}

/**
 * Port interface for capturing the live OSMDroid `MapView` (tiles, geodesic uncertainty circle,
 * waypoints, and `#E91E63` `'X'` marker) and converting it to a hi-res Rec. 709 B&W JPEG (`<= 2048px`).
 */
fun interface MapSnapshotGateway {
    suspend fun captureMapSnapshot(): MayaSendMeImageAttachment?
}

/**
 * Outcome of attempting a front-camera hi-res B&W capture (`Scenario 1`, `Scenario 2`, `Scenario 5`).
 */
data class FrontCameraCaptureResult(
    val attachment: MayaSendMeImageAttachment?,
    val notice: String? = null
)

/**
 * Port interface for capturing an upright front-camera photo (`CameraSelector.DEFAULT_FRONT_CAMERA`)
 * converted to a hi-res Rec. 709 B&W JPEG (`<= 1920px`), degrading gracefully on missing hardware,
 * denied `CAMERA` permission, or `5_000ms` timeout (`Scenario 5`).
 */
fun interface FrontCameraSnapshotGateway {
    suspend fun captureFrontPhoto(hasCameraPermission: Boolean): FrontCameraCaptureResult
}

/**
 * Port interface for writing `MayaSendMe` B&W JPEG attachments to `cacheDir/maya_send_me/`,
 * minting cold-start-retained `FileProvider` `content://` URIs, and launching the user's
 * messaging or email client (`Scenario 1`, `Scenario 2`, `Scenario 6`).
 */
fun interface MayaSendMeShareGateway {
    suspend fun share(request: MayaSendMeShareRequest): MayaSendMeShareOutcome
}

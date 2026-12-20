package maya.domain.share

/**
 * Pure-Kotlin grayscale JPEG encoding port stripping all source EXIF metadata by encoding
 * strictly from processed monochrome ARGB pixel buffers.
 */
fun interface ShareJpegEncoder {
    fun encodeGrayscaleArgb(
        width: Int,
        height: Int,
        argbPixels: IntArray,
        quality: Int
    ): ByteArray
}

/**
 * Platform port capturing the front-camera frame and active OSMDroid `MapView` snapshot
 * into `cacheDir/share_temp/` under the requested [ShareImageProfile].
 *
 * Completely bypassed for [ShareChannel.SMS].
 */
fun interface ShareSnapshotCapturer {
    suspend fun captureShareBundle(
        profile: ShareImageProfile,
        hasCameraPermission: Boolean
    ): CapturedShareBundle
}

/**
 * Platform port launching Android's zero-permission SMS (`smsto:`), MMS (`ACTION_SEND_MULTIPLE`),
 * or Email (`ACTION_SEND_MULTIPLE` with `mailto:` scoping) intents with `FileProvider` + `ClipData`.
 */
fun interface ShareIntentDispatcher {
    suspend fun dispatchShare(request: ShareDispatchRequest): ShareDispatchOutcome
}

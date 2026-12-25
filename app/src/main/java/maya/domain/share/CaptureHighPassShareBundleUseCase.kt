package maya.domain.share

/**
 * Domain interactor contract for [CaptureHighPassShareBundleUseCase], enabling Kotlin `by` decorators.
 */
fun interface CaptureHighPassShareBundleInteractor {
    suspend fun execute(
        channel: ShareChannel,
        hasCameraPermission: Boolean
    ): CapturedShareBundle
}

/**
 * Domain use case coordinating the B&W high-pass snapshot capture pipeline (`DEC-009` / Spec `DEC-005` Section 2.D):
 * - Completely bypassed for [ShareChannel.SMS] (zero camera capture, zero `MapView` snapshot,
 *   and zero `cacheDir/share_temp/` writes).
 * - Dispatches [ShareImageProfile.MMS_768P] (`maxEdgePx = 768`, `Q80..Q60`, combined `<= 300 KB`)
 *   for [ShareChannel.MMS] and [ShareImageProfile.EMAIL_1080P] (`maxEdgePx = 1080 < 2160`, `Q88`)
 *   for [ShareChannel.EMAIL] to [ShareSnapshotCapturer].
 */
class CaptureHighPassShareBundleUseCase(
    private val snapshotCapturer: ShareSnapshotCapturer
) : CaptureHighPassShareBundleInteractor {

    override suspend fun execute(
        channel: ShareChannel,
        hasCameraPermission: Boolean
    ): CapturedShareBundle {
        val profile = when (channel) {
            ShareChannel.SMS -> return CapturedShareBundle()
            ShareChannel.MMS -> ShareImageProfile.MMS_768P
            ShareChannel.EMAIL -> ShareImageProfile.EMAIL_1080P
        }
        return snapshotCapturer.captureShareBundle(
            profile = profile,
            hasCameraPermission = hasCameraPermission
        )
    }
}

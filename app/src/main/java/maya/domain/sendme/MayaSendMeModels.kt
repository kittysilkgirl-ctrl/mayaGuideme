package maya.domain.sendme

private const val HASH_PRIME = 31

/**
 * Outbound user-initiated share channel for `MayaSendMe` (`maya-send-me.yaml` Scenarios 1 & 2).
 */
enum class MayaSendMeChannel {
    SMS,
    EMAIL
}

/**
 * High-resolution full-tonal Rec. 709 black-and-white JPEG attachment paired with a compact
 * in-memory ARGB preview buffer for rendering inside the `MayaSendMe` composer modal.
 */
data class MayaSendMeImageAttachment(
    val bytes: ByteArray,
    val widthPx: Int,
    val heightPx: Int,
    val previewArgbPixels: IntArray,
    val fileName: String,
    val previewWidthPx: Int = widthPx,
    val previewHeightPx: Int = heightPx
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MayaSendMeImageAttachment) return false
        return widthPx == other.widthPx &&
            heightPx == other.heightPx &&
            fileName == other.fileName &&
            previewWidthPx == other.previewWidthPx &&
            previewHeightPx == other.previewHeightPx &&
            bytes.contentEquals(other.bytes) &&
            previewArgbPixels.contentEquals(other.previewArgbPixels)
    }

    override fun hashCode(): Int {
        var result = bytes.contentHashCode()
        result = HASH_PRIME * result + widthPx
        result = HASH_PRIME * result + heightPx
        result = HASH_PRIME * result + previewArgbPixels.contentHashCode()
        result = HASH_PRIME * result + fileName.hashCode()
        result = HASH_PRIME * result + previewWidthPx
        result = HASH_PRIME * result + previewHeightPx
        return result
    }
}

/**
 * Result of capturing the live OSMDroid map snapshot and front-camera photo on `MayaSendMe` trigger.
 * When front-camera capture is denied, missing, or fails (`Scenario 5`), [frontPhoto] is `null`
 * and [frontCameraNotice] carries a calm explanation while preserving [mapSnapshot].
 */
data class MayaSendMeCaptureBundle(
    val mapSnapshot: MayaSendMeImageAttachment?,
    val frontPhoto: MayaSendMeImageAttachment?,
    val frontCameraNotice: String? = null
)

/**
 * Immutable UI state driving the stateless `MayaSendMeComposerDialog` modal.
 */
data class MayaSendMeComposerUiState(
    val channel: MayaSendMeChannel,
    val recipient: String = "",
    val recipientDisplayName: String? = null,
    val messageBody: String = "",
    val mapSnapshot: MayaSendMeImageAttachment? = null,
    val frontPhoto: MayaSendMeImageAttachment? = null,
    val frontCameraNotice: String? = null,
    val isCapturing: Boolean = false,
    val statusNotice: String? = null
)

/**
 * User-confirmed outbound share payload passed to [MayaSendMeShareGateway].
 */
data class MayaSendMeShareRequest(
    val channel: MayaSendMeChannel,
    val recipient: String,
    val messageBody: String,
    val mapSnapshot: MayaSendMeImageAttachment?,
    val frontPhoto: MayaSendMeImageAttachment?
)

/**
 * Outcome of handing off a [MayaSendMeShareRequest] to the device's messaging or email client.
 */
sealed interface MayaSendMeShareOutcome {
    data class Launched(
        val usedTextOnlySmsFallback: Boolean = false,
        val statusNotice: String? = null
    ) : MayaSendMeShareOutcome

    data class Failed(
        val reason: String
    ) : MayaSendMeShareOutcome
}

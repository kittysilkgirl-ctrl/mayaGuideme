package maya.domain.share

import java.io.File

/**
 * Top-right HUD share channel (`share-location-sms.yaml`, `share-location-mms.yaml`, `share-location-email.yaml`).
 */
enum class ShareChannel(
    val usesPhoneRecipient: Boolean,
    val requiresSnapshots: Boolean
) {
    SMS(usesPhoneRecipient = true, requiresSnapshots = false),
    MMS(usesPhoneRecipient = true, requiresSnapshots = true),
    EMAIL(usesPhoneRecipient = false, requiresSnapshots = true)
}

/**
 * Parameterized B&W high-pass snapshot compression profile (`DEC-009` / Spec `DEC-005` Section 2.D).
 */
enum class ShareImageProfile(
    val maxEdgePx: Int,
    val initialJpegQuality: Int,
    val minJpegQuality: Int,
    val jpegQualityStep: Int,
    val maxCombinedBytes: Int?
) {
    MMS_768P(
        maxEdgePx = 768,
        initialJpegQuality = 80,
        minJpegQuality = 60,
        jpegQualityStep = 5,
        maxCombinedBytes = 300 * 1024
    ),
    EMAIL_1080P(
        maxEdgePx = 1080,
        initialJpegQuality = 88,
        minJpegQuality = 88,
        jpegQualityStep = 0,
        maxCombinedBytes = null
    )
}

/**
 * Confirmed or in-progress recipient selected via zero-permission Contact Picker or manual input.
 */
data class ShareRecipient(
    val channel: ShareChannel,
    val displayName: String? = null,
    val destination: String = ""
)

/**
 * Pure-Kotlin recipient validator enforcing dialable phone checks for SMS/MMS and
 * `Patterns.EMAIL_ADDRESS`-equivalent validation for Email without Android runtime coupling.
 */
object ShareRecipientValidator {

    private const val MIN_DIALABLE_DIGITS = 3
    private const val MAX_DIALABLE_DIGITS = 20
    private val ALLOWED_PHONE_CHARS = Regex("^[+0-9()\\-.\\s]+$")
    private val EMAIL_PATTERN = Regex(
        "^[a-zA-Z0-9+._%\\-]{1,256}@[a-zA-Z0-9][a-zA-Z0-9\\-]{0,64}(\\.[a-zA-Z0-9][a-zA-Z0-9\\-]{0,25})+$"
    )

    fun validate(channel: ShareChannel, rawDestination: String): String? {
        val trimmed = rawDestination.trim()
        return when {
            trimmed.isEmpty() && channel.usesPhoneRecipient ->
                "Enter or pick a valid phone number."
            trimmed.isEmpty() ->
                "Enter or pick a valid email address."
            channel.usesPhoneRecipient && !isValidDialablePhone(trimmed) ->
                "Enter a dialable phone number (digits and optional + country code)."
            !channel.usesPhoneRecipient && !EMAIL_PATTERN.matches(trimmed) ->
                "Enter a valid email address (for example name@example.com)."
            else -> null
        }
    }

    fun isValid(channel: ShareChannel, rawDestination: String): Boolean =
        validate(channel, rawDestination) == null

    private fun isValidDialablePhone(value: String): Boolean {
        val plusValid = !value.contains('+') || (value.startsWith('+') && value.count { it == '+' } == 1)
        val digitCount = value.count(Char::isDigit)
        return plusValid &&
            ALLOWED_PHONE_CHARS.matches(value) &&
            digitCount in MIN_DIALABLE_DIGITS..MAX_DIALABLE_DIGITS
    }
}

/**
 * Immutable UI state driving `ShareRecipientConfirmDialog` inside `GuidanceUiState`.
 */
data class ShareRecipientDialogUiState(
    val channel: ShareChannel,
    val displayName: String? = null,
    val destination: String = "",
    val validationPrompt: String? = ShareRecipientValidator.validate(channel, destination)
) {
    val isSendEnabled: Boolean
        get() = validationPrompt == null && destination.isNotBlank()
}

/**
 * Result of capturing and writing B&W high-pass share snapshots into `cacheDir/share_temp/`.
 */
data class CapturedShareBundle(
    val mapImageFile: File? = null,
    val frontCameraFile: File? = null,
    val combinedBytes: Long = 0L,
    val statusNotice: String? = null,
    val degradedToTextOnly: Boolean = false
) {
    val attachmentFiles: List<File>
        get() = listOfNotNull(mapImageFile, frontCameraFile)
}

/**
 * Payload handed to `ShareIntentDispatcher` for OS SMS, MMS, or Email handoff.
 */
data class ShareDispatchRequest(
    val channel: ShareChannel,
    val recipient: ShareRecipient,
    val payloadText: String,
    val attachmentFiles: List<File> = emptyList()
)

/**
 * Deterministic outcome of an OS SMS, MMS, or Email intent handoff.
 */
sealed interface ShareDispatchOutcome {
    data class Launched(
        val statusNotice: String? = null,
        val usedFallback: Boolean = false
    ) : ShareDispatchOutcome

    data class Failed(val reason: String) : ShareDispatchOutcome
}

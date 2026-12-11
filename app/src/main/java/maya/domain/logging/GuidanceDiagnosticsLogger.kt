package maya.domain.logging

import maya.domain.model.GuidanceError

/**
 * Clean Architecture logging boundary for sanitized operational diagnostics.
 * Implementations MUST never log PII, GPS coordinates, images, or API keys.
 */
interface GuidanceDiagnosticsLogger {
    /**
     * Records a sanitized lifecycle or pipeline stage event (e.g. indoor GPS fallback).
     */
    fun logStage(stage: String, detail: String)

    /**
     * Records a sanitized failure event including stage, error type, and HTTP status/reason if applicable.
     */
    fun logFailure(stage: String, error: GuidanceError)
}

/**
 * Default no-op logger used in pure domain tests that do not inspect log output.
 */
object NoOpGuidanceDiagnosticsLogger : GuidanceDiagnosticsLogger {
    override fun logStage(stage: String, detail: String) = Unit
    override fun logFailure(stage: String, error: GuidanceError) = Unit
}

/**
 * Redacts API keys (`AQ.*`, `AIza*`), Bearer tokens, `key=` query parameters, and decimal coordinate
 * pairs from arbitrary upstream error strings so secrets and PII never leak into UI dialogs or Logcat.
 */
object SecretRedactor {

    private val ENTERPRISE_AQ_KEY_REGEX = Regex("""AQ\.[A-Za-z0-9._-]+""")
    private val GOOGLE_AIZA_KEY_REGEX = Regex("""AIza[A-Za-z0-9_-]+""")
    private val BEARER_TOKEN_REGEX = Regex("""(?i)Bearer\s+\S+""")
    private val QUERY_KEY_REGEX = Regex("""(?i)(key|api_key|apikey)=([^&\s]+)""")
    private val COORDINATE_PAIR_REGEX = Regex("""-?\d{1,2}\.\d{3,},\s*-?\d{1,3}\.\d{3,}""")
    private const val MAX_DIAGNOSTIC_LENGTH = 180

    /**
     * Scrubs secrets, tokens, and coordinate pairs from [raw] and bounds length to [MAX_DIAGNOSTIC_LENGTH].
     *
     * Verified by:
     * - GuidanceErrorFormatterTest.`SecretRedactor strips AQ keys AIza keys tokens and coordinates`
     */
    fun sanitize(raw: String?): String {
        if (raw.isNullOrBlank()) return "unknown"
        val scrubbed = raw
            .replace(QUERY_KEY_REGEX, "$1=[REDACTED]")
            .replace(ENTERPRISE_AQ_KEY_REGEX, "[REDACTED_AQ_KEY]")
            .replace(GOOGLE_AIZA_KEY_REGEX, "[REDACTED_API_KEY]")
            .replace(BEARER_TOKEN_REGEX, "Bearer [REDACTED]")
            .replace(COORDINATE_PAIR_REGEX, "[REDACTED_COORDS]")
            .trim()
        return if (scrubbed.length <= MAX_DIAGNOSTIC_LENGTH) {
            scrubbed
        } else {
            scrubbed.take(MAX_DIAGNOSTIC_LENGTH) + "..."
        }
    }
}

package maya.data.logging

import android.util.Log
import maya.domain.logging.GuidanceDiagnosticsLogger
import maya.domain.logging.SecretRedactor
import maya.domain.model.GuidanceError
import maya.domain.model.GuidanceErrorFormatter

/**
 * Production Android Logcat implementation of [GuidanceDiagnosticsLogger] writing sanitized
 * stage and HTTP/error status lines under tag `MayaGuideMe` with zero PII or API keys.
 */
class LogcatGuidanceDiagnosticsLogger : GuidanceDiagnosticsLogger {

    /**
     * Logs a sanitized operational stage event to Logcat (`MayaGuideMe`).
     *
     * Hardware/UI-verified on Pixel 8 Pro (redaction verified by GuidanceErrorFormatterTest).
     */
    override fun logStage(stage: String, detail: String) {
        val safeStage = SecretRedactor.sanitize(stage)
        val safeDetail = SecretRedactor.sanitize(detail)
        Log.i(LOG_TAG, "stage=$safeStage detail=$safeDetail")
    }

    /**
     * Logs a sanitized failure summary including stage and HTTP/error status to Logcat (`MayaGuideMe`).
     *
     * Hardware/UI-verified on Pixel 8 Pro (formatting verified by GuidanceErrorFormatterTest).
     */
    override fun logFailure(stage: String, error: GuidanceError) {
        Log.w(LOG_TAG, GuidanceErrorFormatter.toSanitizedLogSummary(stage, error))
    }

    companion object {
        const val LOG_TAG = "MayaGuideMe"
    }
}

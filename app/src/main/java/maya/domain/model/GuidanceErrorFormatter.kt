package maya.domain.model

import maya.domain.logging.SecretRedactor

/**
 * Maps typed [GuidanceError] instances into specific, user-safe diagnostic messages
 * and PII/secret-free Logcat summaries. Never falls back to a generic swallowed message.
 */
object GuidanceErrorFormatter {

    private const val MS_PER_SECOND = 1_000L

    /**
     * Converts [error] into a clear, actionable user-facing diagnostic string.
     *
     * Verified by:
     * - GuidanceErrorFormatterTest.`formats specific user messages for GPS and permission errors`
     * - GuidanceErrorFormatterTest.`formats HTTP 401 and 403 key rejections with host and Google reason`
     * - GuidanceErrorFormatterTest.`formats edge unconfigured unreachable and timeout diagnostics`
     */
    fun toUserMessage(error: GuidanceError): String =
        formatDeviceUserMessage(error) ?: formatRemoteUserMessage(error)

    /**
     * Produces a structured, secret-free diagnostic line safe for `Logcat` (`MayaGuideMe`).
     * Never includes coordinates, API keys, or user payloads.
     *
     * Verified by:
     * - GuidanceErrorFormatterTest.`SecretRedactor strips AQ keys AIza keys tokens and coordinates`
     */
    fun toSanitizedLogSummary(stage: String, error: GuidanceError): String {
        val safeStage = SecretRedactor.sanitize(stage)
        val detail = formatDeviceLogDetail(error) ?: formatRemoteLogDetail(error)
        return "stage=$safeStage $detail"
    }

    private fun formatDeviceUserMessage(error: GuidanceError): String? = when (error) {
        GuidanceError.ConsentRequired ->
            "Telemetry consent is required before resolving your location."
        is GuidanceError.PermissionDenied ->
            "Location or Camera permission was denied. Grant permission and tap Find Me."
        is GuidanceError.PermissionPermanentlyDenied ->
            "Location or Camera permission is blocked. Enable permissions in system App Settings and tap Find Me."
        GuidanceError.GpsDisabled ->
            "Location services are turned off on this device. Turn on Location / GPS and tap Find Me."
        GuidanceError.GpsTimeout ->
            "GPS / indoor location fix timed out. Move near a window or enable Wi-Fi scanning, then tap Find Me."
        is GuidanceError.GpsStale ->
            "Last device location fix is stale (${error.fixAgeMs / MS_PER_SECOND}s old). Tap Find Me to refresh."
        is GuidanceError.GpsUnavailable ->
            "Location fix unavailable indoors (${SecretRedactor.sanitize(error.reason)}). " +
                "Move near a window and tap Find Me."
        is GuidanceError.InvalidCoordinates ->
            "Device location provider returned invalid coordinates. Tap Find Me to retry."
        is GuidanceError.CameraUnavailable ->
            "Camera is unavailable (${SecretRedactor.sanitize(error.reason)}). " +
                "Close other camera apps and tap Find Me."
        is GuidanceError.CameraCaptureFailed ->
            "Photo capture failed (${SecretRedactor.sanitize(error.reason)}). Hold steady and try again."
        is GuidanceError.ImageProcessingFailed ->
            "Photo preprocessing failed (${SecretRedactor.sanitize(error.reason)}). Please retake the picture."
        is GuidanceError.SensorUnavailable ->
            "Compass sensor unavailable (${SecretRedactor.sanitize(error.sensorName)})."
        else -> null
    }

    private fun formatRemoteUserMessage(error: GuidanceError): String = when (error) {
        GuidanceError.Offline ->
            "Device is offline. Your GPS position is shown on the map; connect to the internet for AI landmark lookup."
        GuidanceError.EdgeEndpointNotConfigured ->
            "Edge service URL is not configured and no API key is saved. " +
                "Your GPS position is marked on the map — add a Vertex AI / Gemini key in Settings for AI lookup."
        is GuidanceError.EdgeUnreachable ->
            "Location service is unreachable (${SecretRedactor.sanitize(error.host)}). " +
                "Check your internet connection and try again."
        is GuidanceError.NetworkTimeout ->
            "Network request timed out while contacting ${SecretRedactor.sanitize(error.host)}. " +
                "Check your connection and try again."
        is GuidanceError.ApiKeyRejected -> formatApiKeyRejected(error)
        is GuidanceError.EdgeQuotaExceeded -> formatQuotaExceeded(error)
        is GuidanceError.EdgeResolutionFailed -> formatEdgeResolutionFailed(error)
        else -> "Location update failed (${error::class.simpleName})."
    }

    private fun formatDeviceLogDetail(error: GuidanceError): String? = when (error) {
        GuidanceError.ConsentRequired -> "type=ConsentRequired"
        is GuidanceError.PermissionDenied -> "type=PermissionDenied count=${error.missingPermissions.size}"
        is GuidanceError.PermissionPermanentlyDenied ->
            "type=PermissionPermanentlyDenied count=${error.missingPermissions.size}"
        GuidanceError.GpsDisabled -> "type=GpsDisabled"
        GuidanceError.GpsTimeout -> "type=GpsTimeout"
        is GuidanceError.GpsStale -> "type=GpsStale ageMs=${error.fixAgeMs}"
        is GuidanceError.GpsUnavailable -> "type=GpsUnavailable reason=${SecretRedactor.sanitize(error.reason)}"
        is GuidanceError.InvalidCoordinates -> "type=InvalidCoordinates"
        is GuidanceError.CameraUnavailable -> "type=CameraUnavailable reason=${SecretRedactor.sanitize(error.reason)}"
        is GuidanceError.CameraCaptureFailed ->
            "type=CameraCaptureFailed reason=${SecretRedactor.sanitize(error.reason)}"
        is GuidanceError.ImageProcessingFailed ->
            "type=ImageProcessingFailed reason=${SecretRedactor.sanitize(error.reason)}"
        is GuidanceError.SensorUnavailable ->
            "type=SensorUnavailable sensor=${SecretRedactor.sanitize(error.sensorName)}"
        else -> null
    }

    private fun formatRemoteLogDetail(error: GuidanceError): String = when (error) {
        GuidanceError.Offline -> "type=Offline"
        GuidanceError.EdgeEndpointNotConfigured -> "type=EdgeEndpointNotConfigured"
        is GuidanceError.EdgeUnreachable -> "type=EdgeUnreachable host=${SecretRedactor.sanitize(error.host)}"
        is GuidanceError.NetworkTimeout -> "type=NetworkTimeout host=${SecretRedactor.sanitize(error.host)}"
        is GuidanceError.ApiKeyRejected ->
            "type=ApiKeyRejected host=${SecretRedactor.sanitize(error.host)} " +
                "http=${error.httpStatus} status=${SecretRedactor.sanitize(error.googleStatus)} " +
                "reason=${SecretRedactor.sanitize(error.googleReason)}"
        is GuidanceError.EdgeQuotaExceeded ->
            "type=EdgeQuotaExceeded host=${SecretRedactor.sanitize(error.host)} " +
                "http=${error.httpStatus} reason=${SecretRedactor.sanitize(error.googleReason)}"
        is GuidanceError.EdgeResolutionFailed ->
            "type=EdgeResolutionFailed host=${SecretRedactor.sanitize(error.host)} " +
                "http=${error.httpStatus ?: "none"} code=${SecretRedactor.sanitize(error.code)} " +
                "retryable=${error.retryable}"
        else -> "type=${error::class.simpleName}"
    }

    private fun formatApiKeyRejected(error: GuidanceError.ApiKeyRejected): String {
        val statusPart = buildList {
            add("HTTP ${error.httpStatus}")
            error.googleStatus?.takeIf { it.isNotBlank() }?.let { add(SecretRedactor.sanitize(it)) }
            error.googleReason?.takeIf { it.isNotBlank() }?.let { add(SecretRedactor.sanitize(it)) }
        }.joinToString(" ")
        return "API key rejected by ${SecretRedactor.sanitize(error.host)} ($statusPart). " +
            "Verify your key and enabled Google Cloud / Vertex AI APIs in Settings."
    }

    private fun formatQuotaExceeded(error: GuidanceError.EdgeQuotaExceeded): String {
        val hostLabel = error.host?.let { " on ${SecretRedactor.sanitize(it)}" }.orEmpty()
        val reasonLabel = error.googleReason?.let { " (${SecretRedactor.sanitize(it)})" }.orEmpty()
        return "Quota exceeded (HTTP ${error.httpStatus})$hostLabel$reasonLabel."
    }

    private fun formatEdgeResolutionFailed(error: GuidanceError.EdgeResolutionFailed): String {
        val hostPart = error.host?.let { " from ${SecretRedactor.sanitize(it)}" }.orEmpty()
        val statusPart = error.httpStatus?.let { " (HTTP $it)" }.orEmpty()
        val codePart = error.code?.takeIf { it.isNotBlank() }
            ?.let { ": ${SecretRedactor.sanitize(it)}" }
            .orEmpty()
        return "Location resolution failed$hostPart$statusPart$codePart. Please try again."
    }
}

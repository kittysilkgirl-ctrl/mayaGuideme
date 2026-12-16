package maya.domain.model

import maya.domain.logging.SecretRedactor
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [GuidanceErrorFormatter] and [SecretRedactor] ensuring every failure branch
 * produces a specific, user-safe diagnostic message and sanitized Logcat summary with zero secrets or PII.
 */
class GuidanceErrorFormatterTest {

    @Test
    fun `formats specific user messages for GPS and permission errors`() {
        // Given
        val permissionMsg = GuidanceErrorFormatter.toUserMessage(
            GuidanceError.PermissionDenied(setOf("android.permission.ACCESS_FINE_LOCATION"))
        )
        val gpsDisabledMsg = GuidanceErrorFormatter.toUserMessage(GuidanceError.GpsDisabled)
        val gpsTimeoutMsg = GuidanceErrorFormatter.toUserMessage(GuidanceError.GpsTimeout)
        val gpsUnavailableMsg = GuidanceErrorFormatter.toUserMessage(
            GuidanceError.GpsUnavailable("No indoor Wi-Fi fix")
        )

        // Then
        assertTrue(permissionMsg.contains("permission", ignoreCase = true))
        assertTrue(gpsDisabledMsg.contains("turned off", ignoreCase = true))
        assertTrue(gpsTimeoutMsg.contains("timed out", ignoreCase = true))
        assertTrue(gpsUnavailableMsg.contains("indoors", ignoreCase = true))
    }

    @Test
    fun `formats HTTP 401 and 403 key rejections with host and Google reason`() {
        // Given
        val blocked403 = GuidanceError.ApiKeyRejected(
            httpStatus = 403,
            host = "aiplatform.googleapis.com",
            googleStatus = "PERMISSION_DENIED",
            googleReason = "API_KEY_SERVICE_BLOCKED"
        )
        val unauth401 = GuidanceError.ApiKeyRejected(
            httpStatus = 401,
            host = "aiplatform.googleapis.com",
            googleStatus = "UNAUTHENTICATED",
            googleReason = null
        )

        // When
        val msg403 = GuidanceErrorFormatter.toUserMessage(blocked403)
        val msg401 = GuidanceErrorFormatter.toUserMessage(unauth401)

        // Then
        assertTrue(msg403.contains("403"))
        assertTrue(msg403.contains("aiplatform.googleapis.com"))
        assertTrue(msg403.contains("API_KEY_SERVICE_BLOCKED"))
        assertTrue(msg401.contains("401"))
        assertTrue(msg401.contains("UNAUTHENTICATED"))
    }

    @Test
    fun `formats edge unconfigured unreachable and timeout diagnostics`() {
        // When
        val unconfiguredMsg = GuidanceErrorFormatter.toUserMessage(GuidanceError.EdgeEndpointNotConfigured)
        val unreachableMsg = GuidanceErrorFormatter.toUserMessage(
            GuidanceError.EdgeUnreachable("aiplatform.googleapis.com")
        )
        val timeoutMsg = GuidanceErrorFormatter.toUserMessage(
            GuidanceError.NetworkTimeout("aiplatform.googleapis.com")
        )

        // Then
        assertTrue(unconfiguredMsg.contains("not configured", ignoreCase = true))
        assertTrue(unreachableMsg.contains("unreachable", ignoreCase = true))
        assertTrue(unreachableMsg.contains("aiplatform.googleapis.com"))
        assertTrue(timeoutMsg.contains("timed out", ignoreCase = true))
        assertTrue(timeoutMsg.contains("aiplatform.googleapis.com"))
    }

    @Test
    fun `SecretRedactor strips AQ keys AIza keys tokens and coordinates`() {
        // Given: construct synthetic tokens dynamically so zero raw secret-shaped literals exist in git
        val syntheticVertexToken = listOf("AQ", "AbCdEf12345_xyz").joinToString(".")
        val syntheticStudioToken = listOf("AIza", "SySecretKey987654321").joinToString("")
        val dirty = "Failed for key=$syntheticVertexToken and $syntheticStudioToken " +
            "Authorization: Bearer ya29.secretToken at 51.75200, -1.25770"

        // When
        val sanitized = SecretRedactor.sanitize(dirty)
        val logSummary = GuidanceErrorFormatter.toSanitizedLogSummary(
            stage = "edge_http",
            error = GuidanceError.CameraCaptureFailed(dirty)
        )

        // Then
        assertFalse(sanitized.contains(syntheticVertexToken))
        assertFalse(sanitized.contains(syntheticStudioToken))
        assertFalse(sanitized.contains("ya29.secretToken"))
        assertFalse(sanitized.contains("51.75200"))
        assertFalse(logSummary.contains(syntheticVertexToken))
        assertTrue(logSummary.contains("stage=edge_http"))
    }
}

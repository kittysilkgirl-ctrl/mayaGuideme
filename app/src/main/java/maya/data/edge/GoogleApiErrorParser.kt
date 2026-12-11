package maya.data.edge

import maya.data.json.JsonVal
import maya.data.json.MinimalJson
import maya.data.json.asArr
import maya.data.json.asBoolean
import maya.data.json.asString
import maya.data.json.get
import maya.domain.logging.SecretRedactor
import maya.domain.model.GuidanceError

/**
 * Parses Google Cloud / Vertex AI / Google AI Studio RPC error JSON envelopes and
 * `maya-spatial-edge` error responses into typed [GuidanceError] diagnostics.
 */
object GoogleApiErrorParser {

    const val DEFAULT_KEY_SETUP_URL = "https://aistudio.google.com/apikey"

    private const val HTTP_BAD_REQUEST = 400
    private const val HTTP_UNAUTHORIZED = 401
    private const val HTTP_FORBIDDEN = 403
    private const val HTTP_REQUEST_TIMEOUT = 408
    private const val HTTP_TOO_MANY_REQUESTS = 429
    private const val HTTP_SERVER_ERROR_MIN = 500
    private const val HTTP_GATEWAY_TIMEOUT = 504

    /**
     * Maps an HTTP non-2xx status, target [host], and optional JSON [responseBody] into a specific
     * [GuidanceError] preserving HTTP status code, Google RPC status, and `ErrorInfo.reason`.
     *
     * Verified by:
     * - HttpSpatialEdgeClientTest.`surfaces HTTP 403 PERMISSION_DENIED and Google reason without leaking AQ key`
     * - HttpSpatialEdgeClientTest.`surfaces HTTP 401 UNAUTHENTICATED as ApiKeyRejected`
     * - HttpSpatialEdgeClientTest.`surfaces HTTP 429 RESOURCE_EXHAUSTED as EdgeQuotaExceeded`
     */
    fun parseHttpError(
        httpStatus: Int,
        host: String,
        responseBody: String?
    ): GuidanceError {
        val root = unwrapRootObject(MinimalJson.parse(responseBody))
        val errorObj = root["error"]
        val googleStatus = errorObj["status"].asString()
        val googleReason = extractGoogleReason(errorObj)
        val edgeCode = root["error_code"].asString()
        val retryable = root["retryable"].asBoolean()

        return when {
            isQuotaError(httpStatus, googleStatus, edgeCode) -> GuidanceError.EdgeQuotaExceeded(
                keySetupUrl = DEFAULT_KEY_SETUP_URL,
                httpStatus = httpStatus,
                host = host,
                googleReason = googleReason ?: googleStatus ?: edgeCode
            )
            isApiKeyRejection(httpStatus, googleReason, edgeCode) -> GuidanceError.ApiKeyRejected(
                httpStatus = httpStatus,
                host = host,
                googleStatus = googleStatus,
                googleReason = googleReason ?: edgeCode
            )
            edgeCode == "CONSENT_REQUIRED" -> GuidanceError.ConsentRequired
            isTimeoutError(httpStatus, edgeCode) -> GuidanceError.NetworkTimeout(host)
            else -> GuidanceError.EdgeResolutionFailed(
                code = SecretRedactor.sanitize(googleReason ?: googleStatus ?: edgeCode ?: "HTTP_$httpStatus"),
                retryable = retryable ?: (httpStatus >= HTTP_SERVER_ERROR_MIN),
                httpStatus = httpStatus,
                host = host
            )
        }
    }

    private fun unwrapRootObject(parsed: JsonVal?): JsonVal? = when (parsed) {
        is JsonVal.Arr -> parsed.items.firstOrNull()
        else -> parsed
    }

    private fun extractGoogleReason(errorObj: JsonVal?): String? =
        errorObj["details"]
            .asArr()
            ?.firstNotNullOfOrNull { detail -> detail["reason"].asString()?.takeIf { it.isNotBlank() } }

    private fun isQuotaError(httpStatus: Int, googleStatus: String?, edgeCode: String?): Boolean =
        httpStatus == HTTP_TOO_MANY_REQUESTS ||
            googleStatus == "RESOURCE_EXHAUSTED" ||
            edgeCode == "GEMINI_QUOTA_EXCEEDED"

    private fun isApiKeyRejection(httpStatus: Int, googleReason: String?, edgeCode: String?): Boolean =
        httpStatus == HTTP_UNAUTHORIZED ||
            httpStatus == HTTP_FORBIDDEN ||
            edgeCode == "GEMINI_INVALID_KEY" ||
            (httpStatus == HTTP_BAD_REQUEST && googleReason?.contains("API_KEY") == true)

    private fun isTimeoutError(httpStatus: Int, edgeCode: String?): Boolean =
        httpStatus == HTTP_REQUEST_TIMEOUT ||
            httpStatus == HTTP_GATEWAY_TIMEOUT ||
            edgeCode == "UPSTREAM_TIMEOUT"
}

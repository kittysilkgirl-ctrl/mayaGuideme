package maya.data.reconcile

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * Resolved endpoint credentials for `maya-spatial-edge` (either encrypted DataStore override or `BuildConfig`).
 */
data class SpatialEdgeEndpointConfig(
    val baseUrl: String,
    val bearerApiKey: String
)

/**
 * Typed HTTP failure thrown when `maya-spatial-edge` returns a non-2xx status or is unconfigured.
 */
class SpatialEdgeHttpException(
    val httpStatus: Int?,
    message: String
) : IOException(message)

/**
 * OkHttp service client for `POST /v1/spatial/reconcile` with strict connect/read/write timeouts,
 * `Authorization: Bearer <EDGE_API_KEY>` header injection, and cooperative Coroutine cancellation.
 */
class SpatialEdgeApiService(
    private val callFactory: Call.Factory = defaultClient()
) {

    /**
     * Dispatches [requestDto] to `<baseUrl>/v1/spatial/reconcile`, cancelling the in-flight
     * OkHttp [Call] immediately if the calling coroutine is cancelled.
     *
     * Verified by:
     * - SpatialReconcileDtosTest.`SpatialEdgeApiService sends Bearer header and parses 200 OK`
     */
    suspend fun reconcile(
        endpoint: SpatialEdgeEndpointConfig,
        requestDto: SpatialReconcileRequestDto
    ): SpatialReconcileResponseDto {
        val base = normalizeBaseUrl(endpoint.baseUrl)
        val token = normalizeBearerToken(endpoint.bearerApiKey)
        if (base.isEmpty() || token.isEmpty()) {
            throw SpatialEdgeHttpException(
                httpStatus = null,
                message = "maya-spatial-edge base URL or Bearer API key is not configured"
            )
        }

        val httpRequest = Request.Builder()
            .url("$base$RECONCILE_PATH")
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .post(requestDto.toJson().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val rawJson = executeCancellable(httpRequest)
        return parseSpatialReconcileResponseDto(rawJson)
    }

    private fun normalizeBaseUrl(rawBaseUrl: String): String {
        val collapsed = rawBaseUrl.trim().replace(WHITESPACE_REGEX, "")
        if (collapsed.isEmpty()) return ""
        val withScheme = if (
            collapsed.startsWith(HTTPS_PREFIX, ignoreCase = true) ||
            collapsed.startsWith(HTTP_PREFIX, ignoreCase = true)
        ) {
            collapsed
        } else {
            "$HTTPS_PREFIX$collapsed"
        }
        return withScheme
            .trimEnd('/')
            .removeSuffix(RECONCILE_PATH)
            .trimEnd('/')
    }

    private fun normalizeBearerToken(rawToken: String): String {
        val trimmed = rawToken.trim()
        val withoutPrefix = if (trimmed.startsWith(BEARER_PREFIX, ignoreCase = true)) {
            trimmed.substring(BEARER_PREFIX.length)
        } else {
            trimmed
        }
        return withoutPrefix.trim().replace(WHITESPACE_REGEX, "")
    }

    private suspend fun executeCancellable(request: Request): String =
        suspendCancellableCoroutine { continuation ->
            val call = callFactory.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }

            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(e)
                        }
                    }

                    override fun onResponse(call: Call, response: Response) {
                        response.use { res ->
                            if (!continuation.isActive) return
                            val bodyText = try {
                                res.body.string()
                            } catch (ioe: IOException) {
                                continuation.resumeWithException(ioe)
                                return
                            }
                            if (res.isSuccessful) {
                                continuation.resume(bodyText)
                            } else {
                                continuation.resumeWithException(
                                    SpatialEdgeHttpException(
                                        httpStatus = res.code,
                                        message = "maya-spatial-edge HTTP ${res.code}"
                                    )
                                )
                            }
                        }
                    }
                }
            )
        }

    companion object {
        private const val RECONCILE_PATH = "/v1/spatial/reconcile"
        private const val HTTPS_PREFIX = "https://"
        private const val HTTP_PREFIX = "http://"
        private const val BEARER_PREFIX = "Bearer "
        private const val CONNECT_TIMEOUT_SECONDS = 8L
        private const val READ_TIMEOUT_SECONDS = 25L
        private const val WRITE_TIMEOUT_SECONDS = 10L
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }
}

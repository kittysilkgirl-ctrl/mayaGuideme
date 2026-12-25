package maya.data.reconcile

import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import maya.data.network.HttpClientFactory
import maya.data.network.HttpClientTimeouts
import maya.domain.reconcile.SpatialQuotaErrorCarrier
import maya.domain.reconcile.SpatialQuotaFailure
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * Resolved endpoint, consent, anonymous install identifier, and optional user BYOK credentials
 * for `POST /v1/spatial/reconcile` on `maya-spatial-edge`.
 *
 * Overrides [toString] so optional personal BYOK keys are never written to logs.
 */
data class SpatialEdgeEndpointConfig(
    val baseUrl: String,
    val consentGranted: Boolean = true,
    val installId: String,
    val geminiApiKey: String? = null,
    val what3wordsApiKey: String? = null,
    val correlationId: String? = null
) {
    override fun toString(): String {
        val geminiLabel = if (geminiApiKey.isNullOrBlank()) "<none>" else "<redacted>"
        val w3wLabel = if (what3wordsApiKey.isNullOrBlank()) "<none>" else "<redacted>"
        return "SpatialEdgeEndpointConfig(baseUrl=$baseUrl, consentGranted=$consentGranted, " +
            "installId=$installId, geminiApiKey=$geminiLabel, what3wordsApiKey=$w3wLabel)"
    }
}

/**
 * Typed HTTP failure thrown when `maya-spatial-edge` returns a non-2xx status or is unconfigured.
 * Carries parsed [quotaError] and domain [quotaFailure] when `401`/`403`/`429`/`503` returns
 * a `SpatialReconcileQuotaErrorDto` JSON payload.
 */
class SpatialEdgeHttpException(
    val httpStatus: Int?,
    message: String,
    val quotaError: SpatialReconcileQuotaErrorDto? = null
) : IOException(message), SpatialQuotaErrorCarrier {

    override val quotaFailure: SpatialQuotaFailure? =
        if (httpStatus != null && quotaError != null) quotaError.toDomain(httpStatus) else null
}

/**
 * Contract for dispatching spatial reconciliation and health warm-up calls to `maya-spatial-edge`,
 * enabling Kotlin class-delegation (`by`) decorators without altering HTTP transport logic.
 */
interface SpatialEdgeApiClient {
    suspend fun reconcile(
        endpoint: SpatialEdgeEndpointConfig,
        requestDto: SpatialReconcileRequestDto
    ): SpatialReconcileResponseDto

    suspend fun warmUp(baseUrl: String): Boolean
}

/**
 * OkHttp service client for `POST /v1/spatial/reconcile` enforcing HTTPS transport, zero static
 * `Authorization: Bearer` headers, required `X-Consent-Granted` / `X-Correlation-ID` /
 * `X-Maya-Install-Id` headers, optional trimmed `X-Gemini-Api-Key` / `X-What3Words-Api-Key`
 * headers, and cooperative Coroutine cancellation.
 */
class SpatialEdgeApiService(
    private val callFactory: Call.Factory = defaultClient(),
    private val correlationIdGenerator: () -> String = { UUID.randomUUID().toString() }
) : SpatialEdgeApiClient {
    private val warmUpCallFactory: Call.Factory =
        (callFactory as? OkHttpClient)?.newBuilder()
            ?.connectTimeout(WARMUP_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            ?.readTimeout(WARMUP_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            ?.build()
            ?: callFactory

    /**
     * Dispatches [requestDto] to `<baseUrl>/v1/spatial/reconcile` over HTTPS, cancelling the
     * in-flight OkHttp [Call] immediately if the calling coroutine is cancelled.
     */
    override suspend fun reconcile(
        endpoint: SpatialEdgeEndpointConfig,
        requestDto: SpatialReconcileRequestDto
    ): SpatialReconcileResponseDto {
        val httpRequest = buildHttpRequest(endpoint, requestDto)
        val rawJson = executeCancellable(httpRequest, callFactory)
        return parseSpatialReconcileResponseDto(rawJson)
    }

    /**
     * Issues a single quiet `GET <baseUrl>/health` (`connectTimeout = 5s`, `readTimeout = 8s`)
     * carrying zero telemetry, install IDs, API keys, or image data to pre-warm Cloud Run and pool
     * the TLS socket. Swallows all network/HTTP errors silently without throwing.
     */
    override suspend fun warmUp(baseUrl: String): Boolean {
        val base = normalizeHttpsBaseUrl(baseUrl)
        if (base.isEmpty()) return false
        val httpRequest = Request.Builder()
            .url("$base$HEALTH_PATH")
            .header("Accept", "application/json")
            .header("User-Agent", MAYA_USER_AGENT)
            .get()
            .build()
        return try {
            executeCancellable(httpRequest, warmUpCallFactory)
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: IOException) {
            false
        }
    }

    private fun buildHttpRequest(
        endpoint: SpatialEdgeEndpointConfig,
        requestDto: SpatialReconcileRequestDto
    ): Request {
        val base = normalizeHttpsBaseUrl(endpoint.baseUrl)
        val trimmedInstallId = endpoint.installId.trim()
        if (base.isEmpty() || trimmedInstallId.isEmpty()) {
            throw SpatialEdgeHttpException(
                httpStatus = null,
                message = "maya-spatial-edge HTTPS base URL and X-Maya-Install-Id are required"
            )
        }
        val correlationId = endpoint.correlationId?.trim()?.takeIf { it.isNotEmpty() }
            ?: correlationIdGenerator()

        val builder = Request.Builder()
            .url("$base$RECONCILE_PATH")
            .header("Accept", "application/json")
            .header("User-Agent", MAYA_USER_AGENT)
            .header(HEADER_CONSENT_GRANTED, if (endpoint.consentGranted) "true" else "false")
            .header(HEADER_CORRELATION_ID, correlationId)
            .header(HEADER_INSTALL_ID, trimmedInstallId)
            .post(requestDto.toJson().toRequestBody(JSON_MEDIA_TYPE))

        endpoint.geminiApiKey?.trim()?.takeIf { it.isNotEmpty() }?.let { userGeminiKey ->
            builder.header(HEADER_GEMINI_API_KEY, userGeminiKey)
        }
        endpoint.what3wordsApiKey?.trim()?.takeIf { it.isNotEmpty() }?.let { userW3wKey ->
            builder.header(HEADER_WHAT3WORDS_API_KEY, userW3wKey)
        }
        return builder.build()
    }

    private fun normalizeHttpsBaseUrl(rawBaseUrl: String): String {
        val collapsed = rawBaseUrl.trim().replace(WHITESPACE_REGEX, "")
        val normalized = when {
            collapsed.isEmpty() -> ""
            collapsed.startsWith(HTTP_PREFIX, ignoreCase = true) -> ""
            collapsed.startsWith(HTTPS_PREFIX, ignoreCase = true) -> collapsed
            else -> "$HTTPS_PREFIX$collapsed"
        }
        return normalized
            .trimEnd('/')
            .removeSuffix(RECONCILE_PATH)
            .trimEnd('/')
    }

    private suspend fun executeCancellable(
        request: Request,
        activeCallFactory: Call.Factory
    ): String = suspendCancellableCoroutine { continuation ->
        val call = activeCallFactory.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    handleHttpResponse(response, continuation)
                }
            }
        )
    }

    private fun handleHttpResponse(
        response: Response,
        continuation: kotlinx.coroutines.CancellableContinuation<String>
    ) {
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
                val parsedQuotaError = parseSpatialReconcileQuotaErrorDtoOrNull(bodyText)
                val codeLabel = parsedQuotaError?.errorCode?.let { " ($it)" }.orEmpty()
                continuation.resumeWithException(
                    SpatialEdgeHttpException(
                        httpStatus = res.code,
                        message = "maya-spatial-edge HTTP ${res.code}$codeLabel",
                        quotaError = parsedQuotaError
                    )
                )
            }
        }
    }

    companion object {
        const val MAYA_USER_AGENT = "MayaGuideMe/0.1.0 (+https://maya.codebabe.dev)"
        const val HEADER_CONSENT_GRANTED = "X-Consent-Granted"
        const val HEADER_CORRELATION_ID = "X-Correlation-ID"
        const val HEADER_INSTALL_ID = "X-Maya-Install-Id"
        const val HEADER_GEMINI_API_KEY = "X-Gemini-Api-Key"
        const val HEADER_WHAT3WORDS_API_KEY = "X-What3Words-Api-Key"

        private const val RECONCILE_PATH = "/v1/spatial/reconcile"
        private const val HEALTH_PATH = "/health"
        private const val HTTPS_PREFIX = "https://"
        private const val HTTP_PREFIX = "http://"
        private const val CONNECT_TIMEOUT_SECONDS = 8L
        private const val READ_TIMEOUT_SECONDS = 25L
        private const val WRITE_TIMEOUT_SECONDS = 10L
        private const val WARMUP_CONNECT_TIMEOUT_SECONDS = 5L
        private const val WARMUP_READ_TIMEOUT_SECONDS = 8L
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultClient(baseClient: OkHttpClient = HttpClientFactory.sharedBaseClient): OkHttpClient =
            HttpClientFactory.derive(
                timeouts = HttpClientTimeouts(
                    connectSeconds = CONNECT_TIMEOUT_SECONDS,
                    readSeconds = READ_TIMEOUT_SECONDS,
                    writeSeconds = WRITE_TIMEOUT_SECONDS
                ),
                baseClient = baseClient
            )
    }
}

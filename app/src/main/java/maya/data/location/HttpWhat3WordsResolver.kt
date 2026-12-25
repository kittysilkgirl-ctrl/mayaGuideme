package maya.data.location

import java.io.IOException
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import maya.data.json.MinimalJson
import maya.data.json.asString
import maya.data.json.get
import maya.data.network.HttpClientFactory
import maya.data.network.HttpClientTimeouts
import maya.domain.location.What3WordsResolver
import maya.domain.logging.GuidanceDiagnosticsLogger
import maya.domain.logging.NoOpGuidanceDiagnosticsLogger
import maya.domain.model.TelemetryValidators
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Non-blocking, coroutine-cancellable OkHttp [What3WordsResolver] for Maya Guide Me.
 *
 * Sends the BYOK API key strictly in the `X-Api-Key` header (never in URLs or logs),
 * enqueues the OkHttp [Call] asynchronously so coroutine cancellation or the `4_000ms`
 * timeout immediately triggers [Call.cancel], and normalizes valid `"words"` with `"///"`.
 */
class HttpWhat3WordsResolver(
    private val callFactory: Call.Factory = defaultWhat3WordsOkHttpClient(),
    private val diagnosticsLogger: GuidanceDiagnosticsLogger = NoOpGuidanceDiagnosticsLogger,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : What3WordsResolver {

    internal var timeoutMs: Long = WHAT3WORDS_TIMEOUT_MS

    /**
     * Resolves `///word.word.word` for `[latitude],[longitude]` within `4_000ms`, or returns
     * `null` on blank key, invalid coordinates, timeout, network error, non-2xx HTTP status,
     * or malformed JSON.
     *
     * Verified by:
     * - HttpWhat3WordsResolverTest.`sends X-Api-Key header excludes key from URL and normalizes triple-slash prefix`
     * - HttpWhat3WordsResolverTest.`cancels underlying OkHttp Call without blocking when timeout expires`
     * - HttpWhat3WordsResolverTest.`returns null on HTTP 401 HTTP 500 or malformed JSON`
     */
    override suspend fun resolveThreeWords(
        latitude: Double,
        longitude: Double,
        apiKey: String
    ): String? {
        val trimmedKey = apiKey.trim()
        val request = if (
            trimmedKey.isNotEmpty() &&
            TelemetryValidators.areValidCoordinates(latitude, longitude)
        ) {
            buildConvertRequest(latitude, longitude, trimmedKey)
        } else {
            null
        }

        return if (request == null) {
            null
        } else {
            withContext(ioDispatcher) {
                withTimeoutOrNull(timeoutMs) {
                    enqueueAndParse(callFactory.newCall(request))
                }
            }
        }
    }

    private fun buildConvertRequest(
        latitude: Double,
        longitude: Double,
        trimmedApiKey: String
    ): Request? {
        val url = WHAT3WORDS_CONVERT_URL.toHttpUrlOrNull()
            ?.newBuilder()
            ?.addQueryParameter(QUERY_COORDINATES, "$latitude,$longitude")
            ?.build()
        return url?.let {
            Request.Builder()
                .url(it)
                .header(HEADER_WHAT3WORDS_API_KEY, trimmedApiKey)
                .get()
                .build()
        }
    }

    private suspend fun enqueueAndParse(call: Call): String? =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        diagnosticsLogger.logStage(
                            "what3words_lookup_failed",
                            "reason=${e::class.simpleName}"
                        )
                        if (continuation.isActive) {
                            continuation.resume(null)
                        }
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val parsed = readAndParseResponse(response)
                        if (continuation.isActive) {
                            continuation.resume(parsed)
                        }
                    }
                }
            )
        }

    private fun readAndParseResponse(response: Response): String? =
        try {
            response.use { res ->
                if (res.isSuccessful) {
                    parseWordsPayload(res.body.string())
                } else {
                    diagnosticsLogger.logStage("what3words_http_status", "code=${res.code}")
                    null
                }
            }
        } catch (_: IOException) {
            null
        }

    private fun parseWordsPayload(bodyText: String): String? {
        val words = MinimalJson.parse(bodyText)["words"].asString()?.trim()
        return words?.takeIf { it.isNotEmpty() }?.let { raw ->
            if (raw.startsWith(THREE_WORDS_PREFIX)) raw else "$THREE_WORDS_PREFIX$raw"
        }
    }

    companion object {
        private const val HEADER_WHAT3WORDS_API_KEY = "X-Api-Key"
        private const val QUERY_COORDINATES = "coordinates"
        private const val WHAT3WORDS_CONVERT_URL = "https://api.what3words.com/v3/convert-to-3wa"
        private const val THREE_WORDS_PREFIX = "///"
        private const val CONNECT_TIMEOUT_SECONDS = 3L
        private const val CALL_TIMEOUT_SECONDS = 4L
        internal const val WHAT3WORDS_TIMEOUT_MS = 4_000L

        internal fun defaultWhat3WordsOkHttpClient(
            baseClient: OkHttpClient = HttpClientFactory.sharedBaseClient
        ): OkHttpClient = HttpClientFactory.derive(
            timeouts = HttpClientTimeouts(
                connectSeconds = CONNECT_TIMEOUT_SECONDS,
                readSeconds = CALL_TIMEOUT_SECONDS,
                callSeconds = CALL_TIMEOUT_SECONDS
            ),
            baseClient = baseClient
        )
    }
}

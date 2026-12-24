package maya.data.emergency

import java.io.IOException
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import maya.domain.emergency.EmergencyDelayProvider
import maya.domain.emergency.EmergencyFetchOutcome
import maya.domain.emergency.EmergencyLookupFailure
import maya.domain.emergency.EmergencyServicesRemoteDataSource
import maya.domain.emergency.NearbyEmergencyServices
import maya.domain.logging.GuidanceDiagnosticsLogger
import maya.domain.logging.NoOpGuidanceDiagnosticsLogger
import maya.domain.time.QuotaClock
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Configuration bundle keeping [OverpassEmergencyServicesDataSource] constructor arity compact.
 */
data class OverpassDataSourceConfig(
    val endpoints: List<String> = OverpassEmergencyServicesDataSource.DEFAULT_MIRRORS,
    val backoffMs: Long = OverpassEmergencyServicesDataSource.DEFAULT_BACKOFF_MS,
    val totalBudgetMs: Long = OverpassEmergencyServicesDataSource.TOTAL_BUDGET_MS,
    val perMirrorTimeoutMs: Long = OverpassEmergencyServicesDataSource.PER_MIRROR_TIMEOUT_MS
)

/**
 * Resilient HTTPS OpenStreetMap Overpass [EmergencyServicesRemoteDataSource] (`DEC-013` / Spec
 * `DEC-007`) featuring:
 * - Ordered mirror failover (`overpass-api.de -> overpass.kumi.systems -> maps.mail.ru`)
 * - Bounded retry backoff (`400 ms`) via injectable [EmergencyDelayProvider]
 * - Hard total wall-clock budget cap (`18 s`) via injectable [QuotaClock]
 * - Explicit `User-Agent: MayaGuideMe/0.1.0 (+https://maya.codebabe.dev)` header
 * - Full `nwr` (node/way/relation) + `out center tags;` queries (`10 km` initial -> `20 km`
 *   fallback if either Police or A&E returns zero results)
 * - Typed failure classification (`NetworkTimeout`, `HttpRateLimited`, `HttpServerError`,
 *   `ParseFailure`) with strict `CancellationException` propagation.
 */
class OverpassEmergencyServicesDataSource(
    private val callFactory: Call.Factory = defaultOkHttpClient(),
    private val config: OverpassDataSourceConfig = OverpassDataSourceConfig(),
    private val clock: QuotaClock = QuotaClock { System.currentTimeMillis() },
    private val delayProvider: EmergencyDelayProvider = EmergencyDelayProvider { delay(it) },
    private val diagnosticsLogger: GuidanceDiagnosticsLogger = NoOpGuidanceDiagnosticsLogger,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : EmergencyServicesRemoteDataSource {

    override suspend fun fetchNearby(
        latitude: Double,
        longitude: Double
    ): EmergencyFetchOutcome = withContext(ioDispatcher) {
        val startedAtMs = clock.nowEpochMs()
        val initialOutcome = queryAcrossMirrors(
            latitude = latitude,
            longitude = longitude,
            radiusMeters = INITIAL_RADIUS_METERS,
            startedAtMs = startedAtMs
        )
        val initialServices = (initialOutcome as? EmergencyFetchOutcome.Success)?.services
        val needsExpansion = initialServices != null &&
            (initialServices.policeStation == null || initialServices.accidentAndEmergency == null)

        if (needsExpansion && remainingBudgetMs(startedAtMs) > 0L) {
            val expandedOutcome = queryAcrossMirrors(
                latitude = latitude,
                longitude = longitude,
                radiusMeters = EXPANDED_RADIUS_METERS,
                startedAtMs = startedAtMs
            )
            when (expandedOutcome) {
                is EmergencyFetchOutcome.Success -> EmergencyFetchOutcome.Success(
                    mergeRadiusResults(initial = initialServices, expanded = expandedOutcome.services)
                )
                is EmergencyFetchOutcome.Failure -> EmergencyFetchOutcome.Success(initialServices)
            }
        } else {
            initialOutcome
        }
    }

    private suspend fun queryAcrossMirrors(
        latitude: Double,
        longitude: Double,
        radiusMeters: Int,
        startedAtMs: Long
    ): EmergencyFetchOutcome {
        if (config.endpoints.isEmpty()) {
            return EmergencyFetchOutcome.Failure(EmergencyLookupFailure.NoMirrorsConfigured)
        }
        val query = buildOverpassQuery(latitude, longitude, radiusMeters)
        var lastFailure: EmergencyLookupFailure = EmergencyLookupFailure.NoMirrorsConfigured
        var successOutcome: EmergencyFetchOutcome.Success? = null
        var index = 0

        while (index < config.endpoints.size && successOutcome == null) {
            val endpoint = config.endpoints[index]
            val remaining = remainingBudgetMs(startedAtMs)
            if (remaining <= 0L) {
                if (lastFailure is EmergencyLookupFailure.NoMirrorsConfigured) {
                    lastFailure = EmergencyLookupFailure.NetworkTimeout(endpoint)
                }
                index = config.endpoints.size
            } else {
                val attempt = executeMirrorAttempt(
                    MirrorAttemptParams(
                        endpoint = endpoint,
                        query = query,
                        originLat = latitude,
                        originLon = longitude,
                        radiusMeters = radiusMeters,
                        timeoutMs = minOf(config.perMirrorTimeoutMs, remaining)
                    )
                )
                when (attempt) {
                    is EmergencyFetchOutcome.Success -> successOutcome = attempt
                    is EmergencyFetchOutcome.Failure -> {
                        lastFailure = attempt.failure
                        applyBackoffIfAllowed(index, startedAtMs)
                    }
                }
                index++
            }
        }

        return successOutcome ?: EmergencyFetchOutcome.Failure(lastFailure)
    }

    private suspend fun applyBackoffIfAllowed(currentIndex: Int, startedAtMs: Long) {
        val hasNextMirror = currentIndex < config.endpoints.lastIndex
        if (hasNextMirror && config.backoffMs > 0L && remainingBudgetMs(startedAtMs) > config.backoffMs) {
            delayProvider.delayMillis(config.backoffMs)
        }
    }

    private suspend fun executeMirrorAttempt(
        params: MirrorAttemptParams
    ): EmergencyFetchOutcome {
        val request = Request.Builder()
            .url(params.endpoint)
            .header(HEADER_USER_AGENT, USER_AGENT_VALUE)
            .post(FormBody.Builder().add(FORM_FIELD_DATA, params.query).build())
            .build()

        val httpAttempt = withTimeoutOrNull(params.timeoutMs) {
            enqueueMirrorCall(params.endpoint, callFactory.newCall(request))
        } ?: HttpAttemptResult.Failed(EmergencyLookupFailure.NetworkTimeout(params.endpoint))

        return when (httpAttempt) {
            is HttpAttemptResult.Body -> OverpassEmergencyServicesParser.parseStrict(
                rawJson = httpAttempt.rawJson,
                originLat = params.originLat,
                originLon = params.originLon,
                searchRadiusMeters = params.radiusMeters
            )
            is HttpAttemptResult.Failed -> EmergencyFetchOutcome.Failure(httpAttempt.failure)
        }
    }

    private data class MirrorAttemptParams(
        val endpoint: String,
        val query: String,
        val originLat: Double,
        val originLon: Double,
        val radiusMeters: Int,
        val timeoutMs: Long
    )

    private suspend fun enqueueMirrorCall(
        endpoint: String,
        call: Call
    ): HttpAttemptResult = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    val failure = if (e is SocketTimeoutException) {
                        EmergencyLookupFailure.NetworkTimeout(endpoint)
                    } else {
                        EmergencyLookupFailure.NetworkError(
                            endpoint = endpoint,
                            reason = e::class.simpleName ?: "IOException"
                        )
                    }
                    diagnosticsLogger.logStage(
                        "overpass_emergency_failed",
                        "reason=${e::class.simpleName}"
                    )
                    if (continuation.isActive) {
                        continuation.resume(HttpAttemptResult.Failed(failure))
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = readMirrorResponse(endpoint, response)
                    if (continuation.isActive) {
                        continuation.resume(result)
                    }
                }
            }
        )
    }

    private fun readMirrorResponse(endpoint: String, response: Response): HttpAttemptResult =
        try {
            response.use { res ->
                when {
                    res.isSuccessful -> HttpAttemptResult.Body(res.body.string())
                    res.code == HTTP_TOO_MANY_REQUESTS -> {
                        diagnosticsLogger.logStage("overpass_emergency_http", "code=${res.code}")
                        HttpAttemptResult.Failed(
                            EmergencyLookupFailure.HttpRateLimited(res.code, endpoint)
                        )
                    }
                    else -> {
                        diagnosticsLogger.logStage("overpass_emergency_http", "code=${res.code}")
                        HttpAttemptResult.Failed(
                            EmergencyLookupFailure.HttpServerError(res.code, endpoint)
                        )
                    }
                }
            }
        } catch (timeout: SocketTimeoutException) {
            diagnosticsLogger.logStage("overpass_emergency_timeout", "reason=${timeout::class.simpleName}")
            HttpAttemptResult.Failed(EmergencyLookupFailure.NetworkTimeout(endpoint))
        } catch (ioError: IOException) {
            HttpAttemptResult.Failed(
                EmergencyLookupFailure.NetworkError(
                    endpoint = endpoint,
                    reason = ioError::class.simpleName ?: "IOException"
                )
            )
        }

    private fun mergeRadiusResults(
        initial: NearbyEmergencyServices,
        expanded: NearbyEmergencyServices
    ): NearbyEmergencyServices = expanded.copy(
        policeStation = initial.policeStation ?: expanded.policeStation,
        accidentAndEmergency = initial.accidentAndEmergency ?: expanded.accidentAndEmergency
    )

    private fun remainingBudgetMs(startedAtMs: Long): Long =
        config.totalBudgetMs - (clock.nowEpochMs() - startedAtMs).coerceAtLeast(0L)

    private sealed interface HttpAttemptResult {
        data class Body(val rawJson: String) : HttpAttemptResult
        data class Failed(val failure: EmergencyLookupFailure) : HttpAttemptResult
    }

    companion object {
        const val INITIAL_RADIUS_METERS = 10_000
        const val EXPANDED_RADIUS_METERS = 20_000
        const val DEFAULT_BACKOFF_MS = 400L
        const val TOTAL_BUDGET_MS = 18_000L
        const val PER_MIRROR_TIMEOUT_MS = 7_000L
        const val CONNECT_TIMEOUT_SECONDS = 5L
        const val READ_TIMEOUT_SECONDS = 6L
        const val CALL_TIMEOUT_SECONDS = 7L
        const val USER_AGENT_VALUE = "MayaGuideMe/0.1.0 (+https://maya.codebabe.dev)"

        private const val OVERPASS_QUERY_TIMEOUT_SECONDS = 6
        private const val HTTP_TOO_MANY_REQUESTS = 429
        private const val FORM_FIELD_DATA = "data"
        private const val HEADER_USER_AGENT = "User-Agent"

        val DEFAULT_MIRRORS: List<String> = listOf(
            "https://overpass-api.de/api/interpreter",
            "https://overpass.kumi.systems/api/interpreter",
            "https://maps.mail.ru/osm/tools/overpass/api/interpreter"
        )

        fun buildOverpassQuery(
            latitude: Double,
            longitude: Double,
            radiusMeters: Int
        ): String {
            val latStr = String.format(Locale.US, "%.6f", latitude)
            val lonStr = String.format(Locale.US, "%.6f", longitude)
            return "[out:json][timeout:$OVERPASS_QUERY_TIMEOUT_SECONDS];" +
                "(" +
                "nwr[\"amenity\"=\"police\"](around:$radiusMeters,$latStr,$lonStr);" +
                "nwr[\"amenity\"=\"hospital\"][\"emergency\"=\"yes\"](around:$radiusMeters,$latStr,$lonStr);" +
                "nwr[\"amenity\"=\"hospital\"][\"healthcare:speciality\"~\"emergency\"]" +
                "(around:$radiusMeters,$latStr,$lonStr);" +
                "nwr[\"emergency\"=\"emergency_ward_entrance\"](around:$radiusMeters,$latStr,$lonStr);" +
                ");out center tags;"
        }

        fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }
}

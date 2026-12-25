package maya.data.emergency

import java.io.IOException
import java.net.SocketTimeoutException
import java.util.Locale
import kotlin.coroutines.resume
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import maya.domain.emergency.EmergencyDelayProvider
import maya.domain.emergency.EmergencyFetchOutcome
import maya.domain.emergency.EmergencyLookupFailure
import maya.domain.emergency.EmergencyServicesRemoteDataSource
import maya.domain.emergency.NearbyEmergencyServices
import maya.domain.emergency.SpatialCellKey
import maya.domain.logging.GuidanceDiagnosticsLogger
import maya.domain.logging.NoOpGuidanceDiagnosticsLogger
import maya.domain.time.QuotaClock
import maya.data.network.HttpClientFactory
import maya.data.network.HttpClientTimeouts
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
    val maxBackoffMs: Long = OverpassEmergencyServicesDataSource.MAX_BACKOFF_MS,
    val totalBudgetMs: Long = OverpassEmergencyServicesDataSource.TOTAL_BUDGET_MS,
    val perMirrorTimeoutMs: Long = OverpassEmergencyServicesDataSource.PER_MIRROR_TIMEOUT_MS
)

/**
 * Resilient HTTPS OpenStreetMap Overpass [EmergencyServicesRemoteDataSource] (`DEC-013`, `DEC-015`):
 * - Explicit `User-Agent: MayaGuideMe/0.1.0 (+https://maya.codebabe.dev)` header
 * - Bounded Overpass QL header `[out:json][timeout:15][maxsize:16777216]` with `out center;`
 * - Logs HTTP status + JSON `remark` on every response and fails over on Overpass runtime remarks
 * - Ordered mirror failover (`overpass-api.de -> overpass.kumi.systems -> maps.mail.ru`) with
 *   bounded exponential backoff and hard total wall-clock budget cap
 * - In-flight spatial-cell request deduplication preventing duplicate concurrent Overpass hits
 * - `8,000 m` initial pre-cache radius expanding once to `20,000 m` if Police or A&E is absent.
 */
class OverpassEmergencyServicesDataSource(
    private val callFactory: Call.Factory = defaultOkHttpClient(),
    private val config: OverpassDataSourceConfig = OverpassDataSourceConfig(),
    private val clock: QuotaClock = QuotaClock { System.currentTimeMillis() },
    private val delayProvider: EmergencyDelayProvider = EmergencyDelayProvider { delay(it) },
    private val diagnosticsLogger: GuidanceDiagnosticsLogger = NoOpGuidanceDiagnosticsLogger,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : EmergencyServicesRemoteDataSource {

    private val inflightMutex = Mutex()
    private val inflightByCell = mutableMapOf<String, CompletableDeferred<EmergencyFetchOutcome>>()

    override suspend fun fetchNearby(
        latitude: Double,
        longitude: Double
    ): EmergencyFetchOutcome = withContext(ioDispatcher) {
        val dedupeKey = SpatialCellKey.fromCoordinates(latitude, longitude).encoded
        var isOwner = false
        val deferred = inflightMutex.withLock {
            val existing = inflightByCell[dedupeKey]
            if (existing != null) {
                existing
            } else {
                isOwner = true
                CompletableDeferred<EmergencyFetchOutcome>().also { inflightByCell[dedupeKey] = it }
            }
        }
        if (!isOwner) {
            diagnosticsLogger.logStage("overpass_emergency_dedup", "cell=$dedupeKey")
            deferred.await()
        } else {
            executeOwnedFetch(dedupeKey, deferred, latitude, longitude)
        }
    }

    private suspend fun executeOwnedFetch(
        dedupeKey: String,
        deferred: CompletableDeferred<EmergencyFetchOutcome>,
        latitude: Double,
        longitude: Double
    ): EmergencyFetchOutcome {
        var completed = false
        try {
            val outcome = performFetchWithRadiusExpansion(latitude, longitude)
            deferred.complete(outcome)
            completed = true
            return outcome
        } finally {
            if (!completed) {
                deferred.cancel()
            }
            inflightMutex.withLock {
                if (inflightByCell[dedupeKey] === deferred) {
                    inflightByCell.remove(dedupeKey)
                }
            }
        }
    }

    private suspend fun performFetchWithRadiusExpansion(
        latitude: Double,
        longitude: Double
    ): EmergencyFetchOutcome {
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

        return if (needsExpansion && remainingBudgetMs(startedAtMs) > 0L) {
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
        val shift = currentIndex.coerceAtMost(MAX_BACKOFF_SHIFT)
        val backoffDelay = minOf(config.backoffMs * (1L shl shift), config.maxBackoffMs)
        if (hasNextMirror && backoffDelay > 0L && remainingBudgetMs(startedAtMs) > backoffDelay) {
            delayProvider.delayMillis(backoffDelay)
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
            is HttpAttemptResult.Body -> {
                val remark = OverpassEmergencyServicesParser.extractRemark(httpAttempt.rawJson)
                if (remark != null) {
                    diagnosticsLogger.logStage(
                        "overpass_emergency_remark",
                        "status=${httpAttempt.httpStatus};remark=${remark.take(MAX_REMARK_LOG_CHARS)}"
                    )
                }
                OverpassEmergencyServicesParser.parseStrict(
                    rawJson = httpAttempt.rawJson,
                    originLat = params.originLat,
                    originLon = params.originLon,
                    searchRadiusMeters = params.radiusMeters,
                    endpoint = params.endpoint
                )
            }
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
                diagnosticsLogger.logStage("overpass_emergency_http", "status=${res.code}")
                when {
                    res.isSuccessful -> HttpAttemptResult.Body(res.code, res.body.string())
                    res.code == HTTP_TOO_MANY_REQUESTS -> HttpAttemptResult.Failed(
                        EmergencyLookupFailure.HttpRateLimited(res.code, endpoint)
                    )
                    else -> HttpAttemptResult.Failed(
                        EmergencyLookupFailure.HttpServerError(res.code, endpoint)
                    )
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
        data class Body(val httpStatus: Int, val rawJson: String) : HttpAttemptResult
        data class Failed(val failure: EmergencyLookupFailure) : HttpAttemptResult
    }

    companion object {
        const val INITIAL_RADIUS_METERS = 8_000
        const val EXPANDED_RADIUS_METERS = 20_000
        const val DEFAULT_BACKOFF_MS = 400L
        const val MAX_BACKOFF_MS = 2_000L
        const val TOTAL_BUDGET_MS = 45_000L
        const val PER_MIRROR_TIMEOUT_MS = 16_000L
        const val CONNECT_TIMEOUT_SECONDS = 5L
        const val READ_TIMEOUT_SECONDS = 16L
        const val CALL_TIMEOUT_SECONDS = 18L
        const val OVERPASS_QUERY_TIMEOUT_SECONDS = 15
        const val OVERPASS_MAXSIZE_BYTES = 16_777_216
        const val USER_AGENT_VALUE = "MayaGuideMe/0.1.0 (+https://maya.codebabe.dev)"

        private const val HTTP_TOO_MANY_REQUESTS = 429
        private const val MAX_BACKOFF_SHIFT = 4
        private const val MAX_REMARK_LOG_CHARS = 180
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
            return "[out:json][timeout:$OVERPASS_QUERY_TIMEOUT_SECONDS]" +
                "[maxsize:$OVERPASS_MAXSIZE_BYTES];" +
                "(" +
                "nwr[\"amenity\"=\"police\"](around:$radiusMeters,$latStr,$lonStr);" +
                "nwr[\"amenity\"=\"hospital\"][\"emergency\"=\"yes\"](around:$radiusMeters,$latStr,$lonStr);" +
                "nwr[\"amenity\"=\"hospital\"][\"healthcare:speciality\"~\"emergency\"]" +
                "(around:$radiusMeters,$latStr,$lonStr);" +
                "nwr[\"emergency\"=\"emergency_ward_entrance\"](around:$radiusMeters,$latStr,$lonStr);" +
                ");out center;"
        }

        fun defaultOkHttpClient(
            baseClient: OkHttpClient = HttpClientFactory.sharedBaseClient
        ): OkHttpClient = HttpClientFactory.derive(
            timeouts = HttpClientTimeouts(
                connectSeconds = CONNECT_TIMEOUT_SECONDS,
                readSeconds = READ_TIMEOUT_SECONDS,
                callSeconds = CALL_TIMEOUT_SECONDS
            ),
            baseClient = baseClient
        )
    }
}

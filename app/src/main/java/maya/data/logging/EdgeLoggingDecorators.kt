package maya.data.logging

import maya.data.logging.OperationalLogSanitizer.redactSecret
import maya.data.logging.OperationalLogSanitizer.sanitize
import maya.data.reconcile.SpatialEdgeApiClient
import maya.data.reconcile.SpatialEdgeEndpointConfig
import maya.data.reconcile.SpatialReconcileRequestDto
import maya.data.reconcile.SpatialReconcileResponseDto
import maya.domain.edge.AtomicLocationPayload
import maya.domain.edge.SpatialEdgeClient
import maya.domain.location.What3WordsResolver
import maya.domain.model.GuidanceResult
import maya.domain.model.ResolvedLocation
import maya.domain.reconcile.ReconciledFix
import maya.domain.reconcile.SpatialReconciliationRepository
import maya.domain.reconcile.SpatialSnapshot

/**
 * Kotlin `by`-delegation logging decorator for [SpatialEdgeApiClient] (`SpatialEdgeApiService`).
 */
class LoggingSpatialEdgeApiService(
    private val delegate: SpatialEdgeApiClient,
    private val log: OperationalLogSink = DefaultLogcatSink
) : SpatialEdgeApiClient by delegate {

    override suspend fun reconcile(
        endpoint: SpatialEdgeEndpointConfig,
        requestDto: SpatialReconcileRequestDto
    ): SpatialReconcileResponseDto {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "SpatialEdgeApiService.reconcile(" +
                "endpoint=${sanitize(endpoint)}, requestDto=${sanitize(requestDto)})"
        )
        return delegate.reconcile(endpoint, requestDto)
    }

    override suspend fun warmUp(baseUrl: String): Boolean {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "SpatialEdgeApiService.warmUp(baseUrl=${sanitize(baseUrl)})"
        )
        return delegate.warmUp(baseUrl)
    }
}

/**
 * Kotlin `by`-delegation logging decorator for [SpatialReconciliationRepository].
 */
class LoggingSpatialReconciliationRepository(
    private val delegate: SpatialReconciliationRepository,
    private val log: OperationalLogSink = DefaultLogcatSink
) : SpatialReconciliationRepository by delegate {

    override suspend fun reconcile(snapshot: SpatialSnapshot): Result<ReconciledFix> {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "SpatialReconciliationRepository.reconcile(snapshot=${sanitize(snapshot)})"
        )
        return delegate.reconcile(snapshot)
    }

    override suspend fun warmUp(): Boolean {
        log(MAYA_OPERATIONAL_LOG_TAG, "SpatialReconciliationRepository.warmUp()")
        return delegate.warmUp()
    }
}

/**
 * Kotlin `by`-delegation logging decorator for [SpatialEdgeClient]
 * (e.g., `HttpSpatialEdgeClient` or `LocalGpsAnchoredEdgeClient`).
 */
class LoggingSpatialEdgeClient(
    private val delegate: SpatialEdgeClient,
    private val componentName: String = "HttpSpatialEdgeClient",
    private val log: OperationalLogSink = DefaultLogcatSink
) : SpatialEdgeClient by delegate {

    override suspend fun resolveLocation(
        payload: AtomicLocationPayload,
        geminiApiKey: String?,
        what3wordsApiKey: String?,
        consentGranted: Boolean
    ): GuidanceResult<ResolvedLocation> {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "$componentName.resolveLocation(" +
                "payload=${sanitize(payload)}, " +
                "geminiApiKey=${redactSecret(geminiApiKey)}, " +
                "what3wordsApiKey=${redactSecret(what3wordsApiKey)}, " +
                "consentGranted=$consentGranted)"
        )
        return delegate.resolveLocation(payload, geminiApiKey, what3wordsApiKey, consentGranted)
    }
}

/**
 * Kotlin `by`-delegation logging decorator for [What3WordsResolver] (`HttpWhat3WordsResolver`).
 */
class LoggingWhat3WordsResolver(
    private val delegate: What3WordsResolver,
    private val log: OperationalLogSink = DefaultLogcatSink
) : What3WordsResolver by delegate {

    override suspend fun resolveThreeWords(
        latitude: Double,
        longitude: Double,
        apiKey: String
    ): String? {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "HttpWhat3WordsResolver.resolveThreeWords(" +
                "latitude=$latitude, longitude=$longitude, apiKey=${redactSecret(apiKey)})"
        )
        return delegate.resolveThreeWords(latitude, longitude, apiKey)
    }
}

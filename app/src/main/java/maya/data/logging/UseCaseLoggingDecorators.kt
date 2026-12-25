package maya.data.logging

import kotlinx.coroutines.flow.Flow
import maya.data.logging.OperationalLogSanitizer.redactSecret
import maya.data.logging.OperationalLogSanitizer.sanitize
import maya.domain.emergency.EmergencyPoiContactDetails
import maya.domain.emergency.EmergencyServicePlace
import maya.domain.emergency.EmergencyServicesResult
import maya.domain.emergency.NearbyEmergencyServices
import maya.domain.image.EncodedSpatialImage
import maya.domain.model.GuidanceResult
import maya.domain.model.ResolvedLocation
import maya.domain.reconcile.ReconciledFix
import maya.domain.usecase.LoadNearbyEmergencyServicesInteractor
import maya.domain.usecase.ReconcileInput
import maya.domain.usecase.ReconcileLocationInteractor
import maya.domain.usecase.ResolveEmergencyPoiDetailsInteractor
import maya.domain.usecase.ResolveGuidanceLocationInteractor

/**
 * Kotlin `by`-delegation logging decorator for [ReconcileLocationInteractor]
 * (`ReconcileLocationUseCase`).
 */
class LoggingReconcileLocationUseCase(
    private val delegate: ReconcileLocationInteractor,
    private val log: OperationalLogSink = DefaultLogcatSink
) : ReconcileLocationInteractor by delegate {

    override suspend fun warmUp(consentGranted: Boolean): Boolean {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "ReconcileLocationUseCase.warmUp(consentGranted=$consentGranted)"
        )
        return delegate.warmUp(consentGranted)
    }

    override suspend fun execute(input: ReconcileInput): GuidanceResult<ReconciledFix> {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "ReconcileLocationUseCase.execute(input=${sanitize(input)})"
        )
        return delegate.execute(input)
    }
}

/**
 * Kotlin `by`-delegation logging decorator for [ResolveGuidanceLocationInteractor]
 * (`ResolveGuidanceLocationUseCase`). Delegates [diagnosticsLogger] automatically via `by`.
 */
class LoggingResolveGuidanceLocationUseCase(
    private val delegate: ResolveGuidanceLocationInteractor,
    private val log: OperationalLogSink = DefaultLogcatSink
) : ResolveGuidanceLocationInteractor by delegate {

    override suspend fun acquireGpsAnchor(
        consentGranted: Boolean
    ): GuidanceResult<ResolvedLocation> {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "ResolveGuidanceLocationUseCase.acquireGpsAnchor(consentGranted=$consentGranted)"
        )
        return delegate.acquireGpsAnchor(consentGranted)
    }

    override suspend fun execute(
        image: EncodedSpatialImage,
        consentGranted: Boolean,
        geminiApiKey: String?,
        what3wordsApiKey: String?,
        onGpsAnchored: (ResolvedLocation) -> Unit
    ): GuidanceResult<ResolvedLocation> {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "ResolveGuidanceLocationUseCase.execute(" +
                "image=${sanitize(image)}, consentGranted=$consentGranted, " +
                "geminiApiKey=${redactSecret(geminiApiKey)}, " +
                "what3wordsApiKey=${redactSecret(what3wordsApiKey)})"
        )
        return delegate.execute(
            image = image,
            consentGranted = consentGranted,
            geminiApiKey = geminiApiKey,
            what3wordsApiKey = what3wordsApiKey,
            onGpsAnchored = onGpsAnchored
        )
    }
}

/**
 * Kotlin `by`-delegation logging decorator for [LoadNearbyEmergencyServicesInteractor]
 * (`LoadNearbyEmergencyServicesUseCase`).
 */
class LoggingLoadNearbyEmergencyServicesUseCase(
    private val delegate: LoadNearbyEmergencyServicesInteractor,
    private val log: OperationalLogSink = DefaultLogcatSink
) : LoadNearbyEmergencyServicesInteractor by delegate {

    override fun peekCachedForImmediateRender(
        latitude: Double?,
        longitude: Double?
    ): NearbyEmergencyServices? {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "LoadNearbyEmergencyServicesUseCase.peekCachedForImmediateRender(" +
                "latitude=$latitude, longitude=$longitude)"
        )
        return delegate.peekCachedForImmediateRender(latitude, longitude)
    }

    override suspend fun preCache(
        latitude: Double?,
        longitude: Double?
    ): EmergencyServicesResult {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "LoadNearbyEmergencyServicesUseCase.preCache(latitude=$latitude, longitude=$longitude)"
        )
        return delegate.preCache(latitude, longitude)
    }

    override suspend fun execute(
        latitude: Double?,
        longitude: Double?,
        forceRefresh: Boolean
    ): EmergencyServicesResult {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "LoadNearbyEmergencyServicesUseCase.execute(" +
                "latitude=$latitude, longitude=$longitude, forceRefresh=$forceRefresh)"
        )
        return delegate.execute(latitude, longitude, forceRefresh)
    }
}

/**
 * Kotlin `by`-delegation logging decorator for [ResolveEmergencyPoiDetailsInteractor]
 * (`ResolveEmergencyPoiDetailsUseCase`).
 */
class LoggingResolveEmergencyPoiDetailsUseCase(
    private val delegate: ResolveEmergencyPoiDetailsInteractor,
    private val log: OperationalLogSink = DefaultLogcatSink
) : ResolveEmergencyPoiDetailsInteractor by delegate {

    override fun resolveAsFlow(
        poi: EmergencyServicePlace,
        osmTags: Map<String, String>
    ): Flow<EmergencyPoiContactDetails> {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "ResolveEmergencyPoiDetailsUseCase.resolveAsFlow(" +
                "poi=${sanitize(poi)}, osmTags=${sanitize(osmTags)})"
        )
        return delegate.resolveAsFlow(poi, osmTags)
    }

    override suspend fun resolve(
        poi: EmergencyServicePlace,
        osmTags: Map<String, String>
    ): EmergencyPoiContactDetails {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "ResolveEmergencyPoiDetailsUseCase.resolve(" +
                "poi=${sanitize(poi)}, osmTags=${sanitize(osmTags)})"
        )
        return delegate.resolve(poi, osmTags)
    }
}

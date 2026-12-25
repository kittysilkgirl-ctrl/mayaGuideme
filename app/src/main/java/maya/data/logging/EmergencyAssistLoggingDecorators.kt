package maya.data.logging

import maya.data.logging.OperationalLogSanitizer.sanitize
import maya.domain.emergency.EmergencyPlaceDetailsEnricher
import maya.domain.emergency.EmergencyPoiSecondaryLookupPort
import maya.domain.emergency.EmergencyPoiSecondaryLookupResult
import maya.domain.emergency.EmergencyRoute
import maya.domain.emergency.EmergencyRouteRepository
import maya.domain.emergency.EmergencyServicePlace
import maya.domain.emergency.EmergencyTravelMode

/**
 * Kotlin `by`-delegation logging decorator for [EmergencyRouteRepository]
 * (`OsrmEmergencyRouteRepository`).
 */
class LoggingEmergencyRouteRepository(
    private val delegate: EmergencyRouteRepository,
    private val log: OperationalLogSink = DefaultLogcatSink
) : EmergencyRouteRepository by delegate {

    override suspend fun buildRoute(
        originLat: Double,
        originLon: Double,
        destination: EmergencyServicePlace
    ): EmergencyRoute {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "OsrmEmergencyRouteRepository.buildRoute(" +
                "originLat=$originLat, originLon=$originLon, destination=${sanitize(destination)})"
        )
        return delegate.buildRoute(originLat, originLon, destination)
    }

    override suspend fun buildRoute(
        originLat: Double,
        originLon: Double,
        destination: EmergencyServicePlace,
        travelMode: EmergencyTravelMode
    ): EmergencyRoute {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "OsrmEmergencyRouteRepository.buildRoute(" +
                "originLat=$originLat, originLon=$originLon, " +
                "destination=${sanitize(destination)}, travelMode=$travelMode)"
        )
        return delegate.buildRoute(originLat, originLon, destination, travelMode)
    }
}

/**
 * Kotlin `by`-delegation logging decorator for [EmergencyPlaceDetailsEnricher]
 * (`WebEmergencyPlaceDetailsEnricher`).
 */
class LoggingEmergencyPlaceDetailsEnricher(
    private val delegate: EmergencyPlaceDetailsEnricher,
    private val log: OperationalLogSink = DefaultLogcatSink
) : EmergencyPlaceDetailsEnricher by delegate {

    override suspend fun enrichIfNeeded(place: EmergencyServicePlace): EmergencyServicePlace {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "WebEmergencyPlaceDetailsEnricher.enrichIfNeeded(place=${sanitize(place)})"
        )
        return delegate.enrichIfNeeded(place)
    }
}

/**
 * Kotlin `by`-delegation logging decorator for [EmergencyPoiSecondaryLookupPort]
 * (`WebEmergencyPlaceDetailsEnricher`).
 */
class LoggingEmergencyPoiSecondaryLookupPort(
    private val delegate: EmergencyPoiSecondaryLookupPort,
    private val log: OperationalLogSink = DefaultLogcatSink
) : EmergencyPoiSecondaryLookupPort by delegate {

    override suspend fun lookupAddressAndCountry(
        poi: EmergencyServicePlace
    ): EmergencyPoiSecondaryLookupResult {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "EmergencyPoiSecondaryLookupPort.lookupAddressAndCountry(poi=${sanitize(poi)})"
        )
        return delegate.lookupAddressAndCountry(poi)
    }

    override suspend fun lookupPhone(poi: EmergencyServicePlace): String? {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "EmergencyPoiSecondaryLookupPort.lookupPhone(poi=${sanitize(poi)})"
        )
        return delegate.lookupPhone(poi)
    }
}

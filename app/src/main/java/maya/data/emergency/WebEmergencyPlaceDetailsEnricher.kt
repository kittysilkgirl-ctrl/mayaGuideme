package maya.data.emergency

import java.io.IOException
import java.util.Locale
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import maya.domain.emergency.EmergencyPlaceDetailsEnricher
import maya.domain.emergency.EmergencyPoiSecondaryLookupPort
import maya.domain.emergency.EmergencyPoiSecondaryLookupResult
import maya.domain.emergency.EmergencyServicePlace
import maya.domain.emergency.EmergencyServiceType
import maya.domain.location.NetworkConnectivityProvider
import maya.domain.logging.GuidanceDiagnosticsLogger
import maya.domain.logging.NoOpGuidanceDiagnosticsLogger
import maya.data.network.HttpClientFactory
import maya.data.network.HttpClientTimeouts
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Endpoint URLs for [WebEmergencyPlaceDetailsEnricher] keeping constructor arity compact.
 */
data class PlaceEnrichmentEndpoints(
    val nominatimReverseUrl: String = WebEmergencyPlaceDetailsEnricher.DEFAULT_NOMINATIM_URL,
    val overpassUrl: String = OverpassEmergencyServicesDataSource.DEFAULT_MIRRORS.first(),
    val wikidataBaseUrl: String = WebEmergencyPlaceDetailsEnricher.DEFAULT_WIKIDATA_BASE_URL
)

/**
 * Web-gated, zero-API-key [EmergencyPlaceDetailsEnricher] and [EmergencyPoiSecondaryLookupPort]
 * that fills missing street address and non-emergency switchboard phone numbers when an internet
 * connection is available:
 * 1. OpenStreetMap Nominatim reverse-geocode (`addressdetails=1&extratags=1`) for street/postcode,
 *    ISO `country_code`, and campus `phone`/`wikidata` extratags.
 * 2. Focused 350 m Overpass campus tag lookup if the picked A&E/Police pin (e.g., an
 *    `emergency_ward_entrance` node) lacked the enclosing hospital's phone or Wikidata QID.
 * 3. Wikidata `P1329` (official switchboard phone) / `P6375` (street address) lookup if a QID
 *    was discovered and phone is still missing.
 */
class WebEmergencyPlaceDetailsEnricher(
    private val networkConnectivityProvider: NetworkConnectivityProvider,
    private val callFactory: Call.Factory = defaultOkHttpClient(),
    private val endpoints: PlaceEnrichmentEndpoints = PlaceEnrichmentEndpoints(),
    private val diagnosticsLogger: GuidanceDiagnosticsLogger = NoOpGuidanceDiagnosticsLogger,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : EmergencyPlaceDetailsEnricher, EmergencyPoiSecondaryLookupPort {

    override suspend fun enrichIfNeeded(
        place: EmergencyServicePlace
    ): EmergencyServicePlace {
        val alreadyComplete = !place.address.isNullOrBlank() && !place.phoneNumber.isNullOrBlank()
        return if (alreadyComplete || !networkConnectivityProvider.isOnline()) {
            place
        } else {
            withContext(ioDispatcher) { performWebEnrichment(place) }
        }
    }

    override suspend fun lookupAddressAndCountry(
        poi: EmergencyServicePlace
    ): EmergencyPoiSecondaryLookupResult = if (!networkConnectivityProvider.isOnline()) {
        EmergencyPoiSecondaryLookupResult()
    } else {
        withContext(ioDispatcher) {
            val nominatim = fetchNominatim(poi.latitude, poi.longitude)
            EmergencyPoiSecondaryLookupResult(
                address = nominatim?.address,
                phoneNumber = nominatim?.phoneNumber,
                countryCode = nominatim?.countryCode
            )
        }
    }

    override suspend fun lookupPhone(poi: EmergencyServicePlace): String? =
        if (!networkConnectivityProvider.isOnline()) {
            null
        } else {
            withContext(ioDispatcher) {
                val campus = fetchCampusTags(poi)
                campus?.phoneNumber ?: campus?.wikidataId?.let { qid ->
                    fetchWikidata(qid)?.phoneNumber
                }
            }
        }

    private suspend fun performWebEnrichment(place: EmergencyServicePlace): EmergencyServicePlace {
        val nominatim = fetchNominatim(place.latitude, place.longitude)
        var draft = EnrichmentDraft(
            address = place.address,
            phone = place.phoneNumber,
            wikidataId = null
        ).merge(nominatim?.address, nominatim?.phoneNumber, nominatim?.wikidataId)

        if (draft.isIncomplete) {
            val campus = fetchCampusTags(place)
            draft = draft.merge(campus?.address, campus?.phoneNumber, campus?.wikidataId)
        }
        val qid = draft.wikidataId
        if (draft.isIncomplete && qid != null) {
            val wikidata = fetchWikidata(qid)
            draft = draft.merge(wikidata?.address, wikidata?.phoneNumber, null)
        }

        val resolvedPhoneAndLabel = resolvePhoneAndLabel(place.type, draft.phone, nominatim?.countryCode)
        return place.copy(
            address = draft.address,
            phoneNumber = resolvedPhoneAndLabel.first,
            phoneLabel = resolvedPhoneAndLabel.second ?: place.phoneLabel
        )
    }

    private data class EnrichmentDraft(
        val address: String?,
        val phone: String?,
        val wikidataId: String?
    ) {
        val isIncomplete: Boolean
            get() = address == null || phone == null

        fun merge(
            nextAddress: String?,
            nextPhone: String?,
            nextWikidataId: String?
        ): EnrichmentDraft = EnrichmentDraft(
            address = address ?: nextAddress,
            phone = phone ?: nextPhone,
            wikidataId = wikidataId ?: nextWikidataId
        )
    }

    private fun resolvePhoneAndLabel(
        type: EmergencyServiceType,
        directPhone: String?,
        countryCode: String?
    ): Pair<String?, String?> = when {
        directPhone != null -> directPhone to if (type == EmergencyServiceType.POLICE) {
            LABEL_POLICE_DIRECT
        } else {
            LABEL_HOSPITAL_SWITCHBOARD
        }
        countryCode == UK_COUNTRY_CODE && type == EmergencyServiceType.ACCIDENT_AND_EMERGENCY ->
            UK_NHS_NON_EMERGENCY to LABEL_UK_NHS_111
        countryCode == UK_COUNTRY_CODE && type == EmergencyServiceType.POLICE ->
            UK_POLICE_NON_EMERGENCY to LABEL_UK_POLICE_101
        else -> null to null
    }

    private suspend fun fetchNominatim(lat: Double, lon: Double): NominatimEnrichment? {
        val latStr = String.format(Locale.US, "%.6f", lat)
        val lonStr = String.format(Locale.US, "%.6f", lon)
        val base = endpoints.nominatimReverseUrl
        val url = "$base?format=jsonv2&lat=$latStr&lon=$lonStr&addressdetails=1&extratags=1&zoom=18"
        val request = Request.Builder()
            .url(url)
            .header(HEADER_USER_AGENT, OverpassEmergencyServicesDataSource.USER_AGENT_VALUE)
            .header(HEADER_ACCEPT, MIME_JSON)
            .get()
            .build()
        val body = executeRequest(request) ?: return null
        return WebEmergencyPlaceDetailsParser.parseNominatim(body)
    }

    private suspend fun fetchCampusTags(place: EmergencyServicePlace): CampusEnrichment? {
        val latStr = String.format(Locale.US, "%.6f", place.latitude)
        val lonStr = String.format(Locale.US, "%.6f", place.longitude)
        val amenity = if (place.type == EmergencyServiceType.POLICE) "police" else "hospital"
        val query = "[out:json][timeout:$OVERPASS_TIMEOUT_SECONDS];" +
            "nwr[\"amenity\"=\"$amenity\"](around:$CAMPUS_RADIUS_METERS,$latStr,$lonStr);" +
            "out tags;"
        val request = Request.Builder()
            .url(endpoints.overpassUrl)
            .header(HEADER_USER_AGENT, OverpassEmergencyServicesDataSource.USER_AGENT_VALUE)
            .post(FormBody.Builder().add("data", query).build())
            .build()
        val body = executeRequest(request) ?: return null
        return WebEmergencyPlaceDetailsParser.parseCampusOverpass(body)
    }

    private suspend fun fetchWikidata(qid: String): WikidataEnrichment? {
        val url = "${endpoints.wikidataBaseUrl.trimEnd('/')}/$qid.json"
        val request = Request.Builder()
            .url(url)
            .header(HEADER_USER_AGENT, OverpassEmergencyServicesDataSource.USER_AGENT_VALUE)
            .header(HEADER_ACCEPT, MIME_JSON)
            .get()
            .build()
        val body = executeRequest(request) ?: return null
        return WebEmergencyPlaceDetailsParser.parseWikidata(body, qid)
    }

    private suspend fun executeRequest(request: Request): String? =
        withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
            enqueueAndRead(callFactory.newCall(request))
        }

    private suspend fun enqueueAndRead(call: Call): String? =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        diagnosticsLogger.logStage("emergency_enrich_failed", "reason=${e::class.simpleName}")
                        if (continuation.isActive) continuation.resume(null)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val text = try {
                            response.use { res -> if (res.isSuccessful) res.body.string() else null }
                        } catch (_: IOException) {
                            null
                        }
                        if (continuation.isActive) continuation.resume(text)
                    }
                }
            )
        }

    companion object {
        const val DEFAULT_NOMINATIM_URL = "https://nominatim.openstreetmap.org/reverse"
        const val DEFAULT_WIKIDATA_BASE_URL = "https://www.wikidata.org/wiki/Special:EntityData"
        const val LABEL_HOSPITAL_SWITCHBOARD = "Non-emergency hospital switchboard"
        const val LABEL_POLICE_DIRECT = "Non-emergency station phone"
        const val LABEL_UK_NHS_111 = "NHS 111 non-emergency (switchboard not listed)"
        const val LABEL_UK_POLICE_101 = "UK Police non-emergency"

        private const val UK_COUNTRY_CODE = "gb"
        private const val UK_NHS_NON_EMERGENCY = "111"
        private const val UK_POLICE_NON_EMERGENCY = "101"
        private const val CAMPUS_RADIUS_METERS = 350
        private const val OVERPASS_TIMEOUT_SECONDS = 4
        private const val REQUEST_TIMEOUT_MS = 4_500L
        private const val HTTP_TIMEOUT_SECONDS = 4L
        private const val HEADER_USER_AGENT = "User-Agent"
        private const val HEADER_ACCEPT = "Accept"
        private const val MIME_JSON = "application/json"

        fun defaultOkHttpClient(
            baseClient: OkHttpClient = HttpClientFactory.sharedBaseClient
        ): OkHttpClient = HttpClientFactory.derive(
            timeouts = HttpClientTimeouts(
                connectSeconds = HTTP_TIMEOUT_SECONDS,
                readSeconds = HTTP_TIMEOUT_SECONDS,
                callSeconds = HTTP_TIMEOUT_SECONDS + 1L
            ),
            baseClient = baseClient
        )
    }
}

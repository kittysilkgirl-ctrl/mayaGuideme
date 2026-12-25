package maya.data.emergency

import maya.data.json.JsonVal
import maya.data.json.MinimalJson
import maya.data.json.asArr
import maya.data.json.asDouble
import maya.data.json.asString
import maya.data.json.get
import maya.domain.emergency.EmergencyFetchOutcome
import maya.domain.emergency.EmergencyLookupFailure
import maya.domain.emergency.EmergencyPoiDataSourceType
import maya.domain.emergency.EmergencyServicePlace
import maya.domain.emergency.EmergencyServiceType
import maya.domain.emergency.NearbyEmergencyServices
import maya.domain.model.TelemetryValidators
import maya.domain.spatial.GeodesicBoundingBoxCalculator

/**
 * Pure-Kotlin parser turning OpenStreetMap Overpass JSON (`out center tags;`) into the single
 * nearest Police Station and nearest A&E (prioritising `emergency=yes` / emergency speciality
 * hospitals with a nearest general hospital fallback).
 *
 * Individual malformed elements missing coordinates or tags are skipped without failing the batch,
 * while root-level JSON syntax/schema errors map to [EmergencyLookupFailure.ParseFailure].
 */
internal object OverpassEmergencyServicesParser {

    private const val DEFAULT_POLICE_NAME = "Police Station"
    private const val DEFAULT_AE_NAME = "Hospital / A&E"
    private val RETRYABLE_REMARK_TOKENS = listOf(
        "runtime error",
        "timed out",
        "timeout",
        "out of memory",
        "maxsize",
        "too busy",
        "rate limit",
        "quota"
    )

    fun extractRemark(rawJson: String): String? {
        val root = try {
            MinimalJson.parse(rawJson) as? JsonVal.Obj
        } catch (_: IllegalArgumentException) {
            null
        }
        return root?.get("remark").asString()?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun parseStrict(
        rawJson: String,
        originLat: Double,
        originLon: Double,
        searchRadiusMeters: Int,
        endpoint: String = "overpass"
    ): EmergencyFetchOutcome {
        val root = try {
            MinimalJson.parse(rawJson) as? JsonVal.Obj
        } catch (parseError: IllegalArgumentException) {
            return EmergencyFetchOutcome.Failure(
                EmergencyLookupFailure.ParseFailure(parseError.message ?: "Invalid Overpass JSON")
            )
        }
        val elements = root?.get("elements").asArr()
        val remark = root?.get("remark").asString()?.trim()?.takeIf { it.isNotEmpty() }
        val isRetryableRemark = remark != null && RETRYABLE_REMARK_TOKENS.any { token ->
            remark.lowercase().contains(token)
        }
        return when {
            elements == null -> EmergencyFetchOutcome.Failure(
                EmergencyLookupFailure.ParseFailure("Missing Overpass 'elements' array")
            )
            remark != null && (elements.isEmpty() || isRetryableRemark) ->
                EmergencyFetchOutcome.Failure(
                    EmergencyLookupFailure.OverpassRemarkError(remark = remark, endpoint = endpoint)
                )
            else -> EmergencyFetchOutcome.Success(
                parseElements(elements, originLat, originLon, searchRadiusMeters)
            )
        }
    }

    fun parse(
        rawJson: String,
        originLat: Double,
        originLon: Double,
        searchRadiusMeters: Int
    ): NearbyEmergencyServices {
        val elements = MinimalJson.parse(rawJson)["elements"].asArr().orEmpty()
        return parseElements(elements, originLat, originLon, searchRadiusMeters)
    }

    private fun parseElements(
        elements: List<JsonVal>,
        originLat: Double,
        originLon: Double,
        searchRadiusMeters: Int
    ): NearbyEmergencyServices {
        val policeCandidates = mutableListOf<EmergencyServicePlace>()
        val confirmedAeCandidates = mutableListOf<EmergencyServicePlace>()
        val hospitalFallbacks = mutableListOf<EmergencyServicePlace>()

        val parsedElements = elements
            .asSequence()
            .mapNotNull { it as? JsonVal.Obj }
            .mapNotNull { parseElement(it, originLat, originLon) }

        for (candidate in parsedElements) {
            when {
                candidate.type == EmergencyServiceType.POLICE -> policeCandidates += candidate
                candidate.hasConfirmedAeDepartment -> confirmedAeCandidates += candidate
                else -> hospitalFallbacks += candidate
            }
        }

        val nearestPolice = policeCandidates.minByOrNull { it.distanceMeters }
        val nearestAe = confirmedAeCandidates.minByOrNull { it.distanceMeters }
            ?: hospitalFallbacks.minByOrNull { it.distanceMeters }

        return NearbyEmergencyServices(
            policeStation = nearestPolice,
            accidentAndEmergency = nearestAe,
            searchRadiusMeters = searchRadiusMeters,
            source = EmergencyPoiDataSourceType.LIVE
        )
    }

    private fun parseElement(
        element: JsonVal.Obj,
        originLat: Double,
        originLon: Double
    ): EmergencyServicePlace? {
        val tags = element["tags"] as? JsonVal.Obj
        val coords = extractCoordinates(element)
        val classification = tags?.let(::classifyElement)

        return if (tags != null && coords != null && classification != null) {
            val (type, confirmedAe) = classification
            val (lat, lon) = coords
            val distance = GeodesicBoundingBoxCalculator.geodesicDistanceMeters(
                lat1 = originLat,
                lon1 = originLon,
                lat2 = lat,
                lon2 = lon
            )
            val fallbackName = if (type == EmergencyServiceType.POLICE) {
                DEFAULT_POLICE_NAME
            } else {
                DEFAULT_AE_NAME
            }
            val osmType = element["type"].asString().orEmpty().ifBlank { "node" }
            val osmId = (element["id"] as? JsonVal.Num)?.raw ?: "${lat}_$lon"
            EmergencyServicePlace(
                id = "$osmType/$osmId",
                type = type,
                name = firstNonBlank(tags["name"].asString(), tags["operator"].asString()) ?: fallbackName,
                latitude = lat,
                longitude = lon,
                distanceMeters = distance,
                address = buildAddress(tags),
                phoneNumber = extractPhone(tags),
                hasConfirmedAeDepartment = confirmedAe
            )
        } else {
            null
        }
    }

    private fun extractCoordinates(element: JsonVal.Obj): Pair<Double, Double>? {
        val center = element["center"] as? JsonVal.Obj
        val lat = element["lat"].asDouble() ?: center?.get("lat").asDouble()
        val lon = element["lon"].asDouble() ?: center?.get("lon").asDouble()
        return if (lat != null && lon != null && TelemetryValidators.areValidCoordinates(lat, lon)) {
            lat to lon
        } else {
            null
        }
    }

    private fun classifyElement(tags: JsonVal.Obj): Pair<EmergencyServiceType, Boolean>? {
        val amenity = tags["amenity"].asString()?.lowercase()
        val healthcare = tags["healthcare"].asString()?.lowercase()
        val emergency = tags["emergency"].asString()?.lowercase()
        val speciality = tags["healthcare:speciality"].asString()?.lowercase().orEmpty()
        val isHospital = amenity == "hospital" || healthcare == "hospital"
        val isConfirmedAe = emergency == "emergency_ward_entrance" ||
            (isHospital && (emergency == "yes" || speciality.contains("emergency")))

        return when {
            amenity == "police" -> EmergencyServiceType.POLICE to false
            isConfirmedAe -> EmergencyServiceType.ACCIDENT_AND_EMERGENCY to true
            isHospital -> EmergencyServiceType.ACCIDENT_AND_EMERGENCY to false
            else -> null
        }
    }

    private fun buildAddress(tags: JsonVal.Obj): String? {
        val explicitFull = tags["addr:full"].asString()?.trim()?.takeIf { it.isNotEmpty() }
        val streetLine = listOfNotNull(
            tags["addr:housename"].asString()?.trim()?.takeIf { it.isNotEmpty() },
            tags["addr:housenumber"].asString()?.trim()?.takeIf { it.isNotEmpty() },
            tags["addr:street"].asString()?.trim()?.takeIf { it.isNotEmpty() }
        ).joinToString(" ").takeIf { it.isNotBlank() }

        val locality = firstNonBlank(
            tags["addr:city"].asString(),
            tags["addr:town"].asString(),
            tags["addr:village"].asString()
        )
        val assembled = listOfNotNull(
            streetLine,
            tags["addr:suburb"].asString()?.trim()?.takeIf { it.isNotEmpty() },
            locality,
            tags["addr:postcode"].asString()?.trim()?.takeIf { it.isNotEmpty() }
        ).distinct().joinToString(", ").takeIf { it.isNotBlank() }

        return explicitFull ?: assembled
    }

    private fun extractPhone(tags: JsonVal.Obj): String? = listOf(
        tags["phone"].asString(),
        tags["contact:phone"].asString(),
        tags["operator:phone"].asString(),
        tags["emergency:phone"].asString(),
        tags["phone:emergency"].asString()
    ).firstNotNullOfOrNull { raw ->
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() }
        val digitsOnly = trimmed?.filter { it.isDigit() }
        if (trimmed != null && digitsOnly !in EMERGENCY_SHORTCODES) trimmed else null
    }

    private fun firstNonBlank(vararg values: String?): String? =
        values.firstNotNullOfOrNull { it?.trim()?.takeIf(String::isNotEmpty) }

    private val EMERGENCY_SHORTCODES = setOf("999", "112", "911")
}

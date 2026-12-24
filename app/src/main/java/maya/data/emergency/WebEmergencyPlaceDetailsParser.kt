package maya.data.emergency

import maya.data.json.JsonVal
import maya.data.json.MinimalJson
import maya.data.json.asArr
import maya.data.json.asString
import maya.data.json.get

/**
 * Parsed reverse-geocode and extratag fields from OpenStreetMap Nominatim (`format=jsonv2`).
 */
internal data class NominatimEnrichment(
    val address: String?,
    val phoneNumber: String?,
    val wikidataId: String?,
    val countryCode: String?
)

/**
 * Parsed enclosing-campus tags from a focused Overpass radius lookup.
 */
internal data class CampusEnrichment(
    val address: String?,
    val phoneNumber: String?,
    val wikidataId: String?
)

/**
 * Parsed official switchboard phone (`P1329`) and street address (`P6375`) from Wikidata JSON.
 */
internal data class WikidataEnrichment(
    val phoneNumber: String?,
    val address: String?
)

/**
 * Pure-Kotlin JSON parsers for Nominatim, Overpass campus fallback, and Wikidata entity enrichment.
 */
internal object WebEmergencyPlaceDetailsParser {

    private val EMERGENCY_SHORTCODES = setOf("999", "112", "911")
    private val WIKIDATA_QID_REGEX = Regex("^Q\\d+$")

    fun parseNominatim(rawJson: String): NominatimEnrichment? {
        val root = parseObjOrNull(rawJson) ?: return null
        val addressObj = root["address"] as? JsonVal.Obj
        val extratags = root["extratags"] as? JsonVal.Obj

        val streetLine = listOfNotNull(
            addressObj?.get("house_number").asString()?.trim()?.takeIf { it.isNotEmpty() },
            firstNonBlank(
                addressObj?.get("road").asString(),
                addressObj?.get("pedestrian").asString(),
                addressObj?.get("footway").asString()
            )
        ).joinToString(" ").takeIf { it.isNotBlank() }

        val locality = firstNonBlank(
            addressObj?.get("city").asString(),
            addressObj?.get("town").asString(),
            addressObj?.get("village").asString(),
            addressObj?.get("county").asString()
        )
        val assembledAddress = listOfNotNull(
            streetLine,
            firstNonBlank(
                addressObj?.get("suburb").asString(),
                addressObj?.get("neighbourhood").asString()
            ),
            locality,
            addressObj?.get("postcode").asString()?.trim()?.takeIf { it.isNotEmpty() }
        ).distinct().joinToString(", ").takeIf { it.isNotBlank() }

        val finalAddress = assembledAddress
            ?: root["display_name"].asString()?.trim()?.takeIf { it.isNotEmpty() }

        val phone = extractNonEmergencyPhone(
            extratags?.get("phone").asString(),
            extratags?.get("contact:phone").asString(),
            extratags?.get("operator:phone").asString()
        )
        val wikidataId = sanitizeWikidataId(extratags?.get("wikidata").asString())
        val countryCode = addressObj?.get("country_code").asString()?.lowercase()?.trim()

        return NominatimEnrichment(
            address = finalAddress,
            phoneNumber = phone,
            wikidataId = wikidataId,
            countryCode = countryCode
        )
    }

    fun parseCampusOverpass(rawJson: String): CampusEnrichment {
        val elements = parseObjOrNull(rawJson)?.get("elements").asArr().orEmpty()
        var bestAddress: String? = null
        var bestPhone: String? = null
        var bestWikidata: String? = null

        for (item in elements) {
            val tags = (item as? JsonVal.Obj)?.get("tags") as? JsonVal.Obj ?: continue
            if (bestPhone == null) {
                bestPhone = extractNonEmergencyPhone(
                    tags["phone"].asString(),
                    tags["contact:phone"].asString(),
                    tags["operator:phone"].asString()
                )
            }
            if (bestAddress == null) {
                bestAddress = buildOsmTagAddress(tags)
            }
            if (bestWikidata == null) {
                bestWikidata = sanitizeWikidataId(tags["wikidata"].asString())
            }
        }

        return CampusEnrichment(
            address = bestAddress,
            phoneNumber = bestPhone,
            wikidataId = bestWikidata
        )
    }

    fun parseWikidata(rawJson: String, qid: String): WikidataEnrichment? {
        val entities = parseObjOrNull(rawJson)?.get("entities") as? JsonVal.Obj
        val entity = entities?.get(qid) as? JsonVal.Obj
        val claims = entity?.get("claims") as? JsonVal.Obj ?: return null

        val phoneClaim = claims["P1329"].asArr()?.firstOrNull() as? JsonVal.Obj
        val phoneRaw = ((phoneClaim?.get("mainsnak") as? JsonVal.Obj)
            ?.get("datavalue") as? JsonVal.Obj)
            ?.get("value").asString()
        val phone = extractNonEmergencyPhone(phoneRaw)

        val addrClaim = claims["P6375"].asArr()?.firstOrNull() as? JsonVal.Obj
        val addrValue = ((addrClaim?.get("mainsnak") as? JsonVal.Obj)
            ?.get("datavalue") as? JsonVal.Obj)
            ?.get("value") as? JsonVal.Obj
        val address = addrValue?.get("text").asString()?.trim()?.takeIf { it.isNotEmpty() }

        return WikidataEnrichment(phoneNumber = phone, address = address)
    }

    internal fun extractNonEmergencyPhone(vararg candidates: String?): String? =
        candidates.firstNotNullOfOrNull { raw ->
            val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() }
            val digitsOnly = trimmed?.filter { it.isDigit() }
            if (trimmed != null && digitsOnly !in EMERGENCY_SHORTCODES) trimmed else null
        }

    internal fun sanitizeWikidataId(raw: String?): String? {
        val trimmed = raw?.trim()
        return if (trimmed != null && WIKIDATA_QID_REGEX.matches(trimmed)) trimmed else null
    }

    private fun buildOsmTagAddress(tags: JsonVal.Obj): String? {
        val full = tags["addr:full"].asString()?.trim()?.takeIf { it.isNotEmpty() }
        val street = listOfNotNull(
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
            street,
            tags["addr:suburb"].asString()?.trim()?.takeIf { it.isNotEmpty() },
            locality,
            tags["addr:postcode"].asString()?.trim()?.takeIf { it.isNotEmpty() }
        ).distinct().joinToString(", ").takeIf { it.isNotBlank() }
        return full ?: assembled
    }

    private fun parseObjOrNull(rawJson: String): JsonVal.Obj? = try {
        MinimalJson.parse(rawJson) as? JsonVal.Obj
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun firstNonBlank(vararg values: String?): String? =
        values.firstNotNullOfOrNull { it?.trim()?.takeIf(String::isNotEmpty) }
}

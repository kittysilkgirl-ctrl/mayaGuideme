package maya.data.emergency

import maya.data.json.JsonVal
import maya.data.json.MinimalJson
import maya.data.json.asArr
import maya.data.json.asDouble
import maya.data.json.asString
import maya.data.json.get
import maya.domain.emergency.CachedEmergencyCell
import maya.domain.emergency.EmergencyPoiDataSourceType
import maya.domain.emergency.EmergencyServicePlace
import maya.domain.emergency.EmergencyServiceType
import maya.domain.emergency.NearbyEmergencyServices
import maya.domain.model.TelemetryValidators

/**
 * Pure-Kotlin versioned JSON serializer/deserializer for encrypted emergency spatial cache cells.
 */
internal object EmergencyPoiCacheCodec {

    private const val CURRENT_SCHEMA_VERSION = 1
    private const val FIELD_SCHEMA_VERSION = "schemaVersion"
    private const val FIELD_CELLS = "cells"
    private const val FIELD_CELL_KEY = "cellKey"
    private const val FIELD_ANCHOR_LAT = "anchorLatitude"
    private const val FIELD_ANCHOR_LON = "anchorLongitude"
    private const val FIELD_SAVED_AT = "savedAtEpochMs"
    private const val FIELD_LAST_ACCESSED = "lastAccessedEpochMs"
    private const val FIELD_RADIUS = "searchRadiusMeters"
    private const val FIELD_POLICE = "policeStation"
    private const val FIELD_AE = "accidentAndEmergency"
    private const val FIELD_ID = "id"
    private const val FIELD_TYPE = "type"
    private const val FIELD_NAME = "name"
    private const val FIELD_LAT = "latitude"
    private const val FIELD_LON = "longitude"
    private const val FIELD_DIST = "distanceMeters"
    private const val FIELD_ADDRESS = "address"
    private const val FIELD_PHONE = "phoneNumber"
    private const val FIELD_CONFIRMED_AE = "hasConfirmedAeDepartment"

    fun encode(cells: List<CachedEmergencyCell>): String {
        val root = JsonVal.Obj(
            linkedMapOf(
                FIELD_SCHEMA_VERSION to JsonVal.Num(CURRENT_SCHEMA_VERSION.toString()),
                FIELD_CELLS to JsonVal.Arr(cells.map(::encodeCell))
            )
        )
        return MinimalJson.stringify(root)
    }

    fun decode(rawJson: String): List<CachedEmergencyCell> {
        val root = MinimalJson.parse(rawJson) as? JsonVal.Obj
        val version = root?.get(FIELD_SCHEMA_VERSION).asLongOrNull()?.toInt()
        return if (version == CURRENT_SCHEMA_VERSION) {
            root[FIELD_CELLS].asArr()?.mapNotNull(::decodeCell).orEmpty()
        } else {
            emptyList()
        }
    }

    private fun encodeCell(cell: CachedEmergencyCell): JsonVal.Obj = JsonVal.Obj(
        linkedMapOf(
            FIELD_CELL_KEY to JsonVal.Str(cell.cellKey),
            FIELD_ANCHOR_LAT to JsonVal.Num(cell.anchorLatitude.toString()),
            FIELD_ANCHOR_LON to JsonVal.Num(cell.anchorLongitude.toString()),
            FIELD_SAVED_AT to JsonVal.Num(cell.savedAtEpochMs.toString()),
            FIELD_LAST_ACCESSED to JsonVal.Num(cell.lastAccessedEpochMs.toString()),
            FIELD_RADIUS to JsonVal.Num(cell.services.searchRadiusMeters.toString()),
            FIELD_POLICE to (cell.services.policeStation?.let(::encodePlace) ?: JsonVal.Null),
            FIELD_AE to (cell.services.accidentAndEmergency?.let(::encodePlace) ?: JsonVal.Null)
        )
    )

    private fun encodePlace(place: EmergencyServicePlace): JsonVal.Obj = JsonVal.Obj(
        linkedMapOf(
            FIELD_ID to JsonVal.Str(place.id),
            FIELD_TYPE to JsonVal.Str(place.type.name),
            FIELD_NAME to JsonVal.Str(place.name),
            FIELD_LAT to JsonVal.Num(place.latitude.toString()),
            FIELD_LON to JsonVal.Num(place.longitude.toString()),
            FIELD_DIST to JsonVal.Num(place.distanceMeters.toString()),
            FIELD_ADDRESS to (place.address?.let(JsonVal::Str) ?: JsonVal.Null),
            FIELD_PHONE to (place.phoneNumber?.let(JsonVal::Str) ?: JsonVal.Null),
            FIELD_CONFIRMED_AE to JsonVal.Bool(place.hasConfirmedAeDepartment)
        )
    )

    private fun decodeCell(node: JsonVal): CachedEmergencyCell? {
        val obj = node as? JsonVal.Obj
        val cellKey = obj?.get(FIELD_CELL_KEY).asString()?.takeIf { it.isNotBlank() }
        val anchorLat = obj?.get(FIELD_ANCHOR_LAT).asDouble()
        val anchorLon = obj?.get(FIELD_ANCHOR_LON).asDouble()
        val savedAt = obj?.get(FIELD_SAVED_AT).asLongOrNull()
        val lastAccessed = obj?.get(FIELD_LAST_ACCESSED).asLongOrNull() ?: savedAt
        val radius = obj?.get(FIELD_RADIUS).asLongOrNull()?.toInt()
            ?: OverpassEmergencyServicesDataSource.INITIAL_RADIUS_METERS

        val hasMetadata = cellKey != null && anchorLat != null && anchorLon != null && savedAt != null
        return if (hasMetadata && TelemetryValidators.areValidCoordinates(anchorLat, anchorLon)) {
            CachedEmergencyCell(
                cellKey = cellKey,
                anchorLatitude = anchorLat,
                anchorLongitude = anchorLon,
                savedAtEpochMs = savedAt,
                lastAccessedEpochMs = lastAccessed ?: savedAt,
                services = NearbyEmergencyServices(
                    policeStation = decodePlace(obj[FIELD_POLICE]),
                    accidentAndEmergency = decodePlace(obj[FIELD_AE]),
                    searchRadiusMeters = radius,
                    source = EmergencyPoiDataSourceType.FRESH_CACHE,
                    cachedAtEpochMs = savedAt
                )
            )
        } else {
            null
        }
    }

    private fun decodePlace(node: JsonVal?): EmergencyServicePlace? {
        val obj = node as? JsonVal.Obj
        val id = obj?.get(FIELD_ID).asString()?.takeIf { it.isNotBlank() }
        val typeName = obj?.get(FIELD_TYPE).asString()
        val type = typeName?.let { runCatchingType(it) }
        val name = obj?.get(FIELD_NAME).asString()?.takeIf { it.isNotBlank() }
        val lat = obj?.get(FIELD_LAT).asDouble()
        val lon = obj?.get(FIELD_LON).asDouble()
        val dist = obj?.get(FIELD_DIST).asDouble() ?: 0.0

        val valid = id != null && type != null && name != null &&
            lat != null && lon != null && TelemetryValidators.areValidCoordinates(lat, lon)
        return if (valid) {
            EmergencyServicePlace(
                id = id,
                type = type,
                name = name,
                latitude = lat,
                longitude = lon,
                distanceMeters = dist,
                address = obj[FIELD_ADDRESS].asString()?.takeIf { it.isNotBlank() },
                phoneNumber = obj[FIELD_PHONE].asString()?.takeIf { it.isNotBlank() },
                hasConfirmedAeDepartment = (obj[FIELD_CONFIRMED_AE] as? JsonVal.Bool)?.value == true
            )
        } else {
            null
        }
    }

    private fun runCatchingType(raw: String): EmergencyServiceType? = try {
        EmergencyServiceType.valueOf(raw)
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun JsonVal?.asLongOrNull(): Long? = when (this) {
        is JsonVal.Num -> raw.toLongOrNull() ?: asDouble()?.toLong()
        is JsonVal.Str -> value.toLongOrNull()
        else -> null
    }
}

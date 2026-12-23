package maya.data.notes

import maya.data.json.JsonVal
import maya.data.json.MinimalJson
import maya.data.json.asArr
import maya.data.json.asDouble
import maya.data.json.asString
import maya.data.json.get
import maya.domain.notes.MediaAttachmentRef
import maya.domain.notes.NoteEntry
import maya.domain.notes.NoteGeoRef

/**
 * Pure-Kotlin versioned JSON serializer and forward-migration decoder for [NoteEntry] using
 * [MinimalJson] so persistence tests run identically on JVM and Android hardware.
 */
internal object NoteEntryJsonCodec {

    private const val FIELD_SCHEMA_VERSION = "schemaVersion"
    private const val FIELD_ID = "id"
    private const val FIELD_TEXT = "text"
    private const val FIELD_CREATED_AT = "createdAtEpochMs"
    private const val FIELD_UPDATED_AT = "updatedAtEpochMs"
    private const val FIELD_SPATIAL_STAMP = "spatialStamp"
    private const val FIELD_GEO_LATITUDE = "geoLatitude"
    private const val FIELD_GEO_LONGITUDE = "geoLongitude"
    private const val FIELD_MEDIA = "mediaAttachments"
    private const val FIELD_MEDIA_ID = "mediaId"
    private const val FIELD_MIME_TYPE = "mimeType"
    private const val FIELD_CAPTION = "caption"

    fun encode(note: NoteEntry): String {
        val entries = linkedMapOf<String, JsonVal>(
            FIELD_SCHEMA_VERSION to JsonVal.Num(note.schemaVersion.toString()),
            FIELD_ID to JsonVal.Str(note.id),
            FIELD_TEXT to JsonVal.Str(note.text),
            FIELD_CREATED_AT to JsonVal.Num(note.createdAtEpochMs.toString()),
            FIELD_UPDATED_AT to JsonVal.Num(note.updatedAtEpochMs.toString()),
            FIELD_SPATIAL_STAMP to (note.spatialStamp?.let(JsonVal::Str) ?: JsonVal.Null),
            FIELD_GEO_LATITUDE to (note.geoRef?.let { JsonVal.Num(it.latitude.toString()) } ?: JsonVal.Null),
            FIELD_GEO_LONGITUDE to (note.geoRef?.let { JsonVal.Num(it.longitude.toString()) } ?: JsonVal.Null),
            FIELD_MEDIA to JsonVal.Arr(note.mediaAttachments.map(::encodeAttachment))
        )
        return MinimalJson.stringify(JsonVal.Obj(entries))
    }

    fun decodeWithMigration(rawJson: String): NoteEntry? {
        val migratedRoot = (MinimalJson.parse(rawJson) as? JsonVal.Obj)
            ?.let(::migrateIfNeeded)
        val id = migratedRoot?.get(FIELD_ID).asString()?.takeIf { it.isNotBlank() }
        val text = migratedRoot?.get(FIELD_TEXT).asString()
        val createdAt = migratedRoot?.get(FIELD_CREATED_AT).asLongOrNull()
        val updatedAt = migratedRoot?.get(FIELD_UPDATED_AT).asLongOrNull()
        val attachments = migratedRoot?.get(FIELD_MEDIA).asArr()?.mapNotNull(::decodeAttachment)

        var decoded: NoteEntry? = null
        if (id != null && text != null && createdAt != null) {
            if (updatedAt != null && attachments != null) {
                decoded = NoteEntry(
                    id = id,
                    text = text,
                    createdAtEpochMs = createdAt,
                    updatedAtEpochMs = updatedAt,
                    spatialStamp = migratedRoot.get(FIELD_SPATIAL_STAMP).asString()
                        ?.takeIf { it.isNotBlank() },
                    geoRef = NoteGeoRef.fromOrNull(
                        latitude = migratedRoot.get(FIELD_GEO_LATITUDE).asDouble(),
                        longitude = migratedRoot.get(FIELD_GEO_LONGITUDE).asDouble()
                    ),
                    mediaAttachments = attachments,
                    schemaVersion = NoteEntry.CURRENT_SCHEMA_VERSION
                )
            }
        }
        return decoded
    }

    /**
     * Explicit schema migration hook (`hard_invariants`: every persisted [NoteEntry] carries
     * `schemaVersion`). Upgrades `v1` notes (without WGS84 coordinates) forward to `v2`.
     */
    internal fun migrateIfNeeded(root: JsonVal.Obj): JsonVal.Obj? {
        val version = root[FIELD_SCHEMA_VERSION].asLongOrNull()?.toInt()
        return when (version) {
            1 -> {
                val upgraded = LinkedHashMap(root.entries)
                upgraded[FIELD_SCHEMA_VERSION] = JsonVal.Num(NoteEntry.CURRENT_SCHEMA_VERSION.toString())
                upgraded.putIfAbsent(FIELD_GEO_LATITUDE, JsonVal.Null)
                upgraded.putIfAbsent(FIELD_GEO_LONGITUDE, JsonVal.Null)
                JsonVal.Obj(upgraded)
            }
            NoteEntry.CURRENT_SCHEMA_VERSION -> root
            else -> null
        }
    }

    private fun encodeAttachment(ref: MediaAttachmentRef): JsonVal.Obj = JsonVal.Obj(
        linkedMapOf(
            FIELD_MEDIA_ID to JsonVal.Str(ref.mediaId),
            FIELD_CREATED_AT to JsonVal.Num(ref.createdAtEpochMs.toString()),
            FIELD_MIME_TYPE to JsonVal.Str(ref.mimeType),
            FIELD_CAPTION to (ref.caption?.let(JsonVal::Str) ?: JsonVal.Null),
            FIELD_SPATIAL_STAMP to (ref.spatialStamp?.let(JsonVal::Str) ?: JsonVal.Null)
        )
    )

    private fun decodeAttachment(node: JsonVal): MediaAttachmentRef? {
        val obj = node as? JsonVal.Obj
        val mediaId = obj?.get(FIELD_MEDIA_ID).asString()?.takeIf { it.isNotBlank() }
        val createdAt = obj?.get(FIELD_CREATED_AT).asLongOrNull()
        val mimeType = obj?.get(FIELD_MIME_TYPE).asString()
            ?.takeIf { it.isNotBlank() }
            ?: MediaAttachmentRef.DEFAULT_IMAGE_MIME_TYPE
        return if (mediaId != null && createdAt != null) {
            MediaAttachmentRef(
                mediaId = mediaId,
                createdAtEpochMs = createdAt,
                mimeType = mimeType,
                caption = obj[FIELD_CAPTION].asString()?.takeIf { it.isNotBlank() },
                spatialStamp = obj[FIELD_SPATIAL_STAMP].asString()?.takeIf { it.isNotBlank() }
            )
        } else {
            null
        }
    }

    private fun JsonVal?.asLongOrNull(): Long? = when (this) {
        is JsonVal.Num -> raw.toLongOrNull() ?: asDouble()?.toLong()
        is JsonVal.Str -> value.toLongOrNull()
        else -> null
    }
}

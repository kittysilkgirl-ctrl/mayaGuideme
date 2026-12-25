package maya.data.logging

import android.util.Log
import java.io.InputStream
import maya.data.reconcile.SpatialEdgeEndpointConfig
import maya.data.reconcile.SpatialReconcileRequestDto
import maya.domain.edge.AtomicLocationPayload
import maya.domain.emergency.EmergencyServicePlace
import maya.domain.emergency.NearbyEmergencyServices
import maya.domain.image.EncodedSpatialImage
import maya.domain.logging.SecretRedactor
import maya.domain.notes.NoteEntry
import maya.domain.reconcile.SpatialSnapshot
import maya.domain.share.LocationShareTelemetrySnapshot
import maya.domain.share.ShareDispatchRequest
import maya.domain.usecase.ReconcileInput
import maya.domain.usecase.SaveNoteRequest

const val MAYA_OPERATIONAL_LOG_TAG = "MayaGuideMe"

typealias OperationalLogSink = (tag: String, message: String) -> Unit

val DefaultLogcatSink: OperationalLogSink = { tag, msg -> Log.d(tag, msg) }

/**
 * Sanitizes operational decorator parameters before emitting them to Logcat so API keys,
 * base64 images, encrypted note content, and contact destinations are never leaked.
 */
object OperationalLogSanitizer {

    private const val MAX_MAP_KEYS_LOGGED = 6

    fun redactSecret(raw: String?): String =
        if (raw.isNullOrBlank()) "<none>" else "<redacted>"

    fun sanitize(value: Any?): String = when (value) {
        null -> "null"
        is Boolean, is Number, is Enum<*> -> value.toString()
        is ByteArray -> "ByteArray(size=${value.size})"
        is InputStream -> "InputStream(${value.javaClass.simpleName})"
        is Map<*, *> -> "Map(size=${value.size}, keys=${value.keys.take(MAX_MAP_KEYS_LOGGED)})"
        else -> sanitizeSpatialValue(value)
            ?: sanitizeEmergencyOrNotesValue(value)
            ?: SecretRedactor.sanitize(value.toString())
    }

    private fun sanitizeSpatialValue(value: Any): String? = when (value) {
        is EncodedSpatialImage -> summarizeImage(value)
        is AtomicLocationPayload ->
            "AtomicLocationPayload(captureId=${value.captureId}, ts=${value.timestampEpochMs}, " +
                "accM=${value.gps.horizontalAccuracyM}, hasCell=${value.cellular != null}, " +
                "image=${summarizeImage(value.image)})"
        is SpatialSnapshot ->
            "SpatialSnapshot(ts=${value.captureEpochMs}, accM=${value.gpsRaw.horizontalAccuracyM}, " +
                "transport=${value.transportType}, hasImage=${value.image768HighpassBase64 != null}, " +
                "imageLen=${value.image768HighpassBase64?.length ?: 0})"
        is SpatialReconcileRequestDto ->
            "SpatialReconcileRequestDto(ts=${value.captureEpochMs}, accM=${value.gpsRaw.accuracyM}, " +
                "transport=${value.networkLink.transportType}, " +
                "hasImage=${value.image768HighpassBase64 != null}, " +
                "imageLen=${value.image768HighpassBase64?.length ?: 0})"
        is SpatialEdgeEndpointConfig, is ReconcileInput -> SecretRedactor.sanitize(value.toString())
        else -> null
    }

    private fun sanitizeEmergencyOrNotesValue(value: Any): String? = when (value) {
        is EmergencyServicePlace ->
            "EmergencyServicePlace(id=${value.id}, type=${value.type}, " +
                "name=${SecretRedactor.sanitize(value.name)})"
        is NearbyEmergencyServices ->
            "NearbyEmergencyServices(source=${value.source}, " +
                "police=${value.policeStation?.id}, ae=${value.accidentAndEmergency?.id})"
        is NoteEntry ->
            "NoteEntry(id=${value.id}, textLen=${value.text.length}, media=${value.mediaAttachments.size})"
        is SaveNoteRequest ->
            "SaveNoteRequest(id=${value.id}, textLen=${value.text.length}, media=${value.mediaAttachments.size})"
        is ShareDispatchRequest ->
            "ShareDispatchRequest(channel=${value.channel}, payloadLen=${value.payloadText.length}, " +
                "attachments=${value.attachmentFiles.size})"
        is LocationShareTelemetrySnapshot ->
            "LocationShareTelemetrySnapshot(hasPerm=${value.hasLocationPermission}, " +
                "offline=${value.isOffline}, hasW3w=${!value.what3words.isNullOrBlank()}, " +
                "waypoints=${value.nearbyWaypoints.size})"
        else -> null
    }

    private fun summarizeImage(image: EncodedSpatialImage): String =
        "EncodedSpatialImage(${image.widthPx}x${image.heightPx}, base64Len=${image.base64Data.length}, " +
            "prep=${image.preprocessing})"
}

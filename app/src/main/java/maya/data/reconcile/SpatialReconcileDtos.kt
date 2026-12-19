package maya.data.reconcile

import maya.data.json.JsonVal
import maya.data.json.MinimalJson
import maya.data.json.asArr
import maya.data.json.asBoolean
import maya.data.json.asDouble
import maya.data.json.asString
import maya.data.json.get
import maya.domain.model.TelemetryValidators
import maya.domain.quota.QuotaChannel
import maya.domain.quota.QuotaScope
import maya.domain.reconcile.ComparableWaypoint
import maya.domain.reconcile.LocationSource
import maya.domain.reconcile.ReconciledFix
import maya.domain.reconcile.ReconciliationMode
import maya.domain.reconcile.SpatialQuotaErrorCode
import maya.domain.reconcile.SpatialQuotaFailure
import maya.domain.reconcile.SpatialQuotaStatus
import maya.domain.reconcile.SpatialSnapshot
import maya.domain.reconcile.WaypointDeduplicator
import maya.domain.reconcile.What3WordsErrorReason

private const val MAX_COMPARABLE_WAYPOINTS = 5
private const val EXPECTED_RESUPPLY_HOURS = 24

/**
 * Wire DTO for `gps_raw` in `POST /v1/spatial/reconcile`.
 */
data class GpsRawDto(
    val latitude: Double,
    val longitude: Double,
    val accuracyM: Float,
    val altitudeM: Double?,
    val speedMps: Float?
)

/**
 * Wire DTO for `camera_orientation` in `POST /v1/spatial/reconcile`.
 */
data class CameraOrientationDto(
    val azimuthDeg: Float,
    val pitchDeg: Float,
    val rollDeg: Float
)

/**
 * Wire DTO for `network_link` in `POST /v1/spatial/reconcile`.
 */
data class NetworkLinkDto(
    val transportType: String,
    val signalStrengthDbm: Int?
)

/**
 * Wire DTO for `navigation_target` in `POST /v1/spatial/reconcile`.
 */
data class NavigationTargetDto(
    val latitude: Double,
    val longitude: Double,
    val label: String?
)

/**
 * Request DTO matching `SpatialReconcileRequest` in the Shared API Contract.
 */
data class SpatialReconcileRequestDto(
    val captureEpochMs: Long,
    val image768HighpassBase64: String?,
    val gpsRaw: GpsRawDto,
    val cameraOrientation: CameraOrientationDto,
    val networkLink: NetworkLinkDto,
    val navigationTarget: NavigationTargetDto?
)

/**
 * Wire DTO for `reconciled_location` in `SpatialReconcileResponse`.
 */
data class ReconciledLocationDto(
    val latitude: Double,
    val longitude: Double,
    val accuracyM: Float
)

/**
 * Wire DTO for an element of `comparable_waypoints` in `SpatialReconcileResponse`.
 */
data class ComparableWaypointDto(
    val name: String,
    val category: String,
    val latitude: Double,
    val longitude: Double,
    val distanceM: Float,
    val bearingDeg: Float
)

/**
 * Wire DTO matching `QuotaStatusDto` on `HTTP 200` from `POST /v1/spatial/reconcile`.
 */
data class QuotaStatusDto(
    val geminiExhausted: Boolean,
    val what3wordsExhausted: Boolean,
    val exhaustedScope: String?,
    val what3wordsErrorReason: String?,
    val resupplyWindowHours: Int = EXPECTED_RESUPPLY_HOURS
)

/**
 * Wire DTO matching `SpatialReconcileQuotaErrorDto` on `HTTP 401`/`403`/`429`/`503`.
 */
data class SpatialReconcileQuotaErrorDto(
    val errorCode: String,
    val exhaustedService: String?,
    val exhaustedScope: String?,
    val retryable: Boolean,
    val resupplyWindowHours: Int?
)

/**
 * Response DTO matching `SpatialReconcileResponse` in the Shared API Contract.
 */
data class SpatialReconcileResponseDto(
    val reconciledLocation: ReconciledLocationDto,
    val confidenceScore: Float,
    val fallbackToRawGps: Boolean,
    val comparableWaypoints: List<ComparableWaypointDto>,
    val headingToDestinationDeg: Float?,
    val distanceToDestinationM: Float?,
    val streetAddress: String? = null,
    val what3words: String? = null,
    val matchedLandmarkName: String? = null,
    val groundingSentence: String? = null,
    val visualFrameUsed: Boolean = false,
    val reconciliationMode: String? = null,
    val quotaStatus: QuotaStatusDto? = null
)

/**
 * Pure domain-to-DTO mapper preserving `null` for [SpatialSnapshot.image768HighpassBase64]
 * when triggered in no-photo mode.
 */
fun SpatialSnapshot.toDto(): SpatialReconcileRequestDto = SpatialReconcileRequestDto(
    captureEpochMs = captureEpochMs,
    image768HighpassBase64 = image768HighpassBase64,
    gpsRaw = GpsRawDto(
        latitude = gpsRaw.latitude,
        longitude = gpsRaw.longitude,
        accuracyM = gpsRaw.horizontalAccuracyM,
        altitudeM = gpsRaw.altitudeM,
        speedMps = gpsRaw.speedMps
    ),
    cameraOrientation = CameraOrientationDto(
        azimuthDeg = azimuthDeg,
        pitchDeg = pitchDeg,
        rollDeg = rollDeg
    ),
    networkLink = NetworkLinkDto(
        transportType = transportType,
        signalStrengthDbm = signalStrengthDbm
    ),
    navigationTarget = navigationTarget?.let {
        NavigationTargetDto(
            latitude = it.latitude,
            longitude = it.longitude,
            label = it.label
        )
    }
)

/**
 * Serializes [SpatialReconcileRequestDto] to compact JSON matching the Shared API Contract.
 */
fun SpatialReconcileRequestDto.toJson(): String {
    val tree = JsonVal.Obj(
        mapOf(
            "capture_epoch_ms" to JsonVal.Num(captureEpochMs.toString()),
            "image_768_highpass_base64" to (image768HighpassBase64?.let(JsonVal::Str) ?: JsonVal.Null),
            "gps_raw" to JsonVal.Obj(
                mapOf(
                    "latitude" to JsonVal.Num(gpsRaw.latitude.toString()),
                    "longitude" to JsonVal.Num(gpsRaw.longitude.toString()),
                    "accuracy_m" to JsonVal.Num(gpsRaw.accuracyM.toString()),
                    "altitude_m" to (gpsRaw.altitudeM?.let { JsonVal.Num(it.toString()) } ?: JsonVal.Null),
                    "speed_mps" to (gpsRaw.speedMps?.let { JsonVal.Num(it.toString()) } ?: JsonVal.Null)
                )
            ),
            "camera_orientation" to JsonVal.Obj(
                mapOf(
                    "azimuth_deg" to JsonVal.Num(cameraOrientation.azimuthDeg.toString()),
                    "pitch_deg" to JsonVal.Num(cameraOrientation.pitchDeg.toString()),
                    "roll_deg" to JsonVal.Num(cameraOrientation.rollDeg.toString())
                )
            ),
            "network_link" to JsonVal.Obj(
                mapOf(
                    "transport_type" to JsonVal.Str(networkLink.transportType),
                    "signal_strength_dbm" to (
                        networkLink.signalStrengthDbm?.let { JsonVal.Num(it.toString()) } ?: JsonVal.Null
                        )
                )
            ),
            "navigation_target" to serializeNavigationTarget(navigationTarget)
        )
    )
    return MinimalJson.stringify(tree)
}

private fun serializeNavigationTarget(target: NavigationTargetDto?): JsonVal =
    if (target == null) {
        JsonVal.Null
    } else {
        JsonVal.Obj(
            mapOf(
                "latitude" to JsonVal.Num(target.latitude.toString()),
                "longitude" to JsonVal.Num(target.longitude.toString()),
                "label" to (target.label?.let(JsonVal::Str) ?: JsonVal.Null)
            )
        )
    }

/**
 * Deserializes a JSON string from `POST /v1/spatial/reconcile` into [SpatialReconcileResponseDto],
 * throwing [IllegalArgumentException] if required fields, coordinate bounds, or `quota_status` are malformed.
 */
fun parseSpatialReconcileResponseDto(jsonText: String): SpatialReconcileResponseDto {
    val root = MinimalJson.parse(jsonText)
        ?: throw IllegalArgumentException("Malformed JSON in SpatialReconcileResponse")

    val locObj = root["reconciled_location"]
    val lat = locObj["latitude"].asDouble()
    val lon = locObj["longitude"].asDouble()
    val acc = locObj["accuracy_m"].asDouble()?.toFloat()
    val confidence = root["confidence_score"].asDouble()?.toFloat()
    val fallback = root["fallback_to_raw_gps"].asBoolean()

    require(lat != null && lon != null && TelemetryValidators.areValidCoordinates(lat, lon)) {
        "Invalid reconciled_location coordinates"
    }
    require(acc != null && acc >= 0f) {
        "Invalid reconciled_location accuracy_m"
    }
    require(confidence != null && confidence in 0f..1f && fallback != null) {
        "Invalid confidence_score or fallback_to_raw_gps"
    }

    val waypoints = root["comparable_waypoints"]
        .asArr()
        .orEmpty()
        .mapNotNull(::parseWaypointDtoOrNull)
        .take(MAX_COMPARABLE_WAYPOINTS)

    val quotaNode = (root as? JsonVal.Obj)?.entries?.get("quota_status")
    val parsedQuota = if (quotaNode != null && quotaNode !is JsonVal.Null) {
        parseQuotaStatusDto(quotaNode)
    } else {
        null
    }
    val visualUsed = root["visual_frame_used"].asBoolean() ?: false
    val rawMode = root["reconciliation_mode"].asString()?.trim()?.takeIf { it.isNotEmpty() }
    require(rawMode == null || rawMode in ALLOWED_RECONCILIATION_MODES) {
        "Invalid reconciliation_mode: $rawMode"
    }

    return SpatialReconcileResponseDto(
        reconciledLocation = ReconciledLocationDto(lat, lon, acc),
        confidenceScore = confidence,
        fallbackToRawGps = fallback,
        comparableWaypoints = waypoints,
        headingToDestinationDeg = root["heading_to_destination_deg"].asDouble()?.toFloat(),
        distanceToDestinationM = root["distance_to_destination_m"].asDouble()?.toFloat(),
        streetAddress = root["street_address"].asString()?.trim()?.takeIf { it.isNotEmpty() },
        what3words = root["what3words"].asString()?.trim()?.takeIf { it.isNotEmpty() },
        matchedLandmarkName = root["matched_landmark_name"].asString()?.trim()?.takeIf { it.isNotEmpty() },
        groundingSentence = root["grounding_sentence"].asString()?.trim()?.takeIf { it.isNotEmpty() },
        visualFrameUsed = visualUsed,
        reconciliationMode = rawMode,
        quotaStatus = parsedQuota
    )
}

private fun parseQuotaStatusDto(node: JsonVal): QuotaStatusDto {
    val obj = node as? JsonVal.Obj
        ?: throw IllegalArgumentException("quota_status must be a JSON object")
    val allowedKeys = setOf(
        "gemini_exhausted",
        "what3words_exhausted",
        "exhausted_scope",
        "what3words_error_reason",
        "resupply_window_hours"
    )
    require(obj.entries.keys == allowedKeys) {
        "quota_status keys must match QuotaStatusDto schema"
    }
    val geminiExhausted = obj["gemini_exhausted"].asBoolean()
    val w3wExhausted = obj["what3words_exhausted"].asBoolean()
    val scope = obj["exhausted_scope"].asString()
    val reason = obj["what3words_error_reason"].asString()
    val resupplyHours = (obj["resupply_window_hours"] as? JsonVal.Num)?.raw?.toIntOrNull()

    require(geminiExhausted != null && w3wExhausted != null) {
        "quota_status boolean flags are required"
    }
    require(scope == null || scope in ALLOWED_SCOPES) {
        "Invalid quota_status.exhausted_scope: $scope"
    }
    require(reason == null || reason in ALLOWED_W3W_REASONS) {
        "Invalid quota_status.what3words_error_reason: $reason"
    }
    require(resupplyHours == EXPECTED_RESUPPLY_HOURS) {
        "quota_status.resupply_window_hours must equal 24"
    }

    return QuotaStatusDto(
        geminiExhausted = geminiExhausted,
        what3wordsExhausted = w3wExhausted,
        exhaustedScope = scope,
        what3wordsErrorReason = reason,
        resupplyWindowHours = resupplyHours
    )
}

/**
 * Parses a non-2xx JSON response body into [SpatialReconcileQuotaErrorDto] when it conforms to the
 * `SpatialReconcileQuotaErrorDto` wire schema, or returns `null` for non-quota HTTP errors.
 */
fun parseSpatialReconcileQuotaErrorDtoOrNull(jsonText: String?): SpatialReconcileQuotaErrorDto? {
    val obj = (jsonText?.let(MinimalJson::parse) as? JsonVal.Obj) ?: return null
    val requiredKeys = setOf(
        "error_code",
        "exhausted_service",
        "exhausted_scope",
        "retryable",
        "resupply_window_hours"
    )
    val errorCode = obj["error_code"].asString()
    val service = obj["exhausted_service"].asString()
    val scope = obj["exhausted_scope"].asString()
    val retryable = obj["retryable"].asBoolean()
    val resupplyNode = obj.entries["resupply_window_hours"]
    val resupplyHours = (resupplyNode as? JsonVal.Num)?.raw?.toIntOrNull()
    val resupplyValid = resupplyNode is JsonVal.Null || resupplyHours != null

    val schemaValid = obj.entries.keys == requiredKeys &&
        errorCode != null &&
        errorCode in ALLOWED_ERROR_CODES &&
        (service == null || service in ALLOWED_SERVICES) &&
        (scope == null || scope in ALLOWED_SCOPES) &&
        retryable != null &&
        resupplyValid

    return if (schemaValid) {
        SpatialReconcileQuotaErrorDto(
            errorCode = requireNotNull(errorCode),
            exhaustedService = service,
            exhaustedScope = scope,
            retryable = requireNotNull(retryable),
            resupplyWindowHours = resupplyHours
        )
    } else {
        null
    }
}

private fun parseWaypointDtoOrNull(node: JsonVal): ComparableWaypointDto? {
    val name = node["name"].asString()?.trim()?.takeIf { it.isNotEmpty() }
    val category = node["category"].asString()?.trim()?.takeIf { it.isNotEmpty() }
    val lat = node["latitude"].asDouble()
    val lon = node["longitude"].asDouble()
    val dist = node["distance_m"].asDouble()?.toFloat()?.takeIf { it >= 0f }
    val bearing = node["bearing_deg"].asDouble()?.toFloat()

    val coords = if (lat != null && lon != null && TelemetryValidators.areValidCoordinates(lat, lon)) {
        lat to lon
    } else {
        null
    }
    val textPair = if (name != null && category != null) name to category else null
    val metricPair = if (dist != null && bearing != null) dist to bearing else null

    return if (coords != null && textPair != null && metricPair != null) {
        ComparableWaypointDto(
            name = textPair.first,
            category = textPair.second,
            latitude = coords.first,
            longitude = coords.second,
            distanceM = metricPair.first,
            bearingDeg = TelemetryValidators.normalizeAzimuth(metricPair.second) ?: 0f
        )
    } else {
        null
    }
}

/**
 * Maps [QuotaStatusDto] to pure domain [SpatialQuotaStatus].
 */
fun QuotaStatusDto.toDomain(): SpatialQuotaStatus = SpatialQuotaStatus(
    geminiExhausted = geminiExhausted,
    what3wordsExhausted = what3wordsExhausted,
    exhaustedScope = exhaustedScope?.let(QuotaScope::valueOf),
    what3wordsErrorReason = what3wordsErrorReason?.let(What3WordsErrorReason::valueOf),
    resupplyWindowHours = resupplyWindowHours
)

/**
 * Maps [SpatialReconcileQuotaErrorDto] and [httpStatus] to pure domain [SpatialQuotaFailure].
 */
fun SpatialReconcileQuotaErrorDto.toDomain(httpStatus: Int): SpatialQuotaFailure = SpatialQuotaFailure(
    httpStatus = httpStatus,
    errorCode = SpatialQuotaErrorCode.valueOf(errorCode),
    exhaustedService = exhaustedService?.let(QuotaChannel::valueOf),
    exhaustedScope = exhaustedScope?.let(QuotaScope::valueOf),
    retryable = retryable,
    resupplyWindowHours = resupplyWindowHours
)

/**
 * Pure DTO-to-Domain mapper converting [SpatialReconcileResponseDto] into [ReconciledFix].
 */
fun SpatialReconcileResponseDto.toDomain(): ReconciledFix {
    val mappedWaypoints = comparableWaypoints.take(MAX_COMPARABLE_WAYPOINTS).map { dto ->
        ComparableWaypoint(
            name = dto.name,
            category = dto.category,
            latitude = dto.latitude,
            longitude = dto.longitude,
            distanceMeters = dto.distanceM,
            bearingDegrees = dto.bearingDeg
        )
    }
    val parsedMode = reconciliationMode?.let(ReconciliationMode::valueOf)
    val isRawFallback = fallbackToRawGps || parsedMode == ReconciliationMode.RAW_GPS_FALLBACK
    val attestedVisual = !isRawFallback &&
        visualFrameUsed &&
        (parsedMode == null || parsedMode == ReconciliationMode.VISUAL_AND_OSM)
    val effectiveMode = when {
        isRawFallback -> ReconciliationMode.RAW_GPS_FALLBACK
        attestedVisual -> ReconciliationMode.VISUAL_AND_OSM
        else -> ReconciliationMode.GPS_AND_OSM_ONLY
    }
    return ReconciledFix(
        latitude = reconciledLocation.latitude,
        longitude = reconciledLocation.longitude,
        accuracyMeters = reconciledLocation.accuracyM,
        confidenceScore = confidenceScore,
        locationSource = if (isRawFallback) {
            LocationSource.RAW_GPS_FALLBACK
        } else {
            LocationSource.HOSTED_RECONCILED
        },
        comparableWaypoints = WaypointDeduplicator.deduplicate(mappedWaypoints),
        headingToDestinationDeg = headingToDestinationDeg,
        distanceToDestinationMeters = distanceToDestinationM,
        streetAddress = if (isRawFallback) null else streetAddress,
        what3words = what3words,
        matchedLandmarkName = matchedLandmarkName,
        groundingSentence = groundingSentence,
        quotaStatus = quotaStatus?.toDomain(),
        visualFrameSubmitted = attestedVisual,
        visualFrameUsed = attestedVisual,
        reconciliationMode = effectiveMode
    )
}

private val ALLOWED_RECONCILIATION_MODES = setOf(
    "VISUAL_AND_OSM",
    "GPS_AND_OSM_ONLY",
    "RAW_GPS_FALLBACK"
)
private val ALLOWED_SCOPES = setOf("SHARED_FREE_TIER", "USER_BYOK")
private val ALLOWED_SERVICES = setOf("GEMINI_SPATIAL", "WHAT3WORDS")
private val ALLOWED_W3W_REASONS = setOf("QUOTA_EXCEEDED", "INVALID_KEY")
private val ALLOWED_ERROR_CODES = setOf(
    "SHARED_QUOTA_EXHAUSTED",
    "USER_BYOK_QUOTA_EXHAUSTED",
    "USER_BYOK_INVALID",
    "TRANSIENT_RATE_BURST",
    "CONSENT_REQUIRED"
)

package maya.ui.guidance

import kotlin.math.roundToInt
import maya.domain.model.GuidanceError
import maya.domain.model.GuidanceErrorFormatter
import maya.domain.model.ResolutionSource
import maya.domain.model.ResolvedLocation
import maya.domain.model.TelemetryValidators
import maya.domain.quota.QuotaChannel
import maya.domain.reconcile.AcceptedWhat3WordsAnchor
import maya.domain.reconcile.ComparableWaypoint
import maya.domain.reconcile.LocationSource
import maya.domain.reconcile.ReconciledFix
import maya.domain.reconcile.ReconciliationMode
import maya.domain.reconcile.What3WordsDisplayDecision
import maya.domain.reconcile.What3WordsFixCandidate
import maya.domain.reconcile.What3WordsHysteresisPolicy
import maya.domain.reconcile.What3WordsPrecisionPolicy
import maya.domain.share.ShareChannel
import maya.domain.share.ShareRecipientDialogUiState

private const val PERCENT_MULTIPLIER = 100f
private const val MAX_PERCENT = 100
private const val HASH_PRIME = 31
internal const val FIX_FRESHNESS_WINDOW_MS = 120_000L

/**
 * Subsystem identifiers rendered in the 3mm methodology strip of Maya Guide Me.
 */
enum class MethodologyTileId {
    GPS,
    IMU,
    OSM,
    VIS,
    W3W
}

/**
 * Truthful, freshness-aware runtime health state for each [MethodologyTileId].
 */
enum class MethodologyHealth {
    ACTIVE,
    STANDBY_OR_FALLBACK,
    INACTIVE
}

/**
 * Immutable health state for a single methodology subsystem tile.
 */
data class MethodologyTileState(
    val id: MethodologyTileId,
    val health: MethodologyHealth
)

/**
 * Platform-independent grayscale thumbnail backing the 100.dp x 100.dp top-right preview.
 */
data class GrayscaleThumbnail(
    val widthPx: Int,
    val heightPx: Int,
    val argbPixels: IntArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is GrayscaleThumbnail) return false
        return widthPx == other.widthPx &&
            heightPx == other.heightPx &&
            argbPixels.contentEquals(other.argbPixels)
    }

    override fun hashCode(): Int {
        var result = widthPx
        result = HASH_PRIME * result + heightPx
        result = HASH_PRIME * result + argbPixels.contentHashCode()
        return result
    }
}

/**
 * Single immutable UI state for [GuidanceScreen] in Maya Guide Me following Unidirectional Data Flow (UDF).
 */
data class GuidanceUiState(
    val consentGranted: Boolean = false,
    val hasGeminiByok: Boolean = false,
    val hasWhat3wordsByok: Boolean = false,
    val showExactCoordinates: Boolean = true,
    val hasCameraPermission: Boolean = false,
    val hasLocationPermission: Boolean = false,
    val isPermissionPromptInFlight: Boolean = false,
    val isPermissionPermanentlyDenied: Boolean = false,
    val permissionMessage: String? = null,
    val isCameraFrameVisible: Boolean = false,
    val isResolving: Boolean = false,
    val isReconciling: Boolean = false,
    val isAboutSheetVisible: Boolean = false,
    val isByokSettingsDialogVisible: Boolean = false,
    val isWhat3wordsExhausted: Boolean = false,
    val activeQuotaWarningDialog: QuotaWarningDialogUiModel? = null,
    val capturedThumbnail: GrayscaleThumbnail? = null,
    val resolvedLocation: ResolvedLocation? = null,
    val reconciledFix: ReconciledFix? = null,
    val acceptedW3wAnchor: AcceptedWhat3WordsAnchor? = null,
    val comparableWaypoints: List<ComparableWaypoint> = emptyList(),
    val locationSource: LocationSource? = null,
    val lastFixRecordedEpochMs: Long? = null,
    val mapCenterTrigger: Long = 0L,
    val compassHeadingDegrees: Float? = null,
    val compassHeadingLabel: String? = null,
    val isCompassUnavailable: Boolean = false,
    val isOffline: Boolean = false,
    val errorDialogMessage: String? = null,
    val quotaDialogUrl: String? = null,
    val quotaReasonDetail: String? = null,
    val pendingContactPickChannel: ShareChannel? = null,
    val contactPickerRequestNonce: Long = 0L,
    val shareRecipientDialog: ShareRecipientDialogUiState? = null,
    val isShareInFlight: Boolean = false,
    val shareStatusNotice: String? = null
) {
    /**
     * True when both Camera and Location runtime permissions are granted for full visual capture.
     */
    val hasRequiredPermissions: Boolean
        get() = hasCameraPermission && hasLocationPermission

    /**
     * Consent-gated & re-entrancy-locked readiness for the three top-right HUD share triggers.
     */
    val isHudShareEnabled: Boolean
        get() = consentGranted &&
            !isShareInFlight &&
            pendingContactPickChannel == null &&
            shareRecipientDialog == null

    /**
     * Non-emergency UI interaction lock: disables Find Me, Camera, & Settings while resolving or reconciling.
     */
    val isFindMeEnabled: Boolean
        get() = consentGranted && !isResolving && !isReconciling

    /**
     * True strictly when the active fix is a verified hosted reconciliation (`fallback_to_raw_gps == false`).
     */
    val isHostedReconciled: Boolean
        get() = locationSource == LocationSource.HOSTED_RECONCILED

    /**
     * True when operating on local GPS fallback without a verified visual/hosted landmark match.
     */
    val isLocalGpsFallback: Boolean
        get() {
            val isIdleFix = resolvedLocation != null && !isReconciling && !isResolving
            val isRawFallback = locationSource == LocationSource.RAW_GPS_FALLBACK
            val isLocalAnchor = locationSource == null &&
                resolvedLocation?.resolutionSource == ResolutionSource.GPS_ANCHORED
            return isIdleFix && (isRawFallback || isLocalAnchor)
        }

    /**
     * Non-empty resolved street address, shown only when verified (never fabricated on raw GPS fallback).
     */
    val visibleStreetAddress: String?
        get() = if (locationSource == LocationSource.RAW_GPS_FALLBACK) {
            null
        } else {
            resolvedLocation?.streetAddress?.trim()?.takeIf { it.isNotEmpty() }
        }

    /**
     * Exact formatted latitude/longitude string when [showExactCoordinates] is `true` (default
     * per `DEC-007` / `DEC-008`, `maya-send-me.yaml` Scenario 3); `null` when manually hidden.
     */
    val visibleExactCoordinates: String?
        get() = if (showExactCoordinates) {
            resolvedLocation?.latLonDisplay?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }

    /**
     * True whenever a GPS or reconciled location is present so the user can reveal or hide coordinates.
     */
    val canToggleExactCoordinates: Boolean
        get() = resolvedLocation != null

    /**
     * Calm toggle action label (`rc4-gold-honesty-and-opsec-hardening` Scenario 1:
     * `Show exact location text` / `Hide exact location text`).
     */
    val exactCoordinatesToggleLabel: String
        get() = if (showExactCoordinates) "Hide exact location text" else "Show exact location text"

    private val currentAccuracyMetersFloat: Float?
        get() {
            val fixMeters = reconciledFix?.accuracyMeters
            val locMeters = resolvedLocation?.confidenceMeters?.toFloat()
            val chosen = fixMeters ?: locMeters ?: return null
            return chosen.takeIf { it.isFinite() && it >= 0f }
        }

    /**
     * Accuracy-gated `what3words` presentation decision (`<= 10m` exact, `10m < acc <= 25m`
     * approx. area centre, `> 25m` withheld) (`rc4-gold-honesty-and-opsec-hardening` Scenario 2).
     */
    val what3wordsDisplayDecision: What3WordsDisplayDecision
        get() {
            val location = resolvedLocation ?: return What3WordsDisplayDecision.None
            return What3WordsPrecisionPolicy.evaluate(
                rawWords = location.what3words,
                accuracyMeters = currentAccuracyMetersFloat,
                reportWithheldWhenWordsAbsent = true
            )
        }

    /**
     * Secondary readout slot: `null` when the user has manually toggled [showExactCoordinates]
     * to `false` so BOTH raw `lat/lon` and `what3words` stay hidden together.
     * Defaults to visible (`DEC-007` / `DEC-008`), showing accuracy-gated
     * [what3wordsDisplayDecision] or [visibleExactCoordinates].
     */
    val secondaryLocationReadout: String?
        get() {
            if (!showExactCoordinates || resolvedLocation == null) return null
            return what3wordsDisplayDecision.displayText ?: visibleExactCoordinates
        }

    /**
     * Estimated GPS or reconciled horizontal accuracy radius in metres, when available.
     */
    val accuracyRadiusMeters: Int?
        get() {
            val fixMeters = reconciledFix?.accuracyMeters?.toDouble()
            val locMeters = resolvedLocation?.confidenceMeters
            val chosen = fixMeters ?: locMeters ?: return null
            return chosen.takeIf { it.isFinite() && it >= 0.0 }?.roundToInt()
        }

    /**
     * Reconciliation confidence percentage (`0..100`) on verified hosted matches; `null` on fallback.
     */
    val confidencePercent: Int?
        get() = if (isHostedReconciled && reconciledFix != null) {
            (reconciledFix.confidenceScore * PERCENT_MULTIPLIER).roundToInt().coerceIn(0, MAX_PERCENT)
        } else {
            null
        }

    /**
     * OpenStreetMap-grounded landmark match on verified hosted matches; `null` on fallback.
     */
    val matchedLandmarkName: String?
        get() {
            if (!isHostedReconciled) return null
            val explicit = reconciledFix?.matchedLandmarkName?.trim()?.takeIf { it.isNotEmpty() }
            val topWaypoint = comparableWaypoints.firstOrNull()?.name?.trim()?.takeIf { it.isNotEmpty() }
            val groundedStreet = reconciledFix?.streetAddress?.trim()?.takeIf { it.isNotEmpty() }
            return explicit ?: topWaypoint ?: groundedStreet
        }

    /**
     * Calm plain-English grounding sentence synthesized strictly from verified OpenStreetMap data
     * on hosted matches; `null` on fallback so matches are never fabricated.
     */
    val groundingSentence: String?
        get() = if (!isHostedReconciled) {
            null
        } else {
            reconciledFix?.groundingSentence?.trim()?.takeIf { it.isNotEmpty() }
                ?: buildVerifiedGroundingSentence(
                    topWaypoint = comparableWaypoints.firstOrNull(),
                    street = visibleStreetAddress,
                    headingLabel = compassHeadingLabel
                )
        }

    /**
     * Human-readable spatial reconciliation status badge shown on the dark/pink HUD when active.
     */
    val reconciliationStatusText: String?
        get() = when {
            isReconciling || isResolving -> "Take your time — reconciling spatial fix…"
            isHostedReconciled -> {
                val pct = confidencePercent ?: 0
                val accPart = accuracyRadiusMeters?.let { " · ±${it} m" }.orEmpty()
                "Spatial match verified ($pct%$accPart)"
            }
            locationSource == LocationSource.RAW_GPS_FALLBACK || isLocalGpsFallback -> {
                val headingPart = compassHeadingLabel?.let { " · Heading $it" }.orEmpty()
                "Local GPS fallback$headingPart · Take your time"
            }
            else -> null
        }

    /**
     * Convenience property evaluating subsystem tiles against the current wall-clock time.
     */
    val methodologyTiles: List<MethodologyTileState>
        get() = methodologyTilesAt(System.currentTimeMillis())

    /**
     * Evaluates truthful, freshness-aware subsystem health states at [nowEpochMs] using a
     * 2-minute ([FIX_FRESHNESS_WINDOW_MS]) freshness window.
     */
    fun methodologyTilesAt(
        nowEpochMs: Long = lastFixRecordedEpochMs ?: 0L
    ): List<MethodologyTileState> {
        val fixTs = lastFixRecordedEpochMs
        val hasFreshFix = resolvedLocation != null &&
            fixTs != null &&
            (nowEpochMs - fixTs) in 0L..FIX_FRESHNESS_WINDOW_MS
        val isHostedFresh = isHostedReconciled && hasFreshFix
        return listOf(
            MethodologyTileState(MethodologyTileId.GPS, computeGpsHealth(hasFreshFix)),
            MethodologyTileState(MethodologyTileId.IMU, computeImuHealth()),
            MethodologyTileState(MethodologyTileId.OSM, computeOsmHealth(isHostedFresh)),
            MethodologyTileState(MethodologyTileId.VIS, computeVisHealth(isHostedFresh)),
            MethodologyTileState(MethodologyTileId.W3W, computeW3wHealth(hasFreshFix))
        )
    }

    private fun computeGpsHealth(hasFreshFix: Boolean): MethodologyHealth = when {
        consentGranted && hasLocationPermission && hasFreshFix -> MethodologyHealth.ACTIVE
        consentGranted && hasLocationPermission -> MethodologyHealth.STANDBY_OR_FALLBACK
        else -> MethodologyHealth.INACTIVE
    }

    private fun computeImuHealth(): MethodologyHealth = when {
        consentGranted && !isCompassUnavailable && compassHeadingDegrees != null ->
            MethodologyHealth.ACTIVE
        consentGranted && !isCompassUnavailable -> MethodologyHealth.STANDBY_OR_FALLBACK
        else -> MethodologyHealth.INACTIVE
    }

    private fun computeOsmHealth(isHostedFresh: Boolean): MethodologyHealth = when {
        consentGranted && !isOffline && isHostedFresh -> MethodologyHealth.ACTIVE
        consentGranted -> MethodologyHealth.STANDBY_OR_FALLBACK
        else -> MethodologyHealth.INACTIVE
    }

    private fun computeVisHealth(isHostedFresh: Boolean): MethodologyHealth {
        val serverAttestedVisual = reconciledFix?.visualFrameUsed == true &&
            reconciledFix.reconciliationMode == ReconciliationMode.VISUAL_AND_OSM
        return when {
            consentGranted && isHostedFresh && serverAttestedVisual ->
                MethodologyHealth.ACTIVE
            consentGranted && hasCameraPermission -> MethodologyHealth.STANDBY_OR_FALLBACK
            else -> MethodologyHealth.INACTIVE
        }
    }

    private fun computeW3wHealth(hasFreshFix: Boolean): MethodologyHealth {
        val decision = what3wordsDisplayDecision
        val hasUsableWords = decision is What3WordsDisplayDecision.Exact ||
            decision is What3WordsDisplayDecision.ApproxAreaCentre
        val isWithheldWide = decision is What3WordsDisplayDecision.WithheldWideAccuracy
        val hasRawWords = !resolvedLocation?.what3words.isNullOrBlank()
        return when {
            consentGranted && hasUsableWords && hasFreshFix -> MethodologyHealth.ACTIVE
            consentGranted &&
                (isWhat3wordsExhausted || hasWhat3wordsByok || hasRawWords || isWithheldWide) ->
                MethodologyHealth.STANDBY_OR_FALLBACK
            else -> MethodologyHealth.INACTIVE
        }
    }
}

private fun buildVerifiedGroundingSentence(
    topWaypoint: ComparableWaypoint?,
    street: String?,
    headingLabel: String?
): String? {
    val headingSuffix = headingLabel?.let { ", facing $it." } ?: "."
    return when {
        topWaypoint != null -> {
            val distanceM = topWaypoint.distanceMeters.roundToInt()
            val nearStreet = if (street != null && !street.equals(topWaypoint.name, ignoreCase = true)) {
                " near $street"
            } else {
                ""
            }
            "Take your time. Matched ${topWaypoint.name} ($distanceM m away)$nearStreet$headingSuffix"
        }
        street != null -> "Take your time. Matched $street$headingSuffix"
        else -> null
    }
}

/**
 * Pure state reducer applying a verified [location] and incrementing [GuidanceUiState.mapCenterTrigger]
 * so the OSMDroid map centers and zooms to street level (`~17`) immediately.
 */
internal fun GuidanceUiState.withLocationCentered(
    location: ResolvedLocation,
    recordedAtEpochMs: Long = System.currentTimeMillis(),
    isExplicitUserCapture: Boolean = true
): GuidanceUiState {
    val hysteresis = What3WordsHysteresisPolicy.evaluate(
        previousAnchor = acceptedW3wAnchor,
        candidate = What3WordsFixCandidate(
            latitude = location.latitude,
            longitude = location.longitude,
            accuracyMeters = location.confidenceMeters.toFloat(),
            candidateWords = location.what3words,
            isExplicitUserCapture = isExplicitUserCapture
        )
    )
    return copy(
        resolvedLocation = location.copy(what3words = hysteresis.effectiveWords),
        acceptedW3wAnchor = hysteresis.updatedAnchor,
        lastFixRecordedEpochMs = recordedAtEpochMs,
        mapCenterTrigger = mapCenterTrigger + 1L
    )
}

/**
 * Pure state reducer applying a hosted or fallback [ReconciledFix] from `maya-spatial-edge`,
 * centering the OSMDroid map, recording fix timestamp, applying `what3words` drift hysteresis,
 * and suppressing unverified landmarks on fallback.
 */
internal fun GuidanceUiState.withReconciledFix(
    fix: ReconciledFix,
    recordedAtEpochMs: Long = System.currentTimeMillis(),
    activeQuotaWarningDialog: QuotaWarningDialogUiModel? = this.activeQuotaWarningDialog,
    isExplicitUserCapture: Boolean = true
): GuidanceUiState {
    val isHosted = fix.locationSource == LocationSource.HOSTED_RECONCILED
    val attestedVisual = isHosted &&
        fix.visualFrameUsed &&
        fix.reconciliationMode == ReconciliationMode.VISUAL_AND_OSM
    val mappedSource = when {
        attestedVisual -> ResolutionSource.VISUAL_AND_TELEMETRY_FUSION
        isHosted -> ResolutionSource.TELEMETRY_REFINED
        else -> ResolutionSource.GPS_ANCHORED
    }
    val resolvedStreet = if (isHosted) {
        fix.streetAddress ?: resolvedLocation?.streetAddress
    } else {
        null
    }
    val hysteresis = What3WordsHysteresisPolicy.evaluate(
        previousAnchor = acceptedW3wAnchor,
        candidate = What3WordsFixCandidate(
            latitude = fix.latitude,
            longitude = fix.longitude,
            accuracyMeters = fix.accuracyMeters,
            candidateWords = fix.what3words,
            isExplicitUserCapture = isExplicitUserCapture
        )
    )
    val effectiveFix = fix.copy(what3words = hysteresis.effectiveWords)
    val verifiedWaypoints = if (isHosted) effectiveFix.comparableWaypoints else emptyList()
    val updatedLocation = ResolvedLocation(
        latitude = effectiveFix.latitude,
        longitude = effectiveFix.longitude,
        confidenceMeters = effectiveFix.accuracyMeters.toDouble(),
        latLonDisplay = TelemetryValidators.formatLatLon(effectiveFix.latitude, effectiveFix.longitude),
        streetAddress = resolvedStreet,
        what3words = hysteresis.effectiveWords,
        resolutionSource = mappedSource
    )
    val w3wExhausted = effectiveFix.quotaStatus?.what3wordsExhausted == true ||
        effectiveFix.quotaFailure?.exhaustedService == QuotaChannel.WHAT3WORDS ||
        (!isHosted && hysteresis.effectiveWords.isNullOrBlank())
    return copy(
        isResolving = false,
        isReconciling = false,
        resolvedLocation = updatedLocation,
        reconciledFix = effectiveFix,
        acceptedW3wAnchor = hysteresis.updatedAnchor,
        comparableWaypoints = verifiedWaypoints,
        locationSource = effectiveFix.locationSource,
        lastFixRecordedEpochMs = recordedAtEpochMs,
        mapCenterTrigger = mapCenterTrigger + 1L,
        isWhat3wordsExhausted = w3wExhausted,
        activeQuotaWarningDialog = activeQuotaWarningDialog,
        errorDialogMessage = null,
        quotaDialogUrl = null,
        quotaReasonDetail = null
    )
}

/**
 * Pure state reducer mapping any [GuidanceError] into specific, user-safe diagnostic UI recovery.
 */
internal fun GuidanceUiState.withResolutionFailure(
    error: GuidanceError
): GuidanceUiState = when (error) {
    is GuidanceError.EdgeQuotaExceeded -> copy(
        isResolving = false,
        isReconciling = false,
        capturedThumbnail = null,
        quotaDialogUrl = error.keySetupUrl,
        quotaReasonDetail = GuidanceErrorFormatter.toUserMessage(error),
        errorDialogMessage = null
    )
    is GuidanceError.PermissionDenied,
    is GuidanceError.PermissionPermanentlyDenied -> copy(
        isResolving = false,
        isReconciling = false,
        capturedThumbnail = null,
        permissionMessage = GuidanceViewModel.PERMISSION_DENIED_MESSAGE
    )
    else -> copy(
        isResolving = false,
        isReconciling = false,
        capturedThumbnail = null,
        errorDialogMessage = GuidanceErrorFormatter.toUserMessage(error)
    )
}

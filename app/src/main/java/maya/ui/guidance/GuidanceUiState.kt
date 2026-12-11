package maya.ui.guidance

import maya.domain.model.GuidanceError
import maya.domain.model.GuidanceErrorFormatter
import maya.domain.model.ResolutionSource
import maya.domain.model.ResolvedLocation
import maya.domain.model.TelemetryValidators
import maya.domain.reconcile.ComparableWaypoint
import maya.domain.reconcile.LocationSource
import maya.domain.reconcile.ReconciledFix

private const val PERCENT_MULTIPLIER = 100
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
    val hasCameraPermission: Boolean = false,
    val hasLocationPermission: Boolean = false,
    val isPermissionPermanentlyDenied: Boolean = false,
    val permissionMessage: String? = null,
    val isCameraFrameVisible: Boolean = false,
    val isResolving: Boolean = false,
    val isReconciling: Boolean = false,
    val isAboutSheetVisible: Boolean = false,
    val capturedThumbnail: GrayscaleThumbnail? = null,
    val resolvedLocation: ResolvedLocation? = null,
    val reconciledFix: ReconciledFix? = null,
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
    val quotaReasonDetail: String? = null
) {
    /**
     * True when both Camera and Location runtime permissions are granted for full visual capture.
     */
    val hasRequiredPermissions: Boolean
        get() = hasCameraPermission && hasLocationPermission

    /**
     * Non-emergency UI interaction lock: disables Find Me, Camera, & Settings while resolving or reconciling.
     */
    val isFindMeEnabled: Boolean
        get() = consentGranted && !isResolving && !isReconciling

    /**
     * Non-empty resolved street address, or null (hidden in UI) when empty/unresolved.
     */
    val visibleStreetAddress: String?
        get() = resolvedLocation?.streetAddress?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * Secondary readout slot: hidden before first resolution; once resolved displays
     * `///word.word.word` when what3words BYOK is configured and resolved, or falls back to lat/lon.
     */
    val secondaryLocationReadout: String?
        get() {
            val location = resolvedLocation ?: return null
            val w3w = location.what3words?.trim()?.takeIf { it.isNotEmpty() }
            return if (hasWhat3wordsByok && w3w != null) w3w else location.latLonDisplay
        }

    /**
     * Human-readable spatial reconciliation status badge shown on the dark/pink HUD when active.
     */
    val reconciliationStatusText: String?
        get() = when {
            isReconciling || isResolving -> "Reconciling spatial fix…"
            locationSource == LocationSource.HOSTED_RECONCILED -> {
                val pct = ((reconciledFix?.confidenceScore ?: 0f) * PERCENT_MULTIPLIER).toInt()
                "Hosted reconciled ($pct% · ${comparableWaypoints.size} waypoints)"
            }
            locationSource == LocationSource.RAW_GPS_FALLBACK ->
                "Local GPS fallback — live GPS & compass active"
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
        val isHostedFresh = locationSource == LocationSource.HOSTED_RECONCILED && hasFreshFix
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

    private fun computeVisHealth(isHostedFresh: Boolean): MethodologyHealth = when {
        consentGranted && isHostedFresh && reconciledFix?.visualFrameSubmitted == true ->
            MethodologyHealth.ACTIVE
        consentGranted && hasCameraPermission -> MethodologyHealth.STANDBY_OR_FALLBACK
        else -> MethodologyHealth.INACTIVE
    }

    private fun computeW3wHealth(hasFreshFix: Boolean): MethodologyHealth {
        val hasResolvedWords = hasWhat3wordsByok && !resolvedLocation?.what3words.isNullOrBlank()
        return when {
            consentGranted && hasResolvedWords && hasFreshFix -> MethodologyHealth.ACTIVE
            consentGranted && hasWhat3wordsByok -> MethodologyHealth.STANDBY_OR_FALLBACK
            else -> MethodologyHealth.INACTIVE
        }
    }
}

/**
 * Pure state reducer applying a verified [location] and incrementing [GuidanceUiState.mapCenterTrigger]
 * so the OSMDroid map centers and zooms to street level (`~17`) immediately.
 */
internal fun GuidanceUiState.withLocationCentered(
    location: ResolvedLocation,
    recordedAtEpochMs: Long = System.currentTimeMillis()
): GuidanceUiState = copy(
    resolvedLocation = location,
    lastFixRecordedEpochMs = recordedAtEpochMs,
    mapCenterTrigger = mapCenterTrigger + 1L
)

/**
 * Pure state reducer applying a hosted or fallback [ReconciledFix] from `maya-spatial-edge`,
 * centering the OSMDroid map, recording fix timestamp, and exposing [ComparableWaypoint] markers.
 */
internal fun GuidanceUiState.withReconciledFix(
    fix: ReconciledFix,
    recordedAtEpochMs: Long = System.currentTimeMillis()
): GuidanceUiState {
    val mappedSource = when {
        fix.locationSource == LocationSource.HOSTED_RECONCILED && fix.visualFrameSubmitted ->
            ResolutionSource.VISUAL_AND_TELEMETRY_FUSION
        fix.locationSource == LocationSource.HOSTED_RECONCILED ->
            ResolutionSource.TELEMETRY_REFINED
        else -> ResolutionSource.GPS_ANCHORED
    }
    val updatedLocation = ResolvedLocation(
        latitude = fix.latitude,
        longitude = fix.longitude,
        confidenceMeters = fix.accuracyMeters.toDouble(),
        latLonDisplay = TelemetryValidators.formatLatLon(fix.latitude, fix.longitude),
        streetAddress = resolvedLocation?.streetAddress,
        what3words = fix.what3words,
        resolutionSource = mappedSource
    )
    return copy(
        isResolving = false,
        isReconciling = false,
        capturedThumbnail = null,
        resolvedLocation = updatedLocation,
        reconciledFix = fix,
        comparableWaypoints = fix.comparableWaypoints,
        locationSource = fix.locationSource,
        lastFixRecordedEpochMs = recordedAtEpochMs,
        mapCenterTrigger = mapCenterTrigger + 1L,
        errorDialogMessage = null,
        quotaDialogUrl = null,
        quotaReasonDetail = null
    )
}

/**
 * Pure state reducer mapping any [GuidanceError] into specific, user-safe diagnostic UI recovery:
 * unlocks UI, hides spinner, purges unconfirmed thumbnail, preserves any verified map marker,
 * and opens either the HTTP 429 quota dialog or the specific diagnostic error dialog.
 *
 * Verified by:
 * - GuidanceViewModelTest.`capture failure preserves prior fix shows error dialog and OK cleans up thumbnail`
 * - GuidanceViewModelTest.`HTTP 429 EdgeQuotaExceeded clears thumbnail unlocks UI and opens quota dialog`
 * - GuidanceViewModelTest.`surfaces specific diagnostic errors for 403 API key rejection and indoor GPS timeout`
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

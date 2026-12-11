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
        result = 31 * result + heightPx
        result = 31 * result + argbPixels.contentHashCode()
        return result
    }
}

/**
 * Single immutable UI state for [GuidanceScreen] following Unidirectional Data Flow (UDF).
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
    val capturedThumbnail: GrayscaleThumbnail? = null,
    val resolvedLocation: ResolvedLocation? = null,
    val reconciledFix: ReconciledFix? = null,
    val comparableWaypoints: List<ComparableWaypoint> = emptyList(),
    val locationSource: LocationSource? = null,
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
     * Non-emergency UI interaction lock: disables Find Me & settings while resolving or reconciling.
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
            isReconciling -> "Reconciling spatial fix…"
            locationSource == LocationSource.HOSTED_RECONCILED -> {
                val pct = ((reconciledFix?.confidenceScore ?: 0f) * PERCENT_MULTIPLIER).toInt()
                "Hosted reconciled ($pct% · ${comparableWaypoints.size} waypoints)"
            }
            locationSource == LocationSource.RAW_GPS_FALLBACK ->
                "Local GPS fallback — live GPS & compass active"
            else -> null
        }
}

/**
 * Pure state reducer applying a verified [location] and incrementing [GuidanceUiState.mapCenterTrigger]
 * so the OSMDroid map centers and zooms to street level (`~17`) immediately.
 *
 * Verified by:
 * - GuidanceViewModelTest.`Find Me immediately centers map on GPS fix before taking picture`
 * - GuidanceViewModelTest.`taking picture shows thumbnail then updates map`
 */
internal fun GuidanceUiState.withLocationCentered(
    location: ResolvedLocation
): GuidanceUiState = copy(
    resolvedLocation = location,
    mapCenterTrigger = mapCenterTrigger + 1L
)

/**
 * Pure state reducer applying a hosted or fallback [ReconciledFix] from `maya-spatial-edge`,
 * centering the OSMDroid map and exposing [ComparableWaypoint] markers.
 *
 * Verified by:
 * - GuidanceViewModelTest.`hosted no-photo Find Me reconciles pin and comparable waypoints`
 * - GuidanceViewModelTest.`hosted reconciliation offline fallback keeps RAW_GPS_FALLBACK without error dialog`
 */
internal fun GuidanceUiState.withReconciledFix(
    fix: ReconciledFix
): GuidanceUiState {
    val updatedLocation = ResolvedLocation(
        latitude = fix.latitude,
        longitude = fix.longitude,
        confidenceMeters = fix.accuracyMeters.toDouble(),
        latLonDisplay = TelemetryValidators.formatLatLon(fix.latitude, fix.longitude),
        streetAddress = resolvedLocation?.streetAddress,
        what3words = resolvedLocation?.what3words,
        resolutionSource = if (fix.locationSource == LocationSource.HOSTED_RECONCILED) {
            ResolutionSource.VISUAL_AND_TELEMETRY_FUSION
        } else {
            ResolutionSource.GPS_ANCHORED
        }
    )
    return copy(
        isResolving = false,
        isReconciling = false,
        capturedThumbnail = null,
        resolvedLocation = updatedLocation,
        reconciledFix = fix,
        comparableWaypoints = fix.comparableWaypoints,
        locationSource = fix.locationSource,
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

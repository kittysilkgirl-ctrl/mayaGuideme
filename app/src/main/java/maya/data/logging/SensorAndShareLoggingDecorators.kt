package maya.data.logging

import maya.data.logging.OperationalLogSanitizer.sanitize
import maya.domain.camera.CameraCaptureGateway
import maya.domain.image.EncodedSpatialImage
import maya.domain.location.CellularTelemetryProvider
import maya.domain.location.LocationProvider
import maya.domain.location.NetworkConnectivityProvider
import maya.domain.model.CellularTelemetry
import maya.domain.model.GpsFix
import maya.domain.model.GuidanceResult
import maya.domain.share.CapturedShareBundle
import maya.domain.share.ShareDispatchOutcome
import maya.domain.share.ShareDispatchRequest
import maya.domain.share.ShareImageProfile
import maya.domain.share.ShareIntentDispatcher
import maya.domain.share.ShareSnapshotCapturer

/**
 * Kotlin `by`-delegation logging decorator for [LocationProvider] (`FusedLocationProvider`).
 */
class LoggingLocationProvider(
    private val delegate: LocationProvider,
    private val log: OperationalLogSink = DefaultLogcatSink
) : LocationProvider by delegate {

    override fun isLocationEnabled(): Boolean {
        log(MAYA_OPERATIONAL_LOG_TAG, "LocationProvider.isLocationEnabled()")
        return delegate.isLocationEnabled()
    }

    override suspend fun getCurrentFix(
        maxAgeMs: Long,
        timeoutMs: Long
    ): GuidanceResult<GpsFix> {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "LocationProvider.getCurrentFix(maxAgeMs=$maxAgeMs, timeoutMs=$timeoutMs)"
        )
        return delegate.getCurrentFix(maxAgeMs, timeoutMs)
    }
}

/**
 * Kotlin `by`-delegation logging decorator for [CellularTelemetryProvider].
 */
class LoggingCellularTelemetryProvider(
    private val delegate: CellularTelemetryProvider,
    private val log: OperationalLogSink = DefaultLogcatSink
) : CellularTelemetryProvider by delegate {

    override suspend fun collectCellularTelemetry(timeoutMs: Long): CellularTelemetry? {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "CellularTelemetryProvider.collectCellularTelemetry(timeoutMs=$timeoutMs)"
        )
        return delegate.collectCellularTelemetry(timeoutMs)
    }
}

/**
 * Kotlin `by`-delegation logging decorator for [NetworkConnectivityProvider].
 */
class LoggingNetworkConnectivityProvider(
    private val delegate: NetworkConnectivityProvider,
    private val log: OperationalLogSink = DefaultLogcatSink
) : NetworkConnectivityProvider by delegate {

    override fun isOnline(): Boolean {
        log(MAYA_OPERATIONAL_LOG_TAG, "NetworkConnectivityProvider.isOnline()")
        return delegate.isOnline()
    }

    override fun currentTransportType(): String {
        log(MAYA_OPERATIONAL_LOG_TAG, "NetworkConnectivityProvider.currentTransportType()")
        return delegate.currentTransportType()
    }
}

/**
 * Kotlin `by`-delegation logging decorator for [CameraCaptureGateway].
 */
class LoggingCameraCaptureGateway(
    private val delegate: CameraCaptureGateway,
    private val log: OperationalLogSink = DefaultLogcatSink
) : CameraCaptureGateway by delegate {

    override suspend fun captureAndProcess(): GuidanceResult<EncodedSpatialImage> {
        log(MAYA_OPERATIONAL_LOG_TAG, "CameraCaptureGateway.captureAndProcess()")
        return delegate.captureAndProcess()
    }
}

/**
 * Kotlin `by`-delegation logging decorator for [ShareSnapshotCapturer].
 */
class LoggingShareSnapshotCapturer(
    private val delegate: ShareSnapshotCapturer,
    private val log: OperationalLogSink = DefaultLogcatSink
) : ShareSnapshotCapturer by delegate {

    override suspend fun captureShareBundle(
        profile: ShareImageProfile,
        hasCameraPermission: Boolean
    ): CapturedShareBundle {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "ShareSnapshotCapturer.captureShareBundle(" +
                "profile=$profile, hasCameraPermission=$hasCameraPermission)"
        )
        return delegate.captureShareBundle(profile, hasCameraPermission)
    }
}

/**
 * Kotlin `by`-delegation logging decorator for [ShareIntentDispatcher].
 */
class LoggingShareIntentDispatcher(
    private val delegate: ShareIntentDispatcher,
    private val log: OperationalLogSink = DefaultLogcatSink
) : ShareIntentDispatcher by delegate {

    override suspend fun dispatchShare(request: ShareDispatchRequest): ShareDispatchOutcome {
        log(
            MAYA_OPERATIONAL_LOG_TAG,
            "ShareIntentDispatcher.dispatchShare(request=${sanitize(request)})"
        )
        return delegate.dispatchShare(request)
    }
}

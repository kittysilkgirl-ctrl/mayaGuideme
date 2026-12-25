package com.mayaguideme.service.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import java.util.concurrent.ExecutionException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

data class RawCaptureFrame(
    val bitmap: Bitmap,
    val captureEpochMs: Long
)

/**
 * Abstraction over CameraX frame capture and preview binding, enabling Dependency Inversion
 * across gateways, share snapshot capturers, Compose overlays, and unit tests.
 */
interface CameraCapturePort {
    val imageCapture: ImageCapture

    suspend fun captureRawFrame(): RawCaptureFrame

    suspend fun captureOneShotFrame(
        lifecycleOwner: LifecycleOwner,
        cameraSelector: CameraSelector
    ): RawCaptureFrame
}

class CameraCaptureService(
    private val context: Context,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main
) : CameraCapturePort {
    override val imageCapture: ImageCapture = ImageCapture.Builder()
        .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
        .setFlashMode(ImageCapture.FLASH_MODE_OFF)
        .build()

    override suspend fun captureRawFrame(): RawCaptureFrame = takePictureFrom(imageCapture)

    /**
     * Binds [cameraSelector] (e.g. [CameraSelector.DEFAULT_FRONT_CAMERA]) for a single upright
     * frame capture, cleanly unbinding any active rear use cases first and unbinding in `finally`
     * afterwards so CameraX sessions never collide or leak (`maya-send-me.yaml` Scenarios 1, 2, 5).
     */
    override suspend fun captureOneShotFrame(
        lifecycleOwner: LifecycleOwner,
        cameraSelector: CameraSelector
    ): RawCaptureFrame {
        val provider = awaitCameraProvider()
        val oneShotCapture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setFlashMode(ImageCapture.FLASH_MODE_OFF)
            .build()

        withContext(mainDispatcher) {
            check(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                "LifecycleOwner is not active for front camera capture"
            }
            check(provider.hasCamera(cameraSelector)) {
                "Requested camera lens is unavailable on this device"
            }
            provider.unbindAll()
            provider.bindToLifecycle(lifecycleOwner, cameraSelector, oneShotCapture)
        }

        return try {
            takePictureFrom(oneShotCapture)
        } finally {
            withContext(mainDispatcher + NonCancellable) {
                provider.unbind(oneShotCapture)
            }
        }
    }

    private suspend fun awaitCameraProvider(): ProcessCameraProvider =
        suspendCancellableCoroutine { continuation ->
            val future = ProcessCameraProvider.getInstance(context)
            future.addListener(
                { resolveCameraProviderFuture(future, continuation) },
                ContextCompat.getMainExecutor(context)
            )
        }

    private fun resolveCameraProviderFuture(
        future: com.google.common.util.concurrent.ListenableFuture<ProcessCameraProvider>,
        continuation: kotlinx.coroutines.CancellableContinuation<ProcessCameraProvider>
    ) {
        try {
            val provider = future.get()
            if (continuation.isActive) continuation.resume(provider)
        } catch (e: ExecutionException) {
            if (continuation.isActive) continuation.resumeWithException(e.cause ?: e)
        } catch (e: InterruptedException) {
            if (continuation.isActive) continuation.resumeWithException(e)
        }
    }

    private suspend fun takePictureFrom(targetCapture: ImageCapture): RawCaptureFrame =
        suspendCancellableCoroutine { continuation ->
            targetCapture.takePicture(
                ContextCompat.getMainExecutor(context),
                object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        handleCapturedImageProxy(image, continuation)
                    }

                    override fun onError(exception: ImageCaptureException) {
                        if (continuation.isActive) continuation.resumeWithException(exception)
                    }
                }
            )
        }

    private fun handleCapturedImageProxy(
        image: ImageProxy,
        continuation: kotlinx.coroutines.CancellableContinuation<RawCaptureFrame>
    ) {
        val captureEpochMs = System.currentTimeMillis()
        try {
            val uprightBitmap = image.toUprightBitmap()
            if (continuation.isActive) {
                continuation.resume(
                    RawCaptureFrame(bitmap = uprightBitmap, captureEpochMs = captureEpochMs)
                )
            } else {
                uprightBitmap.recycle()
            }
        } catch (e: IllegalArgumentException) {
            if (continuation.isActive) continuation.resumeWithException(e)
        } catch (e: IllegalStateException) {
            if (continuation.isActive) continuation.resumeWithException(e)
        } finally {
            image.close()
        }
    }

    private fun ImageProxy.toUprightBitmap(): Bitmap {
        val rawBitmap = this.toBitmap()
        val rotationDegrees = this.imageInfo.rotationDegrees
        if (rotationDegrees == 0) return rawBitmap

        val matrix = Matrix().apply {
            postRotate(rotationDegrees.toFloat())
        }
        val rotatedBitmap = Bitmap.createBitmap(
            rawBitmap,
            0,
            0,
            rawBitmap.width,
            rawBitmap.height,
            matrix,
            true
        )
        if (rotatedBitmap !== rawBitmap) {
            rawBitmap.recycle()
        }
        return rotatedBitmap
    }
}

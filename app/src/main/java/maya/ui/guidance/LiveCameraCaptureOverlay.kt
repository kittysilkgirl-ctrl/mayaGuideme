package maya.ui.guidance

import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.mayaguideme.service.camera.CameraCaptureService
import java.util.concurrent.ExecutionException
import maya.R

private const val SCRIM_ALPHA = 0.72f

/**
 * Live CameraX capture frame overlaid on [GuidanceScreen] with grounding instructions
 * and `'Take Picture'` CTA. Binds strictly to [LocalLifecycleOwner] and unbinds on dispose
 * so camera sessions never leak or lock.
 *
 * Hardware/UI-verified on Pixel 8 Pro.
 */
@Composable
fun LiveCameraCaptureOverlay(
    cameraCaptureService: CameraCaptureService,
    onTakePicture: () -> Unit,
    onDismiss: () -> Unit,
    onCameraBindError: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val previewView = remember(context) {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }
    var isBound by remember { mutableStateOf(false) }

    BindCameraPreviewEffect(
        cameraCaptureService = cameraCaptureService,
        previewView = previewView,
        onBoundChanged = { isBound = it },
        onCameraBindError = onCameraBindError
    )

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background.copy(alpha = SCRIM_ALPHA))
            .padding(16.dp),
        contentAlignment = Alignment.Center
    ) {
        LiveCameraCaptureCard(
            previewView = previewView,
            isBound = isBound,
            onTakePicture = onTakePicture,
            onDismiss = onDismiss
        )
    }
}

/**
 * Binds CameraX [Preview] and [CameraCaptureService.imageCapture] to [LocalLifecycleOwner]
 * and unbinds deterministically on dispose.
 *
 * Hardware/UI-verified on Pixel 8 Pro.
 */
@Composable
private fun BindCameraPreviewEffect(
    cameraCaptureService: CameraCaptureService,
    previewView: PreviewView,
    onBoundChanged: (Boolean) -> Unit,
    onCameraBindError: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(lifecycleOwner, cameraCaptureService, previewView) {
        var boundProvider: ProcessCameraProvider? = null
        val providerFuture = ProcessCameraProvider.getInstance(context)
        val executor = ContextCompat.getMainExecutor(context)

        providerFuture.addListener(
            {
                try {
                    val provider = providerFuture.get()
                    val previewUseCase = Preview.Builder().build().apply {
                        surfaceProvider = previewView.surfaceProvider
                    }
                    provider.unbindAll()
                    provider.bindToLifecycle(
                        lifecycleOwner,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        previewUseCase,
                        cameraCaptureService.imageCapture
                    )
                    boundProvider = provider
                    onBoundChanged(true)
                } catch (_: ExecutionException) {
                    onBoundChanged(false)
                    onCameraBindError()
                } catch (_: InterruptedException) {
                    onBoundChanged(false)
                    onCameraBindError()
                } catch (_: IllegalStateException) {
                    onBoundChanged(false)
                    onCameraBindError()
                } catch (_: IllegalArgumentException) {
                    onBoundChanged(false)
                    onCameraBindError()
                }
            },
            executor
        )

        onDispose {
            onBoundChanged(false)
            boundProvider?.unbindAll()
        }
    }
}

/**
 * Renders the grounding prompt, live camera [PreviewView], and `'Take Picture'` / `'Close'` controls.
 *
 * Hardware/UI-verified on Pixel 8 Pro.
 */
@Composable
private fun LiveCameraCaptureCard(
    previewView: PreviewView,
    isBound: Boolean,
    onTakePicture: () -> Unit,
    onDismiss: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 8.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = stringResource(id = R.string.grounding_default_prompt),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = "Point your camera at a nearby feature such as a road sign or storefront, " +
                    "then tap Take Picture to establish your location.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = "Orientation aid only — always contact emergency services directly in an emergency.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary
            )
            AndroidView(
                factory = { previewView },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(280.dp)
                    .clip(RoundedCornerShape(12.dp))
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onDismiss) {
                    Text("Close")
                }
                Button(
                    onClick = onTakePicture,
                    enabled = isBound
                ) {
                    Text("Take Picture")
                }
            }
        }
    }
}

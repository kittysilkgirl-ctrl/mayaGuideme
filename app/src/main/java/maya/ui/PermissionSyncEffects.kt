package maya.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import maya.ui.guidance.GuidanceViewModel
import maya.ui.onboarding.OnboardingStep

internal data class PermissionSyncConfig(
    val onboardingStep: OnboardingStep,
    val isByokDialogOpen: Boolean,
    val hasPromptedOnLaunch: Boolean,
    val isPromptInFlight: Boolean,
    val isPermanentlyDenied: Boolean
)

internal data class PermissionSyncActions(
    val onMarkPrompted: () -> Unit,
    val onLaunchRequest: (Boolean, Boolean) -> Unit,
    val onPermissionsAlreadyResolved: () -> Unit
)

@Composable
internal fun SyncGuidancePermissionsEffect(
    activity: ComponentActivity,
    config: PermissionSyncConfig,
    actions: PermissionSyncActions,
    guidanceViewModel: GuidanceViewModel
) {
    val lifecycleOwner = LocalLifecycleOwner.current

    LaunchedEffect(config.onboardingStep, config.isByokDialogOpen) {
        if (config.isByokDialogOpen) return@LaunchedEffect
        syncLaunchPermissions(activity, config, actions, guidanceViewModel)
    }

    DisposableEffect(lifecycleOwner, config.isByokDialogOpen, config.isPromptInFlight) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && !config.isByokDialogOpen && !config.isPromptInFlight) {
                syncResumePermissions(activity, config, guidanceViewModel)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
}

private fun syncLaunchPermissions(
    activity: ComponentActivity,
    config: PermissionSyncConfig,
    actions: PermissionSyncActions,
    guidanceViewModel: GuidanceViewModel
) {
    val cameraGranted = isPermissionGranted(activity, Manifest.permission.CAMERA)
    val locationGranted = hasAnyLocationPermission(activity)
    if (cameraGranted && locationGranted) {
        guidanceViewModel.onPermissionsUpdated(
            hasCameraPermission = true,
            hasLocationPermission = true,
            isPermanentlyDenied = false
        )
        actions.onPermissionsAlreadyResolved()
    } else if (!config.hasPromptedOnLaunch) {
        actions.onMarkPrompted()
        actions.onLaunchRequest(cameraGranted, locationGranted)
    }
}

private fun syncResumePermissions(
    activity: ComponentActivity,
    config: PermissionSyncConfig,
    guidanceViewModel: GuidanceViewModel
) {
    val cameraGranted = isPermissionGranted(activity, Manifest.permission.CAMERA)
    val locationGranted = hasAnyLocationPermission(activity)
    val allGranted = cameraGranted && locationGranted
    if (allGranted || config.hasPromptedOnLaunch) {
        guidanceViewModel.onPermissionsUpdated(
            hasCameraPermission = cameraGranted,
            hasLocationPermission = locationGranted,
            isPermanentlyDenied = config.isPermanentlyDenied && !allGranted
        )
    }
}

internal fun reportPermissionResult(
    activity: ComponentActivity,
    results: Map<String, Boolean>,
    guidanceViewModel: GuidanceViewModel
) {
    val cameraGranted = results[Manifest.permission.CAMERA] == true ||
        isPermissionGranted(activity, Manifest.permission.CAMERA)
    val locationGranted = results[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
        results[Manifest.permission.ACCESS_COARSE_LOCATION] == true ||
        hasAnyLocationPermission(activity)
    val cameraPermDenied = !cameraGranted &&
        !ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.CAMERA)
    val locationPermDenied = !locationGranted &&
        !ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.ACCESS_FINE_LOCATION) &&
        !ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.ACCESS_COARSE_LOCATION)
    guidanceViewModel.onPermissionsUpdated(
        cameraGranted,
        locationGranted,
        cameraPermDenied || locationPermDenied
    )
}

internal fun hasAnyLocationPermission(activity: ComponentActivity): Boolean =
    isPermissionGranted(activity, Manifest.permission.ACCESS_FINE_LOCATION) ||
        isPermissionGranted(activity, Manifest.permission.ACCESS_COARSE_LOCATION)

internal fun isPermissionGranted(activity: ComponentActivity, permission: String): Boolean =
    ContextCompat.checkSelfPermission(activity, permission) == PackageManager.PERMISSION_GRANTED

internal val REQUIRED_PERMISSIONS = arrayOf(
    Manifest.permission.CAMERA,
    Manifest.permission.ACCESS_FINE_LOCATION,
    Manifest.permission.ACCESS_COARSE_LOCATION
)

package maya.ui.theme

import android.app.Activity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.colorResource
import androidx.core.view.WindowCompat
import maya.R

/**
 * Root Material 3 theme for Maya Guide Me bridging `res/values/colors.xml`
 * into the dark brand color scheme while enforcing dark status bar icons
 * (`isAppearanceLightStatusBars = true`) so clock, 5G, and battery indicators
 * remain high-contrast over light OSMDroid map tiles.
 *
 * Hardware/UI-verified on Pixel 8 Pro.
 */
@Composable
fun MayaTheme(
    content: @Composable () -> Unit
) {
    val colorScheme = darkColorScheme(
        primary = colorResource(id = R.color.maya_primary),
        primaryContainer = colorResource(id = R.color.maya_primary_variant),
        secondary = colorResource(id = R.color.maya_secondary),
        background = colorResource(id = R.color.maya_background_dark),
        surface = colorResource(id = R.color.maya_surface_dark),
        surfaceVariant = colorResource(id = R.color.maya_surface_dark),
        onPrimary = colorResource(id = R.color.maya_on_primary),
        onPrimaryContainer = colorResource(id = R.color.maya_on_primary),
        onSecondary = colorResource(id = R.color.maya_background_dark),
        onBackground = colorResource(id = R.color.maya_on_surface),
        onSurface = colorResource(id = R.color.maya_on_surface),
        error = colorResource(id = R.color.maya_error),
        onError = colorResource(id = R.color.maya_background_dark)
    )

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            (view.context as? Activity)?.window?.let { window ->
                WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = true
            }
        }
    }

    MaterialTheme(
        colorScheme = colorScheme,
        content = content
    )
}

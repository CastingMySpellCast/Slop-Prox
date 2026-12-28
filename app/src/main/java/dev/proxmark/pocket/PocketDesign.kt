package dev.proxmark.pocket

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density

/*
 * Fill for the Material color roles the extra palettes leave unset, and the helper that keeps
 * fixed-footprint chrome legible at large system font sizes. Colors, type and shapes of the app's
 * own look are in ui/Theme.kt.
 */

/**
 * Fills the Material roles a palette leaves out, using the palette's own colors, so text fields,
 * outlined buttons, switches and checkboxes stop falling back to Material's purple baseline.
 */
internal fun ColorScheme.completed(dark: Boolean): ColorScheme {
    val onAccent = if (dark) background else Color.White
    return copy(
        inversePrimary = primaryContainer,
        onSecondary = onAccent,
        tertiary = secondary,
        onTertiary = onAccent,
        tertiaryContainer = secondaryContainer,
        onTertiaryContainer = onSecondaryContainer,
        surfaceVariant = surfaceContainerHigh,
        surfaceTint = primary,
        inverseSurface = onSurface,
        inverseOnSurface = surface,
        error = if (dark) Color(0xFFFFB4AB) else Color(0xFFB3261E),
        onError = if (dark) Color(0xFF690005) else Color.White,
        errorContainer = if (dark) Color(0xFF5C1D18) else Color(0xFFFCE4E0),
        onErrorContainer = if (dark) Color(0xFFFFDAD6) else Color(0xFF5F1410),
        outline = lerp(outlineVariant, onSurfaceVariant, 0.75f),
        scrim = Color.Black,
        surfaceBright = if (dark) surfaceContainerHigh else surface,
        surfaceDim = if (dark) surface else surfaceContainerHigh,
        surfaceContainerHighest = lerp(surfaceContainerHigh, onSurface, 0.07f)
    )
}

/**
 * Caps the system font scale for content with a fixed footprint — tab labels, top-bar actions,
 * toolbars — so a reader's larger text setting can't force them to clip or wrap mid-word. Body
 * text and data outside these wrappers still scale all the way up.
 */
@Composable
fun CappedTextScale(max: Float = 1.3f, content: @Composable () -> Unit) {
    val current = LocalDensity.current
    if (current.fontScale <= max) {
        content()
    } else {
        CompositionLocalProvider(
            LocalDensity provides Density(current.density, max),
            content = content
        )
    }
}

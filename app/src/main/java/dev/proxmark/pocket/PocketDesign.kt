package dev.proxmark.pocket

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/*
 * Shared visual foundation: the type scale, the corner scale, the fill for the Material color roles
 * each palette leaves unset, and the helper that keeps fixed-footprint chrome legible at large
 * system font sizes. Wired into every screen through PocketTheme.
 */

internal val PocketShapes = Shapes(
    extraSmall = RoundedCornerShape(10.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

/** Material's defaults, nudged toward the app's tighter, more deliberate voice. */
internal val PocketTypography = Typography().run {
    copy(
        headlineSmall = headlineSmall.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-0.4).sp),
        titleLarge = titleLarge.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-0.3).sp),
        titleMedium = titleMedium.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-0.1).sp),
        titleSmall = titleSmall.copy(fontWeight = FontWeight.SemiBold, fontSize = 15.sp, letterSpacing = 0.sp),
        bodySmall = bodySmall.copy(fontSize = 13.sp, lineHeight = 18.sp, letterSpacing = 0.1.sp),
        labelMedium = labelMedium.copy(fontSize = 13.sp, lineHeight = 18.sp, letterSpacing = 0.sp),
        labelSmall = labelSmall.copy(fontSize = 12.sp, lineHeight = 16.sp, letterSpacing = 0.sp)
    )
}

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

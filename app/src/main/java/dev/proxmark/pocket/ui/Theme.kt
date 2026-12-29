package dev.proxmark.pocket.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// Design tokens. Screens read these through MaterialTheme, Space and Corner and never
// declare their own colors, font sizes or radii. See docs/UI.md.

object Space {
    /** Left and right screen margin. [Body] applies it. [ListRow] applies it itself so taps fill the width. */
    val edge = 20.dp
    /** Above a [SectionTitle]. */
    val section = 28.dp
    /** Above and below the content of a row. */
    val row = 14.dp
    /** Between neighboring controls. */
    val gap = 10.dp
}

object Corner {
    val panel = RoundedCornerShape(16.dp)
    val control = RoundedCornerShape(12.dp)
    val chip = RoundedCornerShape(9.dp)
}

// Neutral surfaces with one accent. The accent marks actions and measurements only.
// The 3D viewer repeats these values at the top of assets/viewer/viewer.css. A test compares them.
internal val lightColors = lightColorScheme(
    primary = Color(0xFFB23C0F), onPrimary = Color.White,
    primaryContainer = Color(0xFFF7E6DF), onPrimaryContainer = Color(0xFF5A1D05),
    secondary = Color(0xFF63605D), onSecondary = Color.White,
    secondaryContainer = Color(0xFFECEBEA), onSecondaryContainer = Color(0xFF1C1B1A),
    background = Color.White, onBackground = Color(0xFF1C1B1A),
    surface = Color.White, onSurface = Color(0xFF1C1B1A), onSurfaceVariant = Color(0xFF63605D),
    surfaceBright = Color.White, surfaceContainerLowest = Color.White, surfaceContainerLow = Color.White,
    surfaceContainer = Color(0xFFF5F5F4), surfaceContainerHigh = Color.White,
    surfaceContainerHighest = Color(0xFFECEBEA),
    outline = Color(0xFFC9C7C4), outlineVariant = Color(0xFFE7E5E3),
    tertiary = Color(0xFF2E7D5B), onTertiary = Color.White,
    tertiaryContainer = Color(0xFFDDF1E7), onTertiaryContainer = Color(0xFF0C3B27),
    surfaceVariant = Color(0xFFECEBEA), surfaceTint = Color(0xFFB23C0F),
    error = Color(0xFFB3261E), onError = Color.White,
    errorContainer = Color(0xFFFCE4E0), onErrorContainer = Color(0xFF5F1410),
    inverseSurface = Color(0xFF32312F), inverseOnSurface = Color(0xFFF5F5F4), inversePrimary = Color(0xFFFF9B73)
)
internal val darkColors = darkColorScheme(
    primary = Color(0xFFFF9B73), onPrimary = Color(0xFF3B1200),
    primaryContainer = Color(0xFF43261B), onPrimaryContainer = Color(0xFFFFDCCD),
    secondary = Color(0xFFABA8A4), onSecondary = Color(0xFF1C1B1A),
    secondaryContainer = Color(0xFF32312F), onSecondaryContainer = Color(0xFFEDECEA),
    background = Color(0xFF131312), onBackground = Color(0xFFEDECEA),
    surface = Color(0xFF131312), onSurface = Color(0xFFEDECEA), onSurfaceVariant = Color(0xFFABA8A4),
    surfaceBright = Color(0xFF3A3937), surfaceContainerLowest = Color(0xFF131312),
    surfaceContainerLow = Color(0xFF1B1B1A), surfaceContainer = Color(0xFF20201F),
    surfaceContainerHigh = Color(0xFF242423), surfaceContainerHighest = Color(0xFF32312F),
    outline = Color(0xFF5B5956), outlineVariant = Color(0xFF302F2D),
    tertiary = Color(0xFF6FCF9F), onTertiary = Color(0xFF00391F),
    tertiaryContainer = Color(0xFF17382A), onTertiaryContainer = Color(0xFFCDEEDD),
    surfaceVariant = Color(0xFF32312F), surfaceTint = Color(0xFFFF9B73),
    error = Color(0xFFFFB4AB), onError = Color(0xFF690005),
    errorContainer = Color(0xFF5C1D18), onErrorContainer = Color(0xFFFFDAD6),
    inverseSurface = Color(0xFFEDECEA), inverseOnSurface = Color(0xFF1C1B1A), inversePrimary = Color(0xFFB23C0F)
)

/** Material's own components take their corners from here, so they match [Corner]. */
private val shapes = Shapes(
    extraSmall = RoundedCornerShape(10.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

// The app is in English. On a phone set to Arabic, Hebrew or Persian, text without letters is
// otherwise laid out right to left, and "04 12 34 56" reads "56 34 12 04".
private fun TextStyle.ltr() = copy(textDirection = TextDirection.ContentOrLtr)

private val type = Typography().run {
    copy(
        displayLarge = displayLarge.ltr(),
        displayMedium = displayMedium.ltr(),
        displaySmall = displaySmall.ltr(),
        headlineLarge = headlineLarge.ltr(),
        headlineMedium = headlineMedium.copy(fontSize = 26.sp, lineHeight = 34.sp,
            fontWeight = FontWeight.SemiBold, letterSpacing = (-.4).sp).ltr(),
        headlineSmall = headlineSmall.copy(fontSize = 22.sp, lineHeight = 28.sp,
            fontWeight = FontWeight.SemiBold, letterSpacing = (-.3).sp).ltr(),
        titleLarge = titleLarge.copy(fontSize = 20.sp, fontWeight = FontWeight.SemiBold,
            letterSpacing = (-.2).sp).ltr(),
        titleMedium = titleMedium.copy(letterSpacing = 0.sp).ltr(),
        titleSmall = titleSmall.copy(letterSpacing = 0.sp).ltr(),
        bodyLarge = bodyLarge.copy(letterSpacing = 0.sp).ltr(),
        bodyMedium = bodyMedium.copy(letterSpacing = 0.sp).ltr(),
        bodySmall = bodySmall.copy(fontSize = 13.sp, lineHeight = 18.sp, letterSpacing = 0.sp).ltr(),
        labelLarge = labelLarge.copy(letterSpacing = 0.sp).ltr(),
        labelMedium = labelMedium.copy(letterSpacing = 0.sp).ltr(),
        labelSmall = labelSmall.copy(letterSpacing = 0.sp).ltr()
    )
}

/** [colors] is this file's own look unless the person picked another theme in Settings (PocketThemes.kt). */
@Composable
fun PocketTheme(night: Boolean, colors: ColorScheme = if (night) darkColors else lightColors,
                content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = colors, typography = type, shapes = shapes, content = content)
}

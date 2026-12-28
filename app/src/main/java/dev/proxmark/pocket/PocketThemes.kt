package dev.proxmark.pocket

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import dev.proxmark.pocket.ui.darkColors
import dev.proxmark.pocket.ui.lightColors

/**
 * The looks people can pick in Settings. [POCKET] is the app's own, from ui/Theme.kt; the others
 * recolor it for lab work and outdoor or night use.
 */
enum class ThemeStyle(
    val label: String,
    val subtitle: String,
    val swatchPrimary: Color,
    val swatchBackground: Color,
    val forcesDark: Boolean = false,
    val forcesLight: Boolean = false
) {
    POCKET(
        label = "Pocket",
        subtitle = "Clean default",
        swatchPrimary = Color(0xFFB23C0F),
        swatchBackground = Color(0xFFFFFFFF)
    ),
    TERRACOTTA(
        label = "Terracotta",
        subtitle = "Warm classic",
        swatchPrimary = Color(0xFFAF3C12),
        swatchBackground = Color(0xFFFFF8F4)
    ),
    SLATE(
        label = "Slate",
        subtitle = "Minimal neutral",
        swatchPrimary = Color(0xFF3A6EA5),
        swatchBackground = Color(0xFFF4F6F9)
    ),
    OLED(
        label = "OLED Black",
        subtitle = "True black stealth",
        swatchPrimary = Color(0xFF38BDF8),
        swatchBackground = Color(0xFF000000),
        forcesDark = true
    ),
    PHOSPHOR(
        label = "Phosphor",
        subtitle = "Classic green",
        swatchPrimary = Color(0xFF22C55E),
        swatchBackground = Color(0xFF0A110C)
    ),
    AMBER(
        label = "Amber Lab",
        subtitle = "Night-vision warm",
        swatchPrimary = Color(0xFFF59E0B),
        swatchBackground = Color(0xFF14110A)
    ),
    DAYLIGHT(
        label = "Daylight",
        subtitle = "High-contrast sun",
        swatchPrimary = Color(0xFF0F172A),
        swatchBackground = Color(0xFFFFFFFF),
        forcesLight = true
    )
}

/** Auxiliary colors (terminal chrome, status dots, hairline borders) matched to the active palette. */
data class PocketExtras(
    val isDark: Boolean,
    val terminalBackground: Color,
    val terminalDivider: Color,
    val terminalText: Color,
    val terminalAccent: Color,
    val statusConnected: Color,
    val cardBorderAlpha: Float,
    /** Small status text: at least 4.5 to 1 on every surface of the same palette. */
    val success: Color,
    val warning: Color
)

val LocalPocketExtras = staticCompositionLocalOf {
    PocketExtras(
        isDark = false,
        terminalBackground = Color(0xFF1A1614),
        terminalDivider = Color(0xFF3E3733),
        terminalText = Color(0xFFF4EEE8),
        terminalAccent = Color(0xFFFFB693),
        statusConnected = Color(0xFF2E9A69),
        cardBorderAlpha = 0.55f,
        success = Color(0xFF1F6326),
        warning = Color(0xFF7E4A00)
    )
}

// 1. Terracotta (Signature)
private val terracottaLight = lightColorScheme(
    primary = Color(0xFFAF3C12), onPrimary = Color.White,
    primaryContainer = Color(0xFFFFE2D1), onPrimaryContainer = Color(0xFF411B0D),
    secondary = Color(0xFF82523D), secondaryContainer = Color(0xFFFFD6BE),
    onSecondaryContainer = Color(0xFF582307), background = Color(0xFFFFF8F4),
    surface = Color(0xFFFFF8F4), onSurface = Color(0xFF271D19), onBackground = Color(0xFF271D19),
    onSurfaceVariant = Color(0xFF6B5B53), surfaceContainerLowest = Color.White,
    surfaceContainer = Color(0xFFF9EDE6), surfaceContainerLow = Color(0xFFFDF1EA),
    surfaceContainerHigh = Color(0xFFF5E6DD), outlineVariant = Color(0xFFE7D7CE)
)
private val terracottaDark = darkColorScheme(
    primary = Color(0xFFFFB693), onPrimary = Color(0xFF541D00),
    primaryContainer = Color(0xFF493025), onPrimaryContainer = Color(0xFFFFE1D3),
    secondary = Color(0xFFE7BDA7), secondaryContainer = Color(0xFF723819),
    onSecondaryContainer = Color(0xFFFFDCC8), background = Color(0xFF161210),
    surface = Color(0xFF161210), onSurface = Color(0xFFFFEDE5), onBackground = Color(0xFFFFEDE5),
    onSurfaceVariant = Color(0xFFD3C2B9), surfaceContainerLowest = Color(0xFF231D1B),
    surfaceContainer = Color(0xFF2B221E), surfaceContainerLow = Color(0xFF1E1815),
    surfaceContainerHigh = Color(0xFF322823), outlineVariant = Color(0xFF4D3E38)
)

// 2. Slate (Clean neutral minimalism)
private val slateLight = lightColorScheme(
    primary = Color(0xFF2563EB), onPrimary = Color.White,
    primaryContainer = Color(0xFFDBEAFE), onPrimaryContainer = Color(0xFF1E3A5F),
    secondary = Color(0xFF475569), secondaryContainer = Color(0xFFE2E8F0),
    onSecondaryContainer = Color(0xFF1E293B), background = Color(0xFFF5F7FA),
    surface = Color(0xFFF5F7FA), onSurface = Color(0xFF0F172A), onBackground = Color(0xFF0F172A),
    onSurfaceVariant = Color(0xFF475569), surfaceContainerLowest = Color.White,
    surfaceContainer = Color(0xFFEAEFF5), surfaceContainerLow = Color(0xFFF0F4F8),
    surfaceContainerHigh = Color(0xFFE2E8F0), outlineVariant = Color(0xFFCBD5E1)
)
private val slateDark = darkColorScheme(
    primary = Color(0xFF93C5FD), onPrimary = Color(0xFF0B2545),
    primaryContainer = Color(0xFF1E2D44), onPrimaryContainer = Color(0xFFDBEAFE),
    secondary = Color(0xFFCBD5E1), secondaryContainer = Color(0xFF283548),
    onSecondaryContainer = Color(0xFFE2E8F0), background = Color(0xFF0F131A),
    surface = Color(0xFF0F131A), onSurface = Color(0xFFF1F5F9), onBackground = Color(0xFFF1F5F9),
    onSurfaceVariant = Color(0xFF94A3B8), surfaceContainerLowest = Color(0xFF171D27),
    surfaceContainer = Color(0xFF1E2633), surfaceContainerLow = Color(0xFF131821),
    surfaceContainerHigh = Color(0xFF252F3F), outlineVariant = Color(0xFF334155)
)

// 3. OLED Black (True #000000 pitch-black stealth for battery + dark rooms)
private val oledBlack = darkColorScheme(
    primary = Color(0xFF38BDF8), onPrimary = Color(0xFF001F2E),
    primaryContainer = Color(0xFF0A2230), onPrimaryContainer = Color(0xFFE0F2FE),
    secondary = Color(0xFF94A3B8), secondaryContainer = Color(0xFF141920),
    onSecondaryContainer = Color(0xFFE2E8F0), background = Color(0xFF000000),
    surface = Color(0xFF000000), onSurface = Color(0xFFF8FAFC), onBackground = Color(0xFFF8FAFC),
    onSurfaceVariant = Color(0xFF9CA3AF), surfaceContainerLowest = Color(0xFF0B0D10),
    surfaceContainer = Color(0xFF111419), surfaceContainerLow = Color(0xFF07090B),
    surfaceContainerHigh = Color(0xFF181C23), outlineVariant = Color(0xFF262D38)
)

// 4. Phosphor (Clean instrument green)
private val phosphorLight = lightColorScheme(
    primary = Color(0xFF15803D), onPrimary = Color.White,
    primaryContainer = Color(0xFFDCFCE7), onPrimaryContainer = Color(0xFF052E16),
    secondary = Color(0xFF3F6212), secondaryContainer = Color(0xFFE7F5E9),
    onSecondaryContainer = Color(0xFF14532D), background = Color(0xFFF4F8F5),
    surface = Color(0xFFF4F8F5), onSurface = Color(0xFF0F1C14), onBackground = Color(0xFF0F1C14),
    onSurfaceVariant = Color(0xFF42594A), surfaceContainerLowest = Color.White,
    surfaceContainer = Color(0xFFE7F0E9), surfaceContainerLow = Color(0xFFEDF4EE),
    surfaceContainerHigh = Color(0xFFDEEBE1), outlineVariant = Color(0xFFC5DAC9)
)
private val phosphorDark = darkColorScheme(
    primary = Color(0xFF4ADE80), onPrimary = Color(0xFF03230F),
    primaryContainer = Color(0xFF102A1A), onPrimaryContainer = Color(0xFFDCFCE7),
    secondary = Color(0xFF86EFAC), secondaryContainer = Color(0xFF163522),
    onSecondaryContainer = Color(0xFFBBF7D0), background = Color(0xFF090F0B),
    surface = Color(0xFF090F0B), onSurface = Color(0xFFEAF7EE), onBackground = Color(0xFFEAF7EE),
    onSurfaceVariant = Color(0xFF8FB09A), surfaceContainerLowest = Color(0xFF101913),
    surfaceContainer = Color(0xFF16221A), surfaceContainerLow = Color(0xFF0D140F),
    surfaceContainerHigh = Color(0xFF1D2C22), outlineVariant = Color(0xFF284131)
)

// 5. Amber Lab (Warm night-vision / scope aesthetic)
private val amberLight = lightColorScheme(
    primary = Color(0xFFB45309), onPrimary = Color.White,
    primaryContainer = Color(0xFFFEF3C7), onPrimaryContainer = Color(0xFF451A03),
    secondary = Color(0xFF78350F), secondaryContainer = Color(0xFFFDE68A),
    onSecondaryContainer = Color(0xFF451A03), background = Color(0xFFFCF9F2),
    surface = Color(0xFFFCF9F2), onSurface = Color(0xFF1F170A), onBackground = Color(0xFF1F170A),
    onSurfaceVariant = Color(0xFF665336), surfaceContainerLowest = Color.White,
    surfaceContainer = Color(0xFFF4ECDC), surfaceContainerLow = Color(0xFFF8F2E6),
    surfaceContainerHigh = Color(0xFFEDE2CE), outlineVariant = Color(0xFFE0D1B4)
)
private val amberDark = darkColorScheme(
    primary = Color(0xFFFBBF24), onPrimary = Color(0xFF2B1600),
    primaryContainer = Color(0xFF33240C), onPrimaryContainer = Color(0xFFFEF3C7),
    secondary = Color(0xFFFCD34D), secondaryContainer = Color(0xFF3F2B0D),
    onSecondaryContainer = Color(0xFFFDE68A), background = Color(0xFF110E09),
    surface = Color(0xFF110E09), onSurface = Color(0xFFFAF3E3), onBackground = Color(0xFFFAF3E3),
    onSurfaceVariant = Color(0xFFC4B395), surfaceContainerLowest = Color(0xFF1B160E),
    surfaceContainer = Color(0xFF231D13), surfaceContainerLow = Color(0xFF16120B),
    surfaceContainerHigh = Color(0xFF2C2418), outlineVariant = Color(0xFF453823)
)

// 6. Daylight (Crisp high-contrast outdoor legibility)
private val daylightHighContrast = lightColorScheme(
    primary = Color(0xFF0F172A), onPrimary = Color.White,
    primaryContainer = Color(0xFFE2E8F0), onPrimaryContainer = Color(0xFF020617),
    secondary = Color(0xFF0369A1), secondaryContainer = Color(0xFFE0F2FE),
    onSecondaryContainer = Color(0xFF082F49), background = Color(0xFFFFFFFF),
    surface = Color(0xFFFFFFFF), onSurface = Color(0xFF000000), onBackground = Color(0xFF000000),
    onSurfaceVariant = Color(0xFF334155), surfaceContainerLowest = Color(0xFFF8FAFC),
    surfaceContainer = Color(0xFFF1F5F9), surfaceContainerLow = Color(0xFFF8FAFC),
    surfaceContainerHigh = Color(0xFFE2E8F0), outlineVariant = Color(0xFF94A3B8)
)

internal fun resolveEffectiveDark(theme: Theme, style: ThemeStyle, systemDark: Boolean): Boolean = when {
    style.forcesDark -> true
    style.forcesLight -> false
    theme == Theme.Dark -> true
    theme == Theme.Light -> false
    else -> systemDark
}

internal fun colorSchemeFor(style: ThemeStyle, dark: Boolean): ColorScheme = when (style) {
    ThemeStyle.POCKET -> if (dark) darkColors else lightColors
    ThemeStyle.TERRACOTTA -> if (dark) terracottaDark else terracottaLight
    ThemeStyle.SLATE -> if (dark) slateDark else slateLight
    ThemeStyle.OLED -> oledBlack
    ThemeStyle.PHOSPHOR -> if (dark) phosphorDark else phosphorLight
    ThemeStyle.AMBER -> if (dark) amberDark else amberLight
    ThemeStyle.DAYLIGHT -> daylightHighContrast
}

internal fun extrasFor(style: ThemeStyle, dark: Boolean): PocketExtras = when (style) {
    ThemeStyle.POCKET -> PocketExtras(
        isDark = dark,
        terminalBackground = darkColors.surfaceContainerLow,
        terminalDivider = darkColors.outlineVariant,
        terminalText = darkColors.onSurface,
        terminalAccent = darkColors.primary,
        statusConnected = if (dark) darkColors.tertiary else lightColors.tertiary,
        cardBorderAlpha = 1f,
        success = if (dark) Color(0xFF8FD694) else Color(0xFF1F6326),
        warning = if (dark) Color(0xFFFFC46B) else Color(0xFF7E4A00)
    )
    ThemeStyle.TERRACOTTA -> PocketExtras(
        isDark = dark,
        terminalBackground = Color(0xFF1A1614),
        terminalDivider = Color(0xFF3E3733),
        terminalText = Color(0xFFF4EEE8),
        terminalAccent = Color(0xFFFFB693),
        statusConnected = Color(0xFF369568),
        cardBorderAlpha = if (dark) 0.50f else 0.65f,
        success = if (dark) Color(0xFF8FD694) else Color(0xFF1F6326),
        warning = if (dark) Color(0xFFFFC46B) else Color(0xFF7E4A00)
    )
    ThemeStyle.SLATE -> PocketExtras(
        isDark = dark,
        terminalBackground = Color(0xFF0D1117),
        terminalDivider = Color(0xFF283241),
        terminalText = Color(0xFFE6EDF3),
        terminalAccent = Color(0xFF93C5FD),
        statusConnected = Color(0xFF22C55E),
        cardBorderAlpha = if (dark) 0.60f else 0.70f,
        success = if (dark) Color(0xFF86E0A6) else Color(0xFF17603A),
        warning = if (dark) Color(0xFFFCC561) else Color(0xFF7C4A03)
    )
    ThemeStyle.OLED -> PocketExtras(
        isDark = true,
        terminalBackground = Color(0xFF000000),
        terminalDivider = Color(0xFF222933),
        terminalText = Color(0xFFF1F5F9),
        terminalAccent = Color(0xFF38BDF8),
        statusConnected = Color(0xFF34D399),
        cardBorderAlpha = 0.85f,
        success = Color(0xFF4ADE80),
        warning = Color(0xFFFBBF24)
    )
    ThemeStyle.PHOSPHOR -> PocketExtras(
        isDark = dark,
        terminalBackground = Color(0xFF070D09),
        terminalDivider = Color(0xFF1D3525),
        terminalText = Color(0xFFDDF6E4),
        terminalAccent = Color(0xFF4ADE80),
        statusConnected = Color(0xFF22C55E),
        cardBorderAlpha = if (dark) 0.70f else 0.75f,
        success = if (dark) Color(0xFF6EE7A0) else Color(0xFF166534),
        warning = if (dark) Color(0xFFFACC6B) else Color(0xFF7A4B00)
    )
    ThemeStyle.AMBER -> PocketExtras(
        isDark = dark,
        terminalBackground = Color(0xFF120E08),
        terminalDivider = Color(0xFF3B2E1A),
        terminalText = Color(0xFFFAF0D7),
        terminalAccent = Color(0xFFFBBF24),
        statusConnected = Color(0xFF4ADE80),
        cardBorderAlpha = if (dark) 0.65f else 0.75f,
        success = if (dark) Color(0xFF8EDB8A) else Color(0xFF2E6417),
        warning = if (dark) Color(0xFFFFB547) else Color(0xFF844200)
    )
    ThemeStyle.DAYLIGHT -> PocketExtras(
        isDark = false,
        terminalBackground = Color(0xFF0A0F1A),
        terminalDivider = Color(0xFF334155),
        terminalText = Color(0xFFFFFFFF),
        terminalAccent = Color(0xFF7DD3FC),
        statusConnected = Color(0xFF15803D),
        cardBorderAlpha = 0.95f,
        success = Color(0xFF14532D),
        warning = Color(0xFF713F00)
    )
}

/** The picked look, applied through the framework's [dev.proxmark.pocket.ui.PocketTheme]. */
@Composable
fun PocketTheme(
    night: Boolean,
    style: ThemeStyle = ThemeStyle.POCKET,
    content: @Composable () -> Unit
) {
    val effectiveDark = when {
        style.forcesDark -> true
        style.forcesLight -> false
        else -> night
    }
    val extras = extrasFor(style, effectiveDark)
    var scheme = colorSchemeFor(style, effectiveDark)
    // The other palettes leave roles unset, and use tertiary for "connected" like the app's own.
    if (style != ThemeStyle.POCKET) {
        scheme = scheme.completed(effectiveDark).copy(tertiary = extras.statusConnected)
    }
    CompositionLocalProvider(LocalPocketExtras provides extras) {
        dev.proxmark.pocket.ui.PocketTheme(effectiveDark, scheme, content)
    }
}

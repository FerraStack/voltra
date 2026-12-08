package dev.voltra.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import dev.voltra.ThemeMode

/*
 * Ember Glow (branding/icon/README.md). The dark scheme takes its colours straight from the launcher tile and the
 * widget card: the tile's dark end is the screen, the card olive is the panels, lime is the accent, the light end of
 * the mark's gradient is text on accent containers and the widget's detail olive is the quiet text. Error, warning,
 * tertiary and the temperature, current and voltage series carry meaning of their own and keep their hues.
 */
val VoltraDarkColorScheme = darkColorScheme(
    primary = Color(0xFFB8F03C),
    onPrimary = Color(0xFF0C1304),
    primaryContainer = Color(0xFF3B5014),
    onPrimaryContainer = Color(0xFFF6FFA8),
    secondary = Color(0xFFCBD98C),
    onSecondary = Color(0xFF1F2D0B),
    secondaryContainer = Color(0xFF3B5014),
    onSecondaryContainer = Color(0xFFF6FFA8),
    tertiary = Color(0xFF8FD9EC),
    onTertiary = Color(0xFF003542),
    tertiaryContainer = Color(0xFF1A424E),
    onTertiaryContainer = Color(0xFFC2EFFF),
    background = Color(0xFF0C1304),
    onBackground = Color(0xFFF2F6E1),
    surface = Color(0xFF0C1304),
    onSurface = Color(0xFFF2F6E1),
    surfaceVariant = Color(0xFF1F2D0B),
    onSurfaceVariant = Color(0xFFABB671),
    surfaceContainerLowest = Color(0xFF070B02),
    surfaceContainerLow = Color(0xFF162108),
    surfaceContainer = Color(0xFF1F2D0B),
    surfaceContainerHigh = Color(0xFF27370F),
    surfaceContainerHighest = Color(0xFF304214),
    // At least 3:1 on every surface that carries a border or a switch thumb (3.15:1 on surfaceContainerHighest).
    outline = Color(0xFF7E9149),
    outlineVariant = Color(0xFF3B5014),
    inverseSurface = Color(0xFFE7ECD0),
    inverseOnSurface = Color(0xFF1F2D0B),
    inversePrimary = Color(0xFF4C6B00),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
)

// The same family on a pale olive ground: the card olive is the text, a darkened lime the accent (the brand lime
// itself is too light for text there, so it fills the selected navigation indicator instead).
val VoltraLightColorScheme = lightColorScheme(
    primary = Color(0xFF4C6B00),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFB8F03C),
    onPrimaryContainer = Color(0xFF1F2D0B),
    secondary = Color(0xFF56622A),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFDAE8A2),
    onSecondaryContainer = Color(0xFF1F2D0B),
    tertiary = Color(0xFF1B6678),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFBFEBF9),
    onTertiaryContainer = Color(0xFF001F27),
    background = Color(0xFFF7F9EA),
    onBackground = Color(0xFF1F2D0B),
    surface = Color(0xFFF7F9EA),
    onSurface = Color(0xFF1F2D0B),
    surfaceVariant = Color(0xFFE9EFD2),
    onSurfaceVariant = Color(0xFF505A2C),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF0F4DD),
    surfaceContainer = Color(0xFFE9EFD2),
    surfaceContainerHigh = Color(0xFFE2E9C6),
    surfaceContainerHighest = Color(0xFFDBE3BA),
    outline = Color(0xFF6C7843),
    outlineVariant = Color(0xFFC5CD9F),
    inverseSurface = Color(0xFF2C3B14),
    inverseOnSurface = Color(0xFFF2F6E1),
    inversePrimary = Color(0xFFB8F03C),
    error = Color(0xFFBA1A1A),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
)

@Immutable
data class VoltraExtendedColors(
    val warning: Color,
    val chartLevel: Color,
    val chartTemperature: Color,
    val chartCurrent: Color,
    val chartVoltage: Color,
    val gaugeTrack: Color,
    val badgeContainer: Color,
    val badgeContent: Color,
)

internal val DarkExtendedColors = VoltraExtendedColors(
    warning = Color(0xFFFFC182),
    chartLevel = Color(0xFFB8F03C),
    chartTemperature = Color(0xFFFFB47D),
    chartCurrent = Color(0xFF8FD9EC),
    chartVoltage = Color(0xFFC4BAF8),
    gaugeTrack = Color(0xFF3B5014),
    badgeContainer = Color(0xFF3B5014),
    badgeContent = Color(0xFFF6FFA8),
)

internal val LightExtendedColors = VoltraExtendedColors(
    warning = Color(0xFF9A5200),
    chartLevel = Color(0xFF4C6B00),
    chartTemperature = Color(0xFFC85D16),
    chartCurrent = Color(0xFF1B6678),
    chartVoltage = Color(0xFF5D4EA8),
    gaugeTrack = Color(0xFFD0D9A8),
    badgeContainer = Color(0xFFDDF590),
    badgeContent = Color(0xFF1F2D0B),
)

val LocalVoltraColors = staticCompositionLocalOf { DarkExtendedColors }

@Composable
fun shouldUseDarkTheme(mode: ThemeMode): Boolean = when (mode) {
    ThemeMode.SYSTEM -> isSystemInDarkTheme()
    ThemeMode.DARK -> true
    ThemeMode.LIGHT -> false
}

@Composable
fun VoltraTheme(
    darkTheme: Boolean,
    content: @Composable () -> Unit,
) {
    val colorScheme = if (darkTheme) VoltraDarkColorScheme else VoltraLightColorScheme
    val extendedColors = if (darkTheme) DarkExtendedColors else LightExtendedColors
    CompositionLocalProvider(LocalVoltraColors provides extendedColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            content = content,
        )
    }
}

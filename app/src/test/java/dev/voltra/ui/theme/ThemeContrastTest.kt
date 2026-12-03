package dev.voltra.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

/**
 * WCAG contrast floors for the colour pairs the screens actually draw: 4.5:1 for text and
 * 3:1 for borders and other meaningful graphics. The dark outline used to be 2.1:1 on panels,
 * which made unselected chips and outlined buttons nearly invisible.
 */
class ThemeContrastTest {
    private fun channel(value: Int): Double {
        val c = value / 255.0
        return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    }

    private fun luminance(color: Color): Double {
        val argb = color.toArgb()
        return 0.2126 * channel((argb shr 16) and 0xFF) +
            0.7152 * channel((argb shr 8) and 0xFF) +
            0.0722 * channel(argb and 0xFF)
    }

    private fun contrast(a: Color, b: Color): Double {
        val (hi, lo) = listOf(luminance(a), luminance(b)).sortedDescending()
        return (hi + 0.05) / (lo + 0.05)
    }

    private fun check(name: String, scheme: ColorScheme) {
        val text = listOf(
            "onBackground/background" to (scheme.onBackground to scheme.background),
            "chart value on readout" to (scheme.onSurface to scheme.surfaceContainerHigh),
            "chart timestamp on readout" to (scheme.onSurfaceVariant to scheme.surfaceContainerHigh),
            "onSurface/surfaceContainer" to (scheme.onSurface to scheme.surfaceContainer),
            "onSurfaceVariant/surfaceContainer" to (scheme.onSurfaceVariant to scheme.surfaceContainer),
            "onSurfaceVariant/background" to (scheme.onSurfaceVariant to scheme.background),
            "primary/surfaceContainer" to (scheme.primary to scheme.surfaceContainer),
            "primary/background" to (scheme.primary to scheme.background),
            "onPrimaryContainer/primaryContainer" to (scheme.onPrimaryContainer to scheme.primaryContainer),
            "error/surfaceContainer" to (scheme.error to scheme.surfaceContainer),
            "onErrorContainer/errorContainer" to (scheme.onErrorContainer to scheme.errorContainer),
        )
        for ((pair, colors) in text) {
            val ratio = contrast(colors.first, colors.second)
            assertTrue("$name $pair is ${"%.2f".format(ratio)}:1, below 4.5:1", ratio >= 4.5)
        }
        val graphics = listOf(
            "outline/surfaceContainer" to (scheme.outline to scheme.surfaceContainer),
            "outline/background" to (scheme.outline to scheme.background),
        )
        for ((pair, colors) in graphics) {
            val ratio = contrast(colors.first, colors.second)
            assertTrue("$name $pair is ${"%.2f".format(ratio)}:1, below 3:1", ratio >= 3.0)
        }
    }

    @Test
    fun darkSchemeMeetsContrastFloors() = check("dark", VoltraDarkColorScheme)

    @Test
    fun lightSchemeMeetsContrastFloors() = check("light", VoltraLightColorScheme)
}

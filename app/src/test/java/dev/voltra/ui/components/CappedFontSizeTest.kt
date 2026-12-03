package dev.voltra.ui.components

import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CappedFontSizeTest {
    @Test
    fun renderedNumbersNeverShrinkAsFontScaleIncreases() {
        for ((base, cap) in listOf(48f to 1.2f, 58f to 1.3f)) {
            var previous = 0f
            for (scale in listOf(0.85f, 1f, 1.15f, 1.3f, 1.5f, 1.8f, 2f)) {
                with(Density(density = 2f, fontScale = scale)) {
                    val rendered = cappedFontSize(base.sp, cap).toDp().value
                    assertTrue("$base sp shrank from $previous to $rendered dp at $scale", rendered >= previous - 0.01f)
                    assertEquals(minOf(base.sp.toDp().value, base * cap), rendered, 0.01f)
                    if (scale == 1f) assertEquals(base, rendered, 0.01f)
                    previous = rendered
                }
            }
        }
    }
}

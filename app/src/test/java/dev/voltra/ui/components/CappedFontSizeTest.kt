package dev.voltra.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CappedFontSizeTest {
    @Test
    fun followsFontScaleUpToTheCap() {
        assertEquals(48f, cappedFontSizeSp(48f, 1.0f, 1.3f), 0.001f)
        assertEquals(48f, cappedFontSizeSp(48f, 0.85f, 1.3f), 0.001f)
        assertEquals(48f, cappedFontSizeSp(48f, 1.3f, 1.3f), 0.001f)
    }

    @Test
    fun stopsGrowingPastTheCap() {
        // At 2.0x the system multiplies sp by 2, so the requested sp must shrink to keep 48 * 1.3 dp.
        assertEquals(48f * 1.3f, cappedFontSizeSp(48f, 2.0f, 1.3f) * 2.0f, 0.001f)
        assertTrue(cappedFontSizeSp(48f, 2.0f, 1.3f) < 48f)
    }

    @Test
    fun ignoresAnInvalidFontScale() {
        assertEquals(48f, cappedFontSizeSp(48f, 0f, 1.3f), 0.001f)
    }
}

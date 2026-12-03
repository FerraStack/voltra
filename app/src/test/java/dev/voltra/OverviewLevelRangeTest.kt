package dev.voltra

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.voltra.ui.Formatters
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "en")
class OverviewLevelRangeTest {
    @Test
    fun missingEndpointsAreNotFormattedAsMeasuredPercentages() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals("84% → 0%", Formatters.levelRange(context, 84, 0))
        assertEquals("84% → —", Formatters.levelRange(context, 84, -1))
        assertEquals("— → 100%", Formatters.levelRange(context, -1, 100))
        assertEquals("— → —", Formatters.levelRange(context, -1, -1))
    }
}

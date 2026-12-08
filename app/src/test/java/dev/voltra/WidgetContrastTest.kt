package dev.voltra

import android.app.Application
import android.content.res.Configuration
import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Every text of the widget reaches 4.5:1 on its card, in the live widget and the picker preview, in both
 * system themes. The colours are read from the inflated views, so a style or drawable that stops using
 * them is caught too. API 34 uses the `drawable-v31` card, API 30 the other one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34])
class WidgetContrastTest {
    @Test
    fun widgetTextMeetsTheContrastFloorOnItsCard() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        for (night in listOf(Configuration.UI_MODE_NIGHT_NO, Configuration.UI_MODE_NIGHT_YES)) {
            val config = Configuration(app.resources.configuration).apply {
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or night
            }
            val themed = app.createConfigurationContext(config)
            for (layout in listOf(R.layout.battery_widget, R.layout.battery_widget_preview)) {
                val root = LayoutInflater.from(themed).inflate(layout, FrameLayout(themed), false) as ViewGroup
                val card = requireNotNull((root.background as GradientDrawable).color).defaultColor
                assertEquals("The card must be opaque", 0xFF, card ushr 24)
                assertEquals("Wordmark, level and detail", 3, root.childCount)
                for (index in 0 until root.childCount) {
                    val text = root.getChildAt(index) as TextView
                    val ratio = ColorUtils.calculateContrast(text.currentTextColor, card)
                    assertTrue("night=$night \"${text.text}\" is $ratio:1, below 4.5:1", ratio >= 4.5)
                }
            }
        }
    }
}

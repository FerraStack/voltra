package dev.voltra

import android.app.Application
import android.content.Context
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class WidgetViewsTest {
    private lateinit var context: Application
    private val originalLocale: Locale = Locale.getDefault()

    @Before
    fun setUp() {
        Locale.setDefault(Locale.US)
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("battery", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        Locale.setDefault(originalLocale)
    }

    private fun reading(level: Int = 84, plugged: Boolean = false, temperature: Float? = 31.4f) = Reading(
        level = level,
        charging = false,
        full = false,
        plugged = plugged,
        screenOn = true,
        temperature = temperature,
        voltage = 4000,
        current = null,
        averageCurrent = null,
        energyNwh = null,
        counter = null,
        status = BatteryHealthStatus.GOOD,
        source = if (plugged) PowerSource.AC else PowerSource.BATTERY,
        chargeMinutes = null,
        cycles = null,
        time = 1_700_000_000_000L,
    )

    private fun inflate(reading: Reading, health: Int?): View =
        BatteryWidget.buildViews(context, reading) { health }.apply(context, FrameLayout(context))

    @Test
    fun levelHasAnAccessibleNameAndShrinksInsteadOfClipping() {
        val root = inflate(reading(), health = 94)
        val level = root.findViewById<TextView>(R.id.widget_level)

        assertEquals("84%", level.text.toString())
        assertEquals("Battery level 84%", level.contentDescription.toString())
        // A 110 dp tall cell leaves little room under the wordmark and detail line, so the level
        // text must be allowed to shrink rather than be cut by the card.
        assertEquals(TextView.AUTO_SIZE_TEXT_TYPE_UNIFORM, level.autoSizeTextType)
        assertTrue(level.autoSizeMinTextSize < level.autoSizeMaxTextSize)
    }

    @Test
    fun detailMarksHealthAsAnEstimateAndOmitsMissingValues() {
        val withHealth = inflate(reading(), health = 94).findViewById<TextView>(R.id.widget_detail)
        assertTrue(withHealth.text.toString(), withHealth.text.toString().contains("Health ~94%"))
        assertTrue(withHealth.text.toString().contains("Temp 31.4 °C"))

        val minimal = inflate(reading(temperature = null), health = null).findViewById<TextView>(R.id.widget_detail)
        assertFalse(minimal.text.toString().contains("Health"))
        assertFalse(minimal.text.toString().contains("Temp"))
    }

    @Test
    fun unknownLevelIsShownAsDashNotAsANumber() {
        val level = inflate(reading(level = -1), health = null).findViewById<TextView>(R.id.widget_level)
        assertEquals("—", level.text.toString())
        assertEquals("Battery level —", level.contentDescription.toString())
    }
}

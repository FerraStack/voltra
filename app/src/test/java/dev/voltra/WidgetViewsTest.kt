package dev.voltra

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.view.LayoutInflater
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
import org.robolectric.annotation.GraphicsMode
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34], qualifiers = "mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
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
        BatteryWidget.buildViews(context, reading, heightDp = 110) { health }.apply(context, FrameLayout(context))

    @Test
    fun levelHasAnAccessibleName() {
        val level = inflate(reading(), health = 94).findViewById<TextView>(R.id.widget_level)
        assertEquals("84%", level.text.toString())
        assertEquals("Battery level 84%", level.contentDescription.toString())
    }

    @Test
    fun levelAndVisibleDetailFitLiveAndPickerAtAllWidgetSizes() {
        for (language in listOf("en", "ru")) {
            for (night in listOf(Configuration.UI_MODE_NIGHT_NO, Configuration.UI_MODE_NIGHT_YES)) {
                for (scale in listOf(1f, 1.5f, 2f)) {
                    val config = Configuration(context.resources.configuration).apply {
                        setLocale(Locale.forLanguageTag(language))
                        uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or night
                        fontScale = scale
                    }
                    val localized = context.createConfigurationContext(config)
                    for ((width, height) in listOf(110 to 72, 145 to 91, 180 to 110)) {
                        val host = FrameLayout(localized)
                        val live = BatteryWidget.buildViews(localized, reading(level = 100), height) { 94 }
                            .apply(localized, host)
                        val picker = LayoutInflater.from(localized)
                            .inflate(R.layout.battery_widget_preview, host, false)
                        // The built-in example uses 84%; measure the wider real-world worst case too.
                        picker.findViewById<TextView>(R.id.widget_level).text = "100%"
                        for ((surface, root) in listOf("live" to live, "picker" to picker)) {
                            val message = "$surface $language night=$night font=$scale ${width}x$height"
                            root.measure(exact(width), exact(height))
                            root.layout(0, 0, width, height)
                            val level = root.findViewById<TextView>(R.id.widget_level)
                            assertEquals(message, "100%", level.text.toString())
                            assertEquals(message, 1, level.lineCount)
                            assertEquals(message, level.length(), level.layout.getLineEnd(0))
                            assertEquals(message, 0, level.layout.getEllipsisCount(0))
                            assertTextInside(root, level, message)
                            val detail = root.findViewById<TextView>(R.id.widget_detail)
                            if (surface == "live") {
                                val expectedLines = if (height == 72) 1 else if (height == 91) 2 else 3
                                assertEquals(message, expectedLines, detail.maxLines)
                                assertTextInside(root, detail, message)
                            } else {
                                assertPickerDetail(localized, root, detail, height, message)
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * The picker's detail fills the height left under the level. At the default 180 by 110 dp it
     * must show the whole localized line, health estimate included; at smaller sizes it may drop
     * trailing lines but never leaves its box or the card.
     */
    private fun assertPickerDetail(context: Context, root: View, detail: TextView, height: Int, message: String) {
        assertTrue(message, detail.top >= root.paddingTop && detail.bottom <= root.height - root.paddingBottom)
        val layout = detail.layout
        val room = detail.height - detail.totalPaddingTop - detail.totalPaddingBottom
        val visibleLines = (0 until layout.lineCount).count { layout.getLineBottom(it) <= room }
        assertTrue(message, visibleLines >= 1)
        val x = detail.left + detail.totalPaddingLeft
        for (line in 0 until visibleLines) {
            assertTrue(message, x + layout.getLineLeft(line) >= root.paddingLeft)
            assertTrue(message, x + layout.getLineRight(line) <= root.width - root.paddingRight)
        }
        if (height == 110) {
            assertEquals(message, context.getString(R.string.widget_preview_detail), detail.text.toString())
            assertEquals(message, layout.lineCount, visibleLines)
            assertEquals(message, 0, (0 until layout.lineCount).sumOf { layout.getEllipsisCount(it) })
            assertTrue(message, detail.text.toString().contains(context.getString(R.string.widget_health_label, 94)))
        }
    }

    private fun exact(size: Int) = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)

    private fun assertTextInside(root: View, view: TextView, message: String) {
        val layout = view.layout
        assertTrue(message, layout.lineCount > 0)
        val lastLine = layout.lineCount - 1
        val y = view.top + view.totalPaddingTop
        val bottom = y + layout.getLineBottom(lastLine)
        assertTrue(message, y >= root.paddingTop && bottom <= root.height - root.paddingBottom)
        assertTrue(message, bottom <= view.bottom)
        for (line in 0..lastLine) {
            val x = view.left + view.totalPaddingLeft
            assertTrue(message, x + layout.getLineLeft(line) >= root.paddingLeft)
            assertTrue(message, x + layout.getLineRight(line) <= root.width - root.paddingRight)
        }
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

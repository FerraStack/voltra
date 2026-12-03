package dev.voltra

import android.app.Application
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.res.Configuration
import android.os.Bundle
import android.os.Parcel
import android.util.SizeF
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.RemoteViews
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
                    for ((width, height) in listOf(110 to 72, 128 to 82, 145 to 91, 162 to 101, 180 to 110)) {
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
                                val expectedLines = if (height < 90) 1 else if (height < 110) 2 else 3
                                assertEquals(message, expectedLines, detail.maxLines)
                                assertTextInside(root, detail, message)
                            } else {
                                assertPickerDetail(localized, root, detail, width, message)
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * The picker shows one line, so no line can be sliced by the card edge at any size, and the whole
     * localized health estimate is visible at every size from 110 by 72 dp up, in both languages and
     * themes. Only the time after the estimate may end in an ellipsis, and the text never shrinks
     * below 9 dp (the picker is inflated on API 26 and later, where autosizing exists).
     */
    private fun assertPickerDetail(context: Context, root: View, detail: TextView, width: Int, message: String) {
        val layout = detail.layout
        assertEquals(message, 1, layout.lineCount)
        assertTextInside(root, detail, message)
        val estimate = context.getString(R.string.widget_health_label, 94)
        assertTrue(message, detail.text.toString().startsWith(estimate))
        val shown = if (layout.getEllipsisCount(0) == 0) detail.text.length else layout.getEllipsisStart(0)
        assertTrue("$message (${width}dp wide) shows $shown of ${estimate.length} estimate characters", shown >= estimate.length)
        assertTrue("$message text size ${detail.textSize} px", detail.textSize >= 9f)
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

    private fun options(minHeight: Int, sizes: List<SizeF>? = null) = Bundle().apply {
        putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, minHeight)
        if (sizes != null) putParcelableArrayList(AppWidgetManager.OPTION_APPWIDGET_SIZES, ArrayList(sizes))
    }

    private fun detailOf(views: RemoteViews): String =
        views.apply(context, FrameLayout(context)).findViewById<TextView>(R.id.widget_detail).text.toString()

    @Test
    @Config(sdk = [34])
    fun largerHostConfigurationKeepsDetailWhenACompactOneExists() {
        // One instance with a 180x110 and a 260x80 configuration, the lower bound being 80.
        val options = options(80, listOf(SizeF(180f, 110f), SizeF(260f, 80f)))
        val sized = requireNotNull(BatteryWidget.viewsBySize(context, reading(), options) { 94 })
        assertEquals(setOf(SizeF(180f, 110f), SizeF(260f, 80f)), sized.keys)
        val large = detailOf(requireNotNull(sized[SizeF(180f, 110f)]))
        assertTrue(large, large.contains("Temp 31.4 °C") && large.contains("Health ~94%"))
        val compact = detailOf(requireNotNull(sized[SizeF(260f, 80f)]))
        assertFalse(compact, compact.contains("Temp") || compact.contains("Health"))
        // viewsFor must submit those views as one responsive RemoteViews. The minimum-height fallback
        // is a single layout built for 80 dp, which parcels to far less than two full layouts. Which view
        // a host selects at which size is checked on a hosted emulator (UiAuditScreenshotTest).
        val responsive = parcelSize(BatteryWidget.viewsFor(context, reading(), options) { 94 })
        val fallback = parcelSize(BatteryWidget.viewsFor(context, reading(), options(80)) { 94 })
        assertTrue("responsive $responsive bytes, fallback $fallback bytes", responsive > fallback)
    }

    private fun parcelSize(views: RemoteViews): Int {
        val parcel = Parcel.obtain()
        try {
            views.writeToParcel(parcel, 0)
            return parcel.dataSize()
        } finally {
            parcel.recycle()
        }
    }

    @Test
    fun hostThatReportsNoSizesFallsBackToTheGuaranteedMinimumHeight() {
        val compact = detailOf(BatteryWidget.viewsFor(context, reading(), options(80)) { 94 })
        assertFalse(compact, compact.contains("Temp") || compact.contains("Health"))
        val tall = detailOf(BatteryWidget.viewsFor(context, reading(), options(110)) { 94 })
        assertTrue(tall, tall.contains("Temp 31.4 °C") && tall.contains("Health ~94%"))
        assertEquals(null, BatteryWidget.viewsBySize(context, reading(), options(110)) { 94 })
    }

    @Test
    fun unknownLevelIsShownAsDashNotAsANumber() {
        val level = inflate(reading(level = -1), health = null).findViewById<TextView>(R.id.widget_level)
        assertEquals("—", level.text.toString())
        assertEquals("Battery level —", level.contentDescription.toString())
    }
}

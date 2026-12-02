package dev.voltra

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import androidx.compose.runtime.MutableState
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import dev.voltra.ui.NavDestination
import dev.voltra.ui.VoltraUiState
import dev.voltra.ui.VoltraViewModel
import dev.voltra.ui.components.ChartMetric
import java.io.File
import java.util.TimeZone
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in evidence on a disposable CI emulator. Never seeds a real history database. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 34)
class UiAuditScreenshotTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val automation get() = runner.uiAutomation
    private lateinit var activity: MainActivity
    private lateinit var states: MutableStateFlow<VoltraUiState>
    private lateinit var frames: File

    @Test
    fun renderChangedScreens() {
        val args = InstrumentationRegistry.getArguments()
        val profile = args.getString("auditProfile")
        assumeNotNull(profile)
        require(profile!!.matches(Regex("[a-z0-9-]+")))
        val target = runner.targetContext
        val previousZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        frames = File(target.filesDir, "ui-audit/$profile").apply { mkdirs() }
        activity = runner.startActivitySync(
            Intent(target, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as MainActivity
        try {
            installFixture(args.getString("auditTheme") == "dark")
            val config = activity.resources.configuration
            assertEquals(args.getString("auditLocale"), config.locales[0].language)
            assertEquals(args.getString("auditFont")!!.toFloat(), config.fontScale, 0.01f)
            assertEquals(args.getString("auditWidth") == "800", config.screenWidthDp > config.screenHeightDp)

            val original = requireNotNull(states.value.snapshot)
            onMain { states.value = states.value.copy(snapshot = null, loadFailed = true) }
            captureAfter("00-overview-load-failed", activity.getString(R.string.load_failed_message))
            onMain { states.value = states.value.copy(snapshot = original, loadFailed = false) }
            captureAfter(
                "01-overview-gauge",
                activity.getString(R.string.cd_charge_gauge, "100%", activity.getString(R.string.state_on_battery)),
                scroll = true,
            )
            captureAfter("02-overview-condition", activity.getString(R.string.health_over_voltage), scroll = true)
            onMain { states.value = states.value.copy(snapshot = original.copy(reading = original.reading.copy(level = -1))) }
            captureAfter("03-overview-session-unknown", "84% → —", scroll = true)

            select(NavDestination.HISTORY)
            val chart = show(activity.getString(R.string.chart_label_temp), scroll = true, asDescription = true)
            val plot = bounds(chart)
            tap(plot.left + plot.width() / 8, plot.centerY())
            val oldest = requireNotNull(original.observations.first().temperature)
            val readout = ChartMetric.TEMPERATURE.formatValue(
                activity, TemperatureUnit.FAHRENHEIT.convertFromCelsius(oldest), TemperatureUnit.FAHRENHEIT,
            )
            captureAfter("04-history-temperature-selected", readout, scroll = true, seekUp = true)
            onMain {
                // Refresh with two newer points left in the moving window.
                states.value = states.value.copy(snapshot = original.copy(reading = original.reading.copy(time = NOW + 6_000L)))
            }
            captureAfter("05-history-selection-expired", activity.getString(R.string.chart_scrub_hint), scroll = true)
            assertTrue("Expired temperature is still visible", findNow(readout) == null)

            select(NavDestination.HEALTH)
            captureAfter("06-health-estimate", "108%")
            captureAfter("07-health-estimate-warning", activity.getString(R.string.health_over_100_warning), scroll = true)

            select(NavDestination.SETTINGS)
            checkSlider("08-settings-charge", R.string.settings_charge_alert_threshold, "85%", 90f, "90%")
            captureAfter("09-settings-reset-copy", activity.getString(R.string.settings_temp_alert_desc), scroll = true)
            checkSlider(
                "10-settings-temperature", R.string.settings_temp_alert_threshold,
                TemperatureUnit.FAHRENHEIT.formatIntThreshold(activity, 40), 41f,
                TemperatureUnit.FAHRENHEIT.formatIntThreshold(activity, 41),
            )
            checkSlider("11-settings-low", R.string.settings_low_alert_threshold, "15%", 20f, "20%")
            if (args.getString("auditWidth") == "360") {
                drawWidgetFrames(original.reading, args.getString("auditTheme") == "dark")
            }
        } finally {
            onMain { activity.finish() }
            TimeZone.setDefault(previousZone)
        }
    }

    private fun installFixture(dark: Boolean) {
        onMain {
            val model = ViewModelProvider(activity)[VoltraViewModel::class.java]
            // Keep the actual activity, app theme, insets, navigation and controls. Replace only
            // their data in this debug test, after preventing the activity's scheduled refreshes.
            @Suppress("UNCHECKED_CAST")
            val active = MainActivity::class.java.getDeclaredField("active").apply { isAccessible = true }
                .get(activity) as MutableState<Boolean>
            active.value = false
            @Suppress("UNCHECKED_CAST")
            states = VoltraViewModel::class.java.getDeclaredField("_uiState").apply { isAccessible = true }
                .get(model) as MutableStateFlow<VoltraUiState>
        }
        idle()
        val deadline = SystemClock.uptimeMillis() + 5_000L
        while (states.value.isRefreshing && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(50L)
        check(!states.value.isRefreshing) { "Initial refresh did not finish" }
        onMain {
            states.value = VoltraUiState(
                snapshot = fixture(),
                chartMetric = ChartMetric.TEMPERATURE,
                designCapacity = 3_600,
                designInput = "3600",
                chargeAlertEnabled = true,
                chargeAlertThreshold = 85,
                tempAlertEnabled = true,
                tempAlertThreshold = 40,
                lowAlertEnabled = true,
                lowAlertThreshold = 15,
                themeMode = if (dark) ThemeMode.DARK else ThemeMode.LIGHT,
                temperatureUnit = TemperatureUnit.FAHRENHEIT,
            )
        }
    }

    private fun fixture(): BatterySnapshot {
        val start = sample(NOW - 30 * 60_000L, 84, 32f)
        val end = sample(NOW - 5 * 60_000L, 82, 33f)
        val oldest = sample(NOW - 24 * 60 * 60_000L + 5_000L, 92, 23f)
        return BatterySnapshot(
            reading = Reading(
                level = 100, charging = false, full = false, plugged = false, screenOn = true,
                temperature = 33f, voltage = 4100, current = -420_000, averageCurrent = -380_000,
                energyNwh = 14_100_000_000L, counter = 3_200_000, status = BatteryHealthStatus.OVER_VOLTAGE,
                source = PowerSource.BATTERY, chargeMinutes = null, cycles = 123, technology = "Li-ion",
                time = NOW,
            ),
            estimates = Estimates(
                remainingMinutes = 332, capacityMah = 3888, healthPercent = 108,
                screenOnMinutes = 284, screenOffMinutes = 519, dischargeSpeed = 6.2,
                observedScreenOn = 57, observedScreenOff = 183,
            ),
            observations = listOf(oldest, start, end),
            sessions = listOf(BatterySession(start, end, charging = false, sampleCount = 2, peakTemperature = 33f)),
            retentionDays = 30,
        )
    }

    private fun sample(time: Long, level: Int, temp: Float) = Observation(
        time = time, level = level, plugged = false, charging = false, counter = 3_000_000,
        temperature = temp, screenOn = true, plugType = 0, currentMicroamps = -420_000, voltageMv = 4100,
    )

    private fun select(destination: NavDestination) {
        onMain { states.value = states.value.copy(selectedTab = destination) }
        idle()
    }

    private fun checkSlider(name: String, labelId: Int, before: String, progress: Float, after: String) {
        val label = activity.getString(labelId)
        val node = show(label, scroll = true, asDescription = true)
        assertEquals(label, node.contentDescription.toString())
        assertEquals(before, node.stateDescription.toString())
        capture(name)
        assertTrue(
            "Could not adjust $label using its accessibility action",
            node.performAction(
                AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id,
                Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, progress) },
            ),
        )
        idle()
        assertEquals(after, show(label, asDescription = true).stateDescription.toString())
    }

    private fun captureAfter(name: String, text: String, scroll: Boolean = false, seekUp: Boolean = false) {
        show(text, scroll, seekUp = seekUp)
        capture(name)
    }

    private fun show(
        text: String,
        scroll: Boolean = false,
        asDescription: Boolean = false,
        seekUp: Boolean = false,
    ): AccessibilityNodeInfo {
        repeat(if (scroll) 25 else 5) {
            idle()
            val all = nodes()
            val viewport = all.filter { it.isScrollable }
                .map(::bounds).maxByOrNull { it.height() }?.takeIf { it.height() >= 80 }
            val match = find(all, text, asDescription)
            val matchBounds = match?.let(::bounds)
            if (match != null && (viewport == null ||
                    (fullyInside(viewport, requireNotNull(matchBounds)) && textInside(match, viewport, text)))
            ) return match
            if (scroll && viewport != null) {
                val up = matchBounds?.let { it.top <= viewport.top } ?: seekUp
                swipe(viewport, up, smallStep = matchBounds != null)
            }
        }
        error("Could not show full anchor: $text")
    }

    private fun fullyInside(viewport: Rect, target: Rect): Boolean =
        !target.isEmpty && viewport.contains(target) && target.top > viewport.top && target.bottom < viewport.bottom

    // Compose exposes location of actual characters on simple text nodes. Descriptions and
    // merged groups without that extra data still get a viewport check and a reviewable frame.
    private fun textInside(node: AccessibilityNodeInfo, viewport: Rect, text: String): Boolean {
        val key = AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY
        val start = node.text?.indexOf(text)?.takeIf { it >= 0 } ?: return true
        if (key !in node.availableExtraData) return true
        val request = Bundle().apply {
            putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_START_INDEX, start)
            putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_LENGTH, text.length)
        }
        if (!node.refreshWithExtraData(key, request)) return false
        @Suppress("DEPRECATION")
        val locations = node.extras.getParcelableArray(key) ?: return true
        return locations.size == text.length && locations.indices.all { i ->
            val rect = locations[i] as? RectF
            text[i].isWhitespace() || (rect != null && RectF(viewport).contains(rect))
        }
    }

    private fun findNow(text: String) = find(nodes(), text, asDescription = false)

    private fun find(all: List<AccessibilityNodeInfo>, text: String, asDescription: Boolean) = all.firstOrNull {
        val candidate = if (asDescription) it.contentDescription else it.text ?: it.contentDescription
        it.isVisibleToUser && candidate?.contains(text) == true
    }

    private fun nodes(): List<AccessibilityNodeInfo> = buildList {
        fun visit(node: AccessibilityNodeInfo) {
            add(node)
            for (i in 0 until node.childCount) node.getChild(i)?.let(::visit)
        }
        automation.rootInActiveWindow?.let(::visit)
    }

    private fun bounds(node: AccessibilityNodeInfo) = Rect().apply(node::getBoundsInScreen)

    private fun swipe(viewport: Rect, up: Boolean, smallStep: Boolean) {
        val x = viewport.left + 12
        val distance = viewport.height() / if (smallStep) 10 else 4
        val startY = viewport.centerY() + if (up) -distance else distance
        val endY = viewport.centerY() + if (up) distance else -distance
        val start = SystemClock.uptimeMillis()
        motion(start, MotionEvent.ACTION_DOWN, x, startY)
        for (step in 1..12) {
            SystemClock.sleep(20L)
            motion(start, MotionEvent.ACTION_MOVE, x, startY + step * (endY - startY) / 12)
        }
        SystemClock.sleep(80L)
        motion(start, MotionEvent.ACTION_UP, x, endY)
    }

    private fun tap(x: Int, y: Int) {
        val start = SystemClock.uptimeMillis()
        motion(start, MotionEvent.ACTION_DOWN, x, y)
        motion(start, MotionEvent.ACTION_UP, x, y)
    }

    private fun motion(start: Long, action: Int, x: Int, y: Int) {
        val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x.toFloat(), y.toFloat(), 0)
        event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
        try {
            check(automation.injectInputEvent(event, true))
        } finally {
            event.recycle()
        }
    }

    private fun drawWidgetFrames(reading: Reading, dark: Boolean) = onMain {
        for ((width, height) in listOf(110 to 72, 128 to 82, 145 to 91, 162 to 101, 180 to 110)) {
            val host = FrameLayout(activity)
            val live = BatteryWidget.buildViews(activity, reading, height) { 94 }.apply(activity, host)
            val preview = LayoutInflater.from(activity).inflate(R.layout.battery_widget_preview, host, false)
            for ((surface, view) in listOf("live" to live, "picker" to preview)) {
                view.measure(
                    View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
                )
                view.layout(0, 0, width, height)
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                canvas.drawColor(if (dark) 0xff101713.toInt() else 0xfff4f7f3.toInt())
                view.draw(canvas)
                save("widget-$surface-${width}x$height", bitmap)
            }
        }
    }

    private fun capture(name: String) {
        idle()
        save(name, requireNotNull(automation.takeScreenshot()))
    }

    private fun save(name: String, bitmap: Bitmap) {
        try {
            File(frames, "$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
    }

    private fun idle() {
        runner.waitForIdleSync()
        automation.waitForIdle(100L, 5_000L)
    }

    private fun onMain(block: () -> Unit) = runner.runOnMainSync(block)

    private companion object {
        const val NOW = 1_800_000_000_000L
    }
}

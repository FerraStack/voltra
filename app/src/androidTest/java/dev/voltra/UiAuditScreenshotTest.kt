package dev.voltra

import android.accessibilityservice.AccessibilityService
import android.app.UiAutomation
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.os.SystemClock
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import androidx.compose.runtime.MutableState
import androidx.compose.ui.graphics.toArgb
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import dev.voltra.ui.NavDestination
import dev.voltra.ui.VoltraUiState
import dev.voltra.ui.VoltraViewModel
import dev.voltra.ui.components.ChartMetric
import dev.voltra.ui.theme.VoltraDarkColorScheme
import dev.voltra.ui.theme.VoltraLightColorScheme
import java.io.File
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Assume.assumeTrue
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
    private lateinit var model: VoltraViewModel
    private lateinit var revision: AtomicInteger
    private lateinit var active: MutableState<Boolean>
    private lateinit var frames: File

    @Test
    fun renderChangedScreens() {
        val args = InstrumentationRegistry.getArguments()
        val profile = args.getString("auditProfile")
        assumeNotNull(profile)
        assumeTrue(args.getString("auditPaths") != "1")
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

    /**
     * Changed paths that the direct-state captures above skip: retry after a failed first read,
     * Back, per-tab scroll, the switch rows, the export and clear row, section headings and chart
     * ticks that must not be cut, the Health estimate wording, an app theme that differs from the
     * system theme, and rotation of an open activity. Input goes through real touches and the
     * system Back action, not through view model calls.
     */
    @Test
    fun exerciseChangedPaths() {
        val args = InstrumentationRegistry.getArguments()
        val profile = args.getString("auditProfile")
        assumeNotNull(profile)
        assumeTrue(args.getString("auditPaths") == "1")
        require(profile!!.matches(Regex("[a-z0-9-]+")))
        val target = runner.targetContext
        val previousZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        frames = File(target.filesDir, "ui-audit/$profile").apply { mkdirs() }
        activity = runner.startActivitySync(
            Intent(target, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as MainActivity
        try {
            val dark = args.getString("auditTheme") == "dark"
            val systemDark = args.getString("auditSystem") == "dark"
            val russian = args.getString("auditLocale") == "ru"
            attach()
            applyFixture(fixtureState(dark, fixture()))
            val config = activity.resources.configuration
            assertEquals(args.getString("auditLocale"), config.locales[0].language)
            assertEquals(args.getString("auditFont")!!.toFloat(), config.fontScale, 0.01f)
            val night = config.uiMode and Configuration.UI_MODE_NIGHT_MASK
            assertEquals(
                if (systemDark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO,
                night,
            )
            // The in-app theme, not the system one, decides the window behind the content.
            val scheme = if (dark) VoltraDarkColorScheme else VoltraLightColorScheme
            val windowBackground = activity.window.decorView.background
            assertTrue(
                "Window background does not follow the app theme",
                windowBackground is ColorDrawable && windowBackground.color == scheme.background.toArgb(),
            )
            val fixtureSnapshot = requireNotNull(states.value.snapshot)

            // Retry after a failed first read goes through a real touch and a real repository read.
            onMain { states.value = states.value.copy(snapshot = null, loadFailed = true) }
            captureAfter("p00-retry-failed", activity.getString(R.string.load_failed_message))
            tapText(activity.getString(R.string.action_retry), exact = true)
            await("Retry did not recover from the failed read") {
                states.value.snapshot != null && !states.value.loadFailed
            }
            show(activity.getString(R.string.nav_settings), exact = true)
            capture("p01-retry-recovered")
            applyFixture(fixtureState(dark, fixtureSnapshot))

            // Back from a tab returns to Overview and keeps the app open.
            tapNav(activity.getString(R.string.nav_settings))
            await("Settings tab was not selected") { states.value.selectedTab == NavDestination.SETTINGS }
            assertTrue(automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
            await("Back did not return to Overview") { states.value.selectedTab == NavDestination.OVERVIEW }
            idle()
            assertFalse("Back left the app", activity.isFinishing)
            captureAfter(
                "p02-back-overview",
                activity.getString(R.string.cd_charge_gauge, "100%", activity.getString(R.string.state_on_battery)),
                scroll = true,
            )

            // Each tab keeps its own scroll position.
            val clearLabel = activity.getString(R.string.action_clear_history)
            tapNav(activity.getString(R.string.nav_settings))
            await("Settings tab was not selected") { states.value.selectedTab == NavDestination.SETTINGS }
            val clearTop = bounds(show(clearLabel, scroll = true, exact = true)).top
            tapNav(activity.getString(R.string.nav_health))
            await("Health tab was not selected") { states.value.selectedTab == NavDestination.HEALTH }
            tapNav(activity.getString(R.string.nav_settings))
            await("Settings tab was not selected") { states.value.selectedTab == NavDestination.SETTINGS }
            val clearAgain = bounds(show(clearLabel, exact = true)).top
            assertTrue("Settings scroll was lost: $clearTop -> $clearAgain", abs(clearTop - clearAgain) <= 2)

            // Each switch row is one target that toggles from its title.
            val switchTitle = activity.getString(R.string.settings_background_title)
            val row = show(switchTitle, scroll = true)
            assertTrue("The switch row is not a single checkable target", row.isCheckable)
            val viewport = nodes().filter { it.isScrollable }.map(::bounds).maxByOrNull { it.height() }
            assertNotNull(viewport)
            assertTrue("The switch row covers only its switch", bounds(row).width() * 10 >= viewport!!.width() * 6)
            val wasChecked = row.isChecked
            capture("p03-switch-before")
            tap(bounds(row).centerX(), bounds(row).centerY())
            await("The switch row did not toggle from its title") {
                show(switchTitle).isChecked != wasChecked
            }
            capture("p04-switch-after")
            tap(bounds(row).centerX(), bounds(row).centerY())
            await("The switch row did not toggle back") { show(switchTitle).isChecked == wasChecked }

            // Export and clear buttons keep equal heights with whole labels.
            val exportLabel = activity.getString(R.string.action_export_csv)
            val export = show(exportLabel, scroll = true, exact = true)
            val clear = show(clearLabel, scroll = true, exact = true)
            val exportBounds = bounds(show(exportLabel, exact = true))
            assertTrue(
                "Export and clear buttons differ in height: ${exportBounds.height()} vs ${bounds(clear).height()}",
                abs(exportBounds.height() - bounds(clear).height()) <= 1,
            )
            assertNotNull(export)
            capture("p05-settings-export-clear")

            // Section headings are whole, in both lines of the History and Health tabs.
            select(NavDestination.HISTORY)
            assertWhole(show(activity.getString(R.string.section_speed), scroll = true, exact = true), 20f, bold = true)
            assertWhole(show(activity.getString(R.string.section_speed_sub), scroll = true, exact = true), 12f, bold = false)
            show(activity.getString(R.string.section_speed), scroll = true, exact = true)
            capture("p06-history-heading")

            // Signed four-digit ticks are whole on the Current chart.
            val currents = Triple(-900, -1200, -900)
            applyFixture(fixtureState(dark, fixture(currentsMa = currents), ChartMetric.CURRENT))
            select(NavDestination.HISTORY)
            val (low, high) = ChartMetric.CURRENT.bounds(
                listOf(currents.first, currents.second, currents.third).map { it.toFloat() },
                TemperatureUnit.CELSIUS,
            )
            val lowTick = ChartMetric.CURRENT.formatAxis(low)
            val highTick = ChartMetric.CURRENT.formatAxis(high)
            assertWhole(show(highTick, scroll = true, exact = true), 10f, bold = false)
            assertWhole(show(lowTick, scroll = true, exact = true), 10f, bold = false)
            capture("p07-history-current-ticks")

            // Health shows the capacity result as an estimate, known and unavailable.
            val measured = if (russian) "Измерено" else "Measured"
            val estimateLabel = activity.getString(R.string.metric_capacity_estimate)
            applyFixture(fixtureState(dark, fixture()))
            select(NavDestination.HEALTH)
            val known = show(estimateLabel, scroll = true)
            assertTrue(known.text.toString(), known.text.toString().contains(activity.getString(R.string.format_mah, 3888)))
            assertTrue("An estimate is still labelled as measured", findNow(measured) == null)
            capture("p08-health-estimate-known")
            applyFixture(fixtureState(dark, fixture(capacityMah = null)))
            select(NavDestination.HEALTH)
            val unknown = show(estimateLabel, scroll = true)
            assertTrue(unknown.text.toString(), unknown.text.toString().contains(activity.getString(R.string.placeholder_dash)))
            assertTrue("An estimate is still labelled as measured", findNow(measured) == null)
            capture("p09-health-estimate-unavailable")

            // Rotate the open activity: the view model survives, the tab and scroll stay.
            applyFixture(fixtureState(dark, fixtureSnapshot))
            select(NavDestination.SETTINGS)
            show(exportLabel, scroll = true, exact = true)
            rotate(UiAutomation.ROTATION_FREEZE_90, Configuration.ORIENTATION_LANDSCAPE, dark, fixtureSnapshot)
            assertEquals(NavDestination.SETTINGS, states.value.selectedTab)
            show(exportLabel, scroll = true, exact = true)
            show(clearLabel, scroll = true, exact = true)
            capture("p10-rotated-landscape")
            rotate(UiAutomation.ROTATION_FREEZE_0, Configuration.ORIENTATION_PORTRAIT, dark, fixtureSnapshot)
            assertEquals(NavDestination.SETTINGS, states.value.selectedTab)
            show(exportLabel, scroll = true, exact = true)
            capture("p11-rotated-portrait")
        } finally {
            automation.setRotation(UiAutomation.ROTATION_FREEZE_0)
            onMain { activity.finish() }
            TimeZone.setDefault(previousZone)
        }
    }

    /** Rotates the open activity and waits for the new instance, which shares the same view model. */
    private fun rotate(rotation: Int, orientation: Int, dark: Boolean, fixtureSnapshot: BatterySnapshot) {
        val monitor = runner.addMonitor(MainActivity::class.java.name, null, false)
        try {
            assertTrue("Could not rotate the display", automation.setRotation(rotation))
            val next = monitor.waitForActivityWithTimeout(15_000L) as? MainActivity
            assertNotNull("The activity was not recreated by the rotation", next)
            activity = next!!
        } finally {
            runner.removeMonitor(monitor)
        }
        idle()
        await("The rotated activity is not in the requested orientation") {
            activity.resources.configuration.orientation == orientation
        }
        attach()
        // The new activity restarts its own refresh loop on resume; stop and invalidate it, then
        // restore the fixture readings under the tab the user was on.
        onMain {
            active.value = false
            revision.incrementAndGet()
            states.value = states.value.copy(snapshot = fixtureSnapshot, loadFailed = false)
        }
        idle()
    }

    private fun await(message: String, timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (!condition()) {
            if (SystemClock.uptimeMillis() > deadline) error(message)
            idle()
            SystemClock.sleep(50L)
        }
    }

    private fun tapText(text: String, exact: Boolean = false) {
        val box = bounds(show(text, exact = exact))
        tap(box.centerX(), box.centerY())
    }

    /** Taps the bottom-bar item (or rail item) with [label], not a heading that repeats the word. */
    private fun tapNav(label: String) {
        val screen = nodes().firstOrNull()?.let(::bounds) ?: error("No window")
        val item = nodes().firstOrNull {
            it.isVisibleToUser && (it.text ?: it.contentDescription)?.toString() == label &&
                (bounds(it).top > screen.top + screen.height() * 7 / 10 || bounds(it).left < screen.width() / 5)
        } ?: error("Navigation item not visible: $label")
        tap(bounds(item).centerX(), bounds(item).centerY())
    }

    /**
     * Compose draws a clipped label at the width it was given, so a node narrower than the text's
     * natural width, on a single line, is a cut label. Wrapped text is whole.
     */
    private fun assertWhole(node: AccessibilityNodeInfo, sp: Float, bold: Boolean) {
        val text = node.text.toString()
        val paint = Paint().apply {
            typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, activity.resources.displayMetrics)
        }
        val needed = paint.measureText(text)
        val box = bounds(node)
        val lineHeight = paint.fontMetrics.descent - paint.fontMetrics.ascent
        val wrapped = box.height() >= lineHeight * 1.5f
        assertTrue("'$text' is cut: ${box.width()} px shown, $needed px needed", wrapped || box.width() + 3 >= needed)
    }

    private fun installFixture(dark: Boolean) {
        attach()
        applyFixture(fixtureState(dark, fixture()))
    }

    /** Wires this test to the activity's view model and stops the activity's own refresh loop. */
    private fun attach() {
        onMain {
            model = ViewModelProvider(activity)[VoltraViewModel::class.java]
            // Keep the actual activity, app theme, insets, navigation and controls. Replace only
            // their data in this debug test, after preventing the activity's scheduled refreshes.
            @Suppress("UNCHECKED_CAST")
            active = MainActivity::class.java.getDeclaredField("active").apply { isAccessible = true }
                .get(activity) as MutableState<Boolean>
            active.value = false
            @Suppress("UNCHECKED_CAST")
            states = VoltraViewModel::class.java.getDeclaredField("_uiState").apply { isAccessible = true }
                .get(model) as MutableStateFlow<VoltraUiState>
            revision = VoltraViewModel::class.java.getDeclaredField("snapshotRevision").apply { isAccessible = true }
                .get(model) as AtomicInteger
        }
    }

    /**
     * Installs [state] and proves that no refresh begun earlier can replace its readings. The startup
     * refresh and the activity's refresh do not set `isRefreshing`, so waiting on that flag does not
     * cover them. Instead every refresh in flight is invalidated by the view model's own revision
     * counter, and one more is started and invalidated in the same main-thread turn so that a real
     * repository read is guaranteed to be in flight while the fixture is present.
     */
    private fun applyFixture(state: VoltraUiState) {
        onMain {
            active.value = false
            model.refresh()
            revision.incrementAndGet()
            states.value = state
        }
        val installed = states.value.snapshot
        val until = SystemClock.uptimeMillis() + 750L
        while (SystemClock.uptimeMillis() < until) {
            SystemClock.sleep(50L)
            assertSame("A stale refresh replaced the fixture readings", installed, states.value.snapshot)
            assertFalse("A stale refresh reported a load failure", states.value.loadFailed)
        }
        idle()
    }

    private fun fixtureState(
        dark: Boolean,
        snapshot: BatterySnapshot,
        metric: ChartMetric = ChartMetric.TEMPERATURE,
    ) = VoltraUiState(
        snapshot = snapshot,
        chartMetric = metric,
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

    /** [currentsMa] replaces the three sample currents (oldest, start, end) in milliamps. */
    private fun fixture(
        currentsMa: Triple<Int, Int, Int>? = null,
        capacityMah: Int? = 3888,
    ): BatterySnapshot {
        val start = sample(NOW - 30 * 60_000L, 84, 32f, currentsMa?.second?.times(1000) ?: -420_000)
        val end = sample(NOW - 5 * 60_000L, 82, 33f, currentsMa?.third?.times(1000) ?: -420_000)
        val oldest = sample(NOW - 24 * 60 * 60_000L + 5_000L, 92, 23f, currentsMa?.first?.times(1000) ?: -420_000)
        return BatterySnapshot(
            reading = Reading(
                level = 100, charging = false, full = false, plugged = false, screenOn = true,
                temperature = 33f, voltage = 4100, current = -420_000, averageCurrent = -380_000,
                energyNwh = 14_100_000_000L, counter = 3_200_000, status = BatteryHealthStatus.OVER_VOLTAGE,
                source = PowerSource.BATTERY, chargeMinutes = null, cycles = 123, technology = "Li-ion",
                time = NOW,
            ),
            estimates = Estimates(
                remainingMinutes = 332, capacityMah = capacityMah, healthPercent = capacityMah?.let { 108 },
                screenOnMinutes = 284, screenOffMinutes = 519, dischargeSpeed = 6.2,
                observedScreenOn = 57, observedScreenOff = 183,
            ),
            observations = listOf(oldest, start, end),
            sessions = listOf(BatterySession(start, end, charging = false, sampleCount = 2, peakTemperature = 33f)),
            retentionDays = 30,
        )
    }

    private fun sample(time: Long, level: Int, temp: Float, currentMicroamps: Int = -420_000) = Observation(
        time = time, level = level, plugged = false, charging = false, counter = 3_000_000,
        temperature = temp, screenOn = true, plugType = 0, currentMicroamps = currentMicroamps, voltageMv = 4100,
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

    private fun captureAfter(
        name: String,
        text: String,
        scroll: Boolean = false,
        seekUp: Boolean = false,
        exact: Boolean = false,
    ) {
        show(text, scroll, seekUp = seekUp, exact = exact)
        capture(name)
    }

    private fun show(
        text: String,
        scroll: Boolean = false,
        asDescription: Boolean = false,
        seekUp: Boolean = false,
        exact: Boolean = false,
    ): AccessibilityNodeInfo {
        repeat(if (scroll) 25 else 5) {
            idle()
            val all = nodes()
            val viewport = all.filter { it.isScrollable }
                .map(::bounds).maxByOrNull { it.height() }?.takeIf { it.height() >= 80 }
            val match = find(all, text, asDescription, exact)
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

    private fun findNow(text: String, exact: Boolean = false) = find(nodes(), text, asDescription = false, exact = exact)

    private fun find(
        all: List<AccessibilityNodeInfo>,
        text: String,
        asDescription: Boolean,
        exact: Boolean = false,
    ) = all.firstOrNull {
        val candidate = if (asDescription) it.contentDescription else it.text ?: it.contentDescription
        it.isVisibleToUser && candidate != null &&
            (if (exact) candidate.toString() == text else candidate.contains(text))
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

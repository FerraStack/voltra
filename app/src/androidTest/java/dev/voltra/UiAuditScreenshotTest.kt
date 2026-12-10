package dev.voltra

import android.accessibilityservice.AccessibilityService
import android.app.Instrumentation
import android.app.UiAutomation
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.content.ComponentName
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
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.SizeF
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.TextView
import androidx.compose.runtime.MutableState
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.lifecycle.Lifecycle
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
import java.io.IOException
import java.text.DateFormat
import java.util.Date
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
    private lateinit var defaultSource: () -> BatterySnapshot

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
            captureAfter("04-history-temperature-selected", readout, scroll = true)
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
            assertNoLonePunctuation(activity.getString(R.string.settings_charge_alert_desc))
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
     * Changed paths that the direct-state captures above skip: a failing first read and the Retry
     * button, Back, per-tab scroll, the switch rows, the export and clear row, section headings and
     * chart ticks that must not be cut or off their grid lines, the Health estimate wording, an app
     * theme that differs from the system theme, and rotation of an open activity. Input goes through
     * real touches and the system Back action. Reads of the battery are driven through the view
     * model's own refresh, with controlled failing, delayed and stale results.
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
        // Both sources are configured before the activity, and so its view model, exists. The one read
        // that the constructor starts fails at once. Every later read (the activity's refresh on resume,
        // Retry) is held back until the test releases it, and then fails too, so the failure that the
        // test sees before the release can only have come from the constructor's own read.
        val startupReads = AtomicInteger()
        val laterReads = AtomicInteger()
        val release = CountDownLatch(1)
        defaultSource = { BatteryRepository.getInstance(target).snapshot() }
        VoltraViewModel.startupSource = {
            startupReads.incrementAndGet()
            throw IOException("Controlled first read failure")
        }
        VoltraViewModel.laterSource = {
            laterReads.incrementAndGet()
            check(release.await(60, TimeUnit.SECONDS)) { "The held read was never released" }
            throw IOException("Controlled later read failure")
        }
        try {
            activity = runner.startActivitySync(
                Intent(target, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            ) as MainActivity
        } finally {
            VoltraViewModel.startupSource = null
            VoltraViewModel.laterSource = null
        }
        try {
            val dark = args.getString("auditTheme") == "dark"
            val systemDark = args.getString("auditSystem") == "dark"
            val russian = args.getString("auditLocale") == "ru"
            attach()
            val fixtureSnapshot = fixture()
            val gauge = activity.getString(R.string.cd_charge_gauge, "100%", activity.getString(R.string.state_on_battery))
            val settingsNav = activity.getString(R.string.nav_settings)
            val healthNav = activity.getString(R.string.nav_health)
            val exportLabel = activity.getString(R.string.action_export_csv)
            val clearLabel = activity.getString(R.string.action_clear_history)
            val retry = activity.getString(R.string.action_retry)
            val loadFailed = activity.getString(R.string.load_failed_message)

            // The view model's own first read failed; nothing here clears or assigns the state. Then
            // the real Retry button: once while the read still fails, and once after it succeeds.
            await("The constructor's first read did not fail the first load") { states.value.loadFailed }
            assertEquals("The constructor read more or less than once", 1, startupReads.get())
            assertEquals("A later read was released before the constructor's failure was shown", 1L, release.count)
            assertNull("A failed first read left a snapshot", states.value.snapshot)
            captureAfter("p00-retry-failed", loadFailed)
            release.countDown()
            val readsBeforeRetry = laterReads.get()
            tapText(retry, exact = true)
            await("The retry did not read again") { laterReads.get() > readsBeforeRetry && !states.value.isRefreshing }
            assertTrue(
                "A failed retry cleared the failure",
                states.value.loadFailed && states.value.snapshot == null,
            )
            show(loadFailed)
            onMain { model.snapshotSource = { fixtureSnapshot } }
            tapText(retry, exact = true)
            await("Retry did not recover from the failed read") {
                states.value.snapshot != null && !states.value.loadFailed
            }
            assertSame("Retry did not install the repository snapshot", fixtureSnapshot, states.value.snapshot)
            onMain { model.snapshotSource = defaultSource }
            show(gauge, scroll = true, asDescription = true)
            capture("p01-retry-recovered")

            // Everything below runs on the fixture, with the activity's own refresh loop stopped.
            applyFixture(fixtureState(dark, fixtureSnapshot))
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

            // Back from a tab returns to Overview and keeps the app open.
            tapNav(settingsNav)
            await("Settings tab was not selected") { states.value.selectedTab == NavDestination.SETTINGS }
            assertTrue(automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
            await("Back did not return to Overview") { states.value.selectedTab == NavDestination.OVERVIEW }
            idle()
            assertFalse("Back left the app", activity.isFinishing)
            show(gauge, scroll = true, asDescription = true)
            capture("p02-back-overview")

            // Each tab keeps its own scroll position: leave Settings at its bottom and come back.
            tapNav(settingsNav)
            await("Settings tab was not selected") { states.value.selectedTab == NavDestination.SETTINGS }
            scrollToEdge(top = false)
            val clearTop = bounds(show(clearLabel, scroll = true, exact = true)).top
            tapNav(healthNav)
            await("Health tab was not selected") { states.value.selectedTab == NavDestination.HEALTH }
            tapNav(settingsNav)
            await("Settings tab was not selected") { states.value.selectedTab == NavDestination.SETTINGS }
            val clearAgain = bounds(show(clearLabel, exact = true)).top
            assertTrue("Settings scroll was lost: $clearTop -> $clearAgain", abs(clearTop - clearAgain) <= 2)

            // Section titles on Settings are headings that assistive technology can jump between.
            scrollToEdge(top = true)
            for (group in listOf(
                R.string.settings_group_battery, R.string.settings_group_monitoring, R.string.settings_group_alerts,
                R.string.settings_group_appearance, R.string.settings_group_history, R.string.settings_group_about,
            )) {
                val title = activity.getString(group).uppercase()
                assertTrue("'$title' is not a heading", show(title, scroll = true, exact = true).isHeading)
            }

            // Each switch row is one target that toggles from its title.
            val switchTitle = activity.getString(R.string.settings_background_title)
            scrollToEdge(top = true)
            show(switchTitle, scroll = true)
            val row = control(switchTitle) { it.isCheckable }
            val scrollArea = requireNotNull(scrollViewport())
            assertTrue(
                "The switch row covers only its switch",
                bounds(row).width() * 10 >= scrollArea.width() * 6,
            )
            val wasChecked = row.isChecked
            // The touch lands on the centre of the title's own Compose text (a start-aligned Text that
            // wraps its content), and not on the middle of the row, which can be blank space or the switch.
            val title = requireNotNull(composeText(switchTitle)) { "No single Text holds the title '$switchTitle'" }
            val tapX = title.bounds.centerX().roundToInt()
            val tapY = title.bounds.centerY().roundToInt()
            assertTrue(
                "The title's centre ($tapX, $tapY) is outside its row ${bounds(row).flattenToString()}",
                bounds(row).contains(tapX, tapY) && title.bounds.contains(tapX.toFloat(), tapY.toFloat()),
            )
            capture("p03-switch-before")
            tap(tapX, tapY)
            await("The switch row did not toggle from its title") {
                runCatching { control(switchTitle) { it.isCheckable }.isChecked != wasChecked }.getOrDefault(false)
            }
            capture("p04-switch-after")
            tap(tapX, tapY)
            await("The switch row did not toggle back") {
                runCatching { control(switchTitle) { it.isCheckable }.isChecked == wasChecked }.getOrDefault(false)
            }

            // Export and clear are stacked, full-width buttons (SettingsScreen.kt, History & Data): they share one width
            // and every label is whole. They no longer share a row, so equal height is not asserted: a label that wraps
            // makes its own button taller.
            scrollToEdge(top = false)
            show(exportLabel, scroll = true, exact = true)
            show(clearLabel, scroll = true, exact = true)
            val exportButton = control(exportLabel, exact = true) { it.isClickable && !it.isCheckable }
            val clearButton = control(clearLabel, exact = true) { it.isClickable && !it.isCheckable }
            assertTrue(
                "Export and clear buttons differ in width: ${bounds(exportButton).width()} vs ${bounds(clearButton).width()}",
                abs(bounds(exportButton).width() - bounds(clearButton).width()) <= 1,
            )
            for (label in listOf(
                R.string.action_export_backup, R.string.action_import_backup, R.string.action_export_csv,
                R.string.action_export_sessions_csv, R.string.action_clear_history,
            )) assertNoWordSplit(activity.getString(label))
            capture("p05-settings-export-clear")

            // Section headings are whole, in both lines of the History and Health tabs.
            select(NavDestination.HISTORY)
            scrollToEdge(top = true)
            assertWhole(show(activity.getString(R.string.section_speed), scroll = true, exact = true), 20f, bold = true)
            assertWhole(show(activity.getString(R.string.section_speed_sub), scroll = true, exact = true), 12f, bold = false)
            show(activity.getString(R.string.section_speed), scroll = true, exact = true)
            capture("p06-history-heading")

            // Signed four-digit ticks are whole on the Current chart and sit on their grid lines.
            val currents = Triple(-900, -1200, -900)
            applyFixture(fixtureState(dark, fixture(currentsMa = currents), ChartMetric.CURRENT))
            select(NavDestination.HISTORY)
            scrollToEdge(top = true)
            val (low, high) = ChartMetric.CURRENT.bounds(
                listOf(currents.first, currents.second, currents.third).map { it.toFloat() },
                TemperatureUnit.CELSIUS,
            )
            // Top to bottom: high, middle, low.
            val currentTicks = listOf(high, (low + high) / 2f, low).map(ChartMetric.CURRENT::formatAxis)
            val currentChart = activity.getString(R.string.chart_label_current)
            show(currentChart, scroll = true, asDescription = true)
            assertWhole(show(currentTicks[0], scroll = true, exact = true), 10f, bold = false)
            assertWhole(show(currentTicks[2], scroll = true, exact = true), 10f, bold = false)
            assertTicksOnGrid(show(currentChart, asDescription = true), currentTicks)
            capture("p07-history-current-ticks")

            // Health shows the capacity result as an estimate, known and unavailable.
            val measured = if (russian) "Измерено" else "Measured"
            val estimateLabel = activity.getString(R.string.metric_capacity_estimate)
            val estimateHint = activity.getString(R.string.metric_capacity_hint)
            // At 200% font in English the 122 dp of the card cannot hold the hint on two lines, so the
            // old two-line cap with an ellipsis would cut it; the check below must see all of it drawn.
            val needsMoreThanTwoLines = !russian && args.getString("auditFont")!!.toFloat() >= 2f
            applyFixture(fixtureState(dark, fixture()))
            select(NavDestination.HEALTH)
            showCard(estimateLabel, estimateHint)
            val known = cardTexts(estimateLabel)
            assertTrue(known.toString(), known.any { it.contains(activity.getString(R.string.format_mah, 3888)) })
            assertTrue(known.toString(), known.any { it.contains(estimateHint) })
            assertTrue("An estimate is still labelled as measured", findNow(measured) == null)
            assertHintDrawn("known capacity", estimateHint, needsMoreThanTwoLines)
            capture("p08-health-estimate-known")
            applyFixture(fixtureState(dark, fixture(capacityMah = null)))
            select(NavDestination.HEALTH)
            showCard(estimateLabel, estimateHint)
            val unknown = cardTexts(estimateLabel)
            assertTrue(unknown.toString(), unknown.any { it.contains(activity.getString(R.string.placeholder_dash)) })
            assertTrue(unknown.toString(), unknown.any { it.contains(estimateHint) })
            assertTrue("An estimate is still labelled as measured", findNow(measured) == null)
            assertHintDrawn("unavailable capacity", estimateHint, needsMoreThanTwoLines)
            capture("p09-health-estimate-unavailable")

            // Recreate the open activity at the same size: Compose restores the scroll as a pixel
            // offset, so with an unchanged layout the section the user was reading must be exactly
            // where it was. A reset to the top and any other offset, nonzero or not, both fail.
            applyFixture(fixtureState(dark, fixtureSnapshot))
            select(NavDestination.SETTINGS)
            scrollToEdge(top = true)
            val anchor = activity.getString(R.string.settings_group_alerts).uppercase()
            val anchorBefore = bounds(show(anchor, scroll = true, exact = true)).top
            val readBefore = scrollRead()
            val offsetBefore = readBefore.value
            assertTrue("Precondition: Settings is scrolled away from the top ($offsetBefore px)", offsetBefore > 0)
            // Away from the bottom too: the end of the page has its own check (p16, p17).
            assertTrue("Precondition: Settings is not at its end: $readBefore", readBefore.max - offsetBefore >= 150)
            capture("p10-anchor-before-recreate")
            recreateActivity(fixtureSnapshot) { onMain { activity.recreate() } }
            // Before any scroll: the same tab, the same offset read from the scroll container, the
            // same anchor at the same place.
            assertEquals(NavDestination.SETTINGS, states.value.selectedTab)
            awaitPageLaidOut()
            val readAfter = scrollRead()
            val offsetAfter = readAfter.value
            if (!restoresOffset(offsetBefore, offsetAfter)) capture("failure-p11-offset")
            assertTrue(
                "Settings scroll offset was not restored: $readBefore -> $readAfter",
                restoresOffset(offsetBefore, offsetAfter),
            )
            val anchorNode = findNow(anchor, exact = true) ?: error("Anchor '$anchor' is gone after recreation")
            val anchorAfter = bounds(anchorNode).top
            assertTrue(
                "Settings scroll was not restored: anchor '$anchor' moved from $anchorBefore to $anchorAfter",
                abs(anchorBefore - anchorAfter) <= 2,
            )
            capture("p11-anchor-after-recreate")

            // Rotate the open activity. Compose saves the scroll as a pixel offset and the view model
            // survives, so with no gesture after a rotation the offset must be what it was, in both
            // directions, even though the layout changes size. The offset is read from the scroll
            // container itself and set through its own scroll action, so no gesture timing and no
            // clipped accessibility bounds decide the result.
            val offset = 137
            scrollPageTo(offset)
            assertTrue("The page cannot be scrolled $offset px: ${scrollRead()}", scrollRead().max >= offset + 200)
            // The reader tells a reset to the top and another nonzero offset from this one, on the real page.
            scrollPageTo(0)
            assertFalse("A reset to the top passes as $offset px", restoresOffset(offset, scrollRead().value))
            scrollPageTo(offset + 41)
            assertFalse("Another nonzero offset passes as $offset px", restoresOffset(offset, scrollRead().value))
            scrollPageTo(offset)
            assertTrue("The page is not at $offset px: ${scrollRead()}", restoresOffset(offset, scrollRead().value))
            capture("p12-before-rotation")
            recreateActivity(fixtureSnapshot) {
                assertTrue("Could not rotate the display", automation.setRotation(UiAutomation.ROTATION_FREEZE_90))
            }
            awaitOrientation(Configuration.ORIENTATION_LANDSCAPE)
            assertEquals(NavDestination.SETTINGS, states.value.selectedTab)
            awaitPageLaidOut()
            val inLandscape = scrollRead()
            assertTrue("The landscape page is shorter than the saved offset: $inLandscape", inLandscape.max > offset)
            assertTrue(
                "Rotation to landscape changed the Settings scroll from $offset px to ${inLandscape.value} px",
                restoresOffset(offset, inLandscape.value),
            )
            capture("p13-rotated-landscape")
            recreateActivity(fixtureSnapshot) {
                assertTrue("Could not rotate the display", automation.setRotation(UiAutomation.ROTATION_FREEZE_0))
            }
            awaitOrientation(Configuration.ORIENTATION_PORTRAIT)
            assertEquals(NavDestination.SETTINGS, states.value.selectedTab)
            awaitPageLaidOut()
            val backInPortrait = scrollRead()
            assertTrue(
                "Rotation back to portrait changed the Settings scroll from $offset px to ${backInPortrait.value} px",
                restoresOffset(offset, backInPortrait.value),
            )
            capture("p14-rotated-portrait")

            // The capacity chart needs two qualifying charges; its ticks sit on its grid lines.
            applyFixture(fixtureState(dark, fixture(charges = true)))
            select(NavDestination.HEALTH)
            scrollToEdge(top = true)
            val capacities = requireNotNull(states.value.snapshot).sessions.mapNotNull { it.capacity }.takeLast(10)
            assertTrue("The fixture has no capacity chart: $capacities", capacities.size >= 2)
            val capacityChart = activity.getString(R.string.cd_capacity_chart, capacities.size, capacities.last())
            val capacityLow = capacities.min() * 0.9f
            val capacityHigh = (capacities.max() * 1.1f).coerceAtLeast(capacityLow + 1f)
            val capacityTicks = listOf(capacityHigh, (capacityLow + capacityHigh) / 2f, capacityLow).map { "${it.toInt()}" }
            show(capacityChart, scroll = true, asDescription = true)
            for (tick in capacityTicks) show(tick, scroll = true, exact = true)
            assertTicksOnGrid(show(capacityChart, asDescription = true), capacityTicks)
            capture("p15-health-capacity-chart")

            // Recreate the activity with Settings left at its very end. The first layout of the new activity has no
            // window insets yet, so its scroll range is shorter by their height and the saved offset is cut to it;
            // the offset must be back once the insets are in.
            applyFixture(fixtureState(dark, fixtureSnapshot))
            select(NavDestination.SETTINGS)
            // The tab is drawn a moment after it is selected; a scroll sent before that moves the page being left.
            val lastButton = activity.getString(R.string.action_clear_history)
            await("Settings was not drawn") { composeText(lastButton) != null }
            await("Settings did not reach its end") {
                scrollToEdge(top = false)
                scrollRead().let { it.max > 0 && it.value == it.max }
            }
            val endBefore = scrollRead()
            assertTrue("Precondition: Settings is at its end: $endBefore", endBefore.value == endBefore.max && endBefore.max > 0)
            capture("p16-end-before-recreate")
            recreateActivity(fixtureSnapshot) { onMain { activity.recreate() } }
            assertEquals(NavDestination.SETTINGS, states.value.selectedTab)
            awaitPageLaidOut()
            settleScroll()
            val endAfter = scrollRead()
            File(frames, "p17-end-offsets.txt").writeText("before $endBefore\nafter $endAfter\n")
            capture("p17-end-after-recreate")
            assertTrue(
                "Settings was not restored to its end: $endBefore -> $endAfter",
                restoresOffset(endBefore.value, endAfter.value) && endAfter.value == endAfter.max,
            )
        } finally {
            release.countDown()
            automation.setRotation(UiAutomation.ROTATION_FREEZE_0)
            onMain { activity.finish() }
            TimeZone.setDefault(previousZone)
        }
    }

    /**
     * Control for the startup check above: when the constructor's own read is held back like every
     * other read, no failure may appear, so the failure seen there is the constructor's read and not
     * the activity's refresh on resume. Releasing the held reads then produces the failure.
     */
    @Test
    fun startupFailureNeedsTheConstructorRead() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("auditStartupControl") == "1")
        val target = runner.targetContext
        val started = AtomicInteger()
        val release = CountDownLatch(1)
        val held: () -> BatterySnapshot = {
            started.incrementAndGet()
            check(release.await(60, TimeUnit.SECONDS)) { "The held read was never released" }
            throw IOException("Controlled read failure")
        }
        VoltraViewModel.startupSource = held
        VoltraViewModel.laterSource = held
        try {
            activity = runner.startActivitySync(
                Intent(target, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            ) as MainActivity
        } finally {
            VoltraViewModel.startupSource = null
            VoltraViewModel.laterSource = null
        }
        try {
            attach()
            await("The held reads did not start") { started.get() >= 1 }
            val deadline = SystemClock.uptimeMillis() + 3_000L
            while (SystemClock.uptimeMillis() < deadline) {
                assertFalse("A failure appeared while every read was held", states.value.loadFailed)
                idle()
            }
            release.countDown()
            await("Releasing the held reads did not fail the first load") { states.value.loadFailed }
        } finally {
            release.countDown()
            onMain { activity.finish() }
        }
    }

    /**
     * The live widget in a real [AppWidgetHostView]. One instance reports two launcher configurations,
     * 180x110 dp and 260x80 dp, through the host's own size API, and the views the provider submitted
     * through the production [BatteryWidget.update] path are what the host selects from. The host view is
     * resized between the two and the device is rotated. The provider must receive exactly those two
     * sizes (the host deducts its default padding, which the test measures and adds back), the card must
     * be that size, the 180x110 card must show the whole detail line with temperature and health estimate,
     * and the 260x80 card exactly the compact line without them. Needs the bind
     * permission that the CI script grants to the app. The light/dark theme is the system theme.
     */
    @Test
    fun exerciseHostedWidget() {
        val args = InstrumentationRegistry.getArguments()
        val profile = args.getString("auditProfile")
        assumeNotNull(profile)
        assumeTrue(args.getString("auditHostedWidget") == "1")
        require(profile!!.matches(Regex("[a-z0-9-]+")))
        val target = runner.targetContext
        val previousZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        frames = File(target.filesDir, "ui-audit/$profile").apply { mkdirs() }
        activity = runner.startActivitySync(
            Intent(target, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as MainActivity
        val dark = args.getString("auditTheme") == "dark"
        val fixtureSnapshot = fixture()
        val reading = fixtureSnapshot.reading
        val manager = AppWidgetManager.getInstance(target)
        val host = AppWidgetHost(target, HOST_ID)
        val widgetId = host.allocateAppWidgetId()
        var container: FrameLayout? = null
        try {
            installFixture(dark)
            val provider = ComponentName(target, BatteryWidget::class.java)
            assertTrue(
                "The app may not bind its own widget (the script grants it with the appwidget utility: appwidget grantbind)",
                manager.bindAppWidgetIdIfAllowed(widgetId, provider),
            )
            host.startListening()
            val hostView = host.createView(target, widgetId, requireNotNull(manager.getAppWidgetInfo(widgetId)))
            // The named launcher content areas. A host view subtracts its default padding from every size
            // it reports and from the area it selects a view for, so the sizes asked for are measured
            // against what the provider receives, and the host view is made larger by that padding.
            val large = SizeF(180f, 110f)
            val compact = SizeF(260f, 80f)
            val density = activity.resources.displayMetrics.density
            val frame = FrameLayout(target).apply {
                // The app's current window backgrounds (Ember Glow, mirrors VoltraDarkColorScheme and VoltraLightColorScheme).
        setBackgroundColor(themeBackground(dark))
                addView(hostView, FrameLayout.LayoutParams(1, 1, Gravity.CENTER))
            }
            container = frame
            fun reportedSizes(): List<SizeF> =
                manager.getAppWidgetOptions(widgetId)
                    .getParcelableArrayList<SizeF>(AppWidgetManager.OPTION_APPWIDGET_SIZES).orEmpty()
            fun report(sizes: List<SizeF>) = onMain { hostView.updateAppWidgetSize(Bundle(), sizes) }
            report(listOf(large, compact))
            val probe = reportedSizes()
            assertEquals("The host sizes did not reach the widget options: $probe", 2, probe.size)
            val padX = large.width - probe[0].width
            val padY = large.height - probe[0].height
            assertTrue("The host reported a larger area than it was given: $padX x $padY", padX >= 0f && padY >= 0f)
            // Ask again with the padding added back: the provider must now receive exactly the named sizes.
            report(listOf(SizeF(large.width + padX, large.height + padY), SizeF(compact.width + padX, compact.height + padY)))
            fun assertProviderSizes(step: String) {
                val reported = reportedSizes()
                assertEquals("$step: the provider got $reported", 2, reported.size)
                for ((named, got) in listOf(large, compact).zip(reported)) {
                    assertTrue(
                        "$step: the provider got ${got.width}x${got.height} dp instead of ${named.width}x${named.height} dp",
                        abs(got.width - named.width) <= 0.5f && abs(got.height - named.height) <= 0.5f,
                    )
                }
            }
            assertProviderSizes("After the host reported both configurations")
            fun resizeHost(size: SizeF) = onMain {
                hostView.layoutParams = FrameLayout.LayoutParams(
                    ((size.width + padX) * density).toInt(), ((size.height + padY) * density).toInt(), Gravity.CENTER,
                )
                hostView.requestLayout()
            }
            fun attachToActivity() = onMain {
                (frame.parent as? ViewGroup)?.removeView(frame)
                activity.addContentView(
                    frame, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
                )
            }
            attachToActivity()
            resizeHost(large)

            val state = target.getString(R.string.state_discharging)
            val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(reading.time))
            val temperature = target.getString(
                R.string.widget_temp_label, AppPreferences.temperatureUnit(target).format(target, requireNotNull(reading.temperature)),
            )
            val health = target.getString(R.string.widget_health_label, 94)
            val largeDetail = BatteryWidget.detail(state, time, temperature, health)
            val compactDetail = BatteryWidget.detail(state, time)

            /** What the host view shows right now: the card's own size and the whole rendered detail line. */
            fun rendered(): HostedDetail? {
                var result: HostedDetail? = null
                onMain {
                    val root = hostView.findViewById<View>(R.id.widget_root)
                    val detail = hostView.findViewById<TextView>(R.id.widget_detail)
                    val layout = detail?.layout
                    if (root != null && layout != null && root.width > 0) {
                        val visible = Rect()
                        val shown = detail.getGlobalVisibleRect(visible)
                        result = HostedDetail(
                            text = detail.text.toString(),
                            lines = layout.lineCount,
                            ellipsized = (0 until layout.lineCount).any { layout.getEllipsisCount(it) > 0 },
                            clipped = !shown || visible.height() < detail.height || visible.width() < detail.width ||
                                layout.height > detail.height - detail.compoundPaddingTop - detail.compoundPaddingBottom,
                            widthDp = root.width / density,
                            heightDp = root.height / density,
                        )
                    }
                }
                return result
            }
            // Each poll submits the fixture through the production path, so a refresh that the system
            // started with the emulator's own reading cannot leave the host on other data. The wait ends
            // when the host shows the expected line, in a card of the named size, whole: within its line
            // limit, without an ellipsis and not cut. A poll that still sees it cut may be a layout in
            // progress; a line that is still cut after 20 s fails with the state of the last poll.
            fun awaitRendered(step: String, size: SizeF, expected: String, maxLines: Int) {
                var last: HostedDetail? = null
                runCatching {
                    await("", timeoutMs = 20_000L) {
                        BatteryWidget.update(target, reading) { 94 }
                        last = rendered()
                        last?.let {
                            it.text == expected && abs(it.widthDp - size.width) <= 1f && abs(it.heightDp - size.height) <= 1f &&
                                it.lines in 1..maxLines && !it.ellipsized && !it.clipped
                        } == true
                    }
                }
                val shown = last ?: error("$step: the host view never rendered the widget")
                assertEquals("$step: card width in dp", size.width, shown.widthDp, 1f)
                assertEquals("$step: card height in dp", size.height, shown.heightDp, 1f)
                assertEquals("$step: the detail line", expected, shown.text)
                assertTrue("$step: the detail needs ${shown.lines} lines, at most $maxLines are allowed", shown.lines in 1..maxLines)
                assertFalse("$step: the detail is shortened with an ellipsis: ${shown.text}", shown.ellipsized)
                assertFalse("$step: the detail is cut by the card: ${shown.text}", shown.clipped)
                assertProviderSizes(step)
            }
            fun awaitLarge(step: String) = awaitRendered(step, large, largeDetail, maxLines = 3)
            fun awaitCompact(step: String) {
                awaitRendered(step, compact, compactDetail, maxLines = 1)
                val shown = requireNotNull(rendered())
                assertFalse("$step: the compact card shows the temperature", shown.text.contains(temperature))
                assertFalse("$step: the compact card shows the health estimate", shown.text.contains(health))
            }

            awaitLarge("180x110 dp before any resize")
            capture("h00-host-180x110")
            resizeHost(compact)
            awaitCompact("260x80 dp after the resize")
            capture("h01-host-resized-260x80")

            // Rotation: the new activity hosts the same view, still with both configurations reported.
            recreateActivity(fixtureSnapshot) {
                assertTrue("Could not rotate the display", automation.setRotation(UiAutomation.ROTATION_FREEZE_90))
            }
            awaitOrientation(Configuration.ORIENTATION_LANDSCAPE)
            attachToActivity()
            resizeHost(compact)
            awaitCompact("260x80 dp after rotating to landscape")
            capture("h02-host-landscape-260x80")
            resizeHost(large)
            awaitLarge("180x110 dp after rotating to landscape")
            capture("h03-host-landscape-180x110")
            recreateActivity(fixtureSnapshot) {
                assertTrue("Could not rotate the display", automation.setRotation(UiAutomation.ROTATION_FREEZE_0))
            }
            awaitOrientation(Configuration.ORIENTATION_PORTRAIT)
            attachToActivity()
            resizeHost(large)
            awaitLarge("180x110 dp after rotating back")
            capture("h04-host-portrait-180x110")
            resizeHost(compact)
            awaitCompact("260x80 dp after rotating back")
            capture("h05-host-portrait-260x80")
        } finally {
            automation.setRotation(UiAutomation.ROTATION_FREEZE_0)
            runCatching { host.stopListening() }
            runCatching { host.deleteAppWidgetId(widgetId) }
            onMain {
                (container?.parent as? ViewGroup)?.removeView(container)
                activity.finish()
            }
            TimeZone.setDefault(previousZone)
        }
    }

    /**
     * Runs [trigger] (a rotation or a recreation) and waits for the new activity instance, which shares
     * the same view model. The new instance restarts its own refresh loop on resume; it is stopped and
     * the fixture readings restored under the tab the user was on, without touching the scroll position.
     */
    private fun recreateActivity(fixtureSnapshot: BatterySnapshot, trigger: () -> Unit) {
        val monitor = runner.addMonitor(MainActivity::class.java.name, null, false)
        try {
            trigger()
            val next = monitor.waitForActivityWithTimeout(15_000L) as? MainActivity
            assertNotNull("The activity was not recreated", next)
            activity = next!!
        } finally {
            runner.removeMonitor(monitor)
        }
        // The new activity reads the battery once when it resumes. That read is started after the activity
        // is created, so the fixture is installed only once the activity has resumed: a read that begins
        // after the fixture would not be discarded as stale.
        await("The recreated activity did not resume", timeoutMs = 15_000L) {
            activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        }
        SystemClock.sleep(500L)
        idle()
        attach()
        applyFixture(states.value.copy(snapshot = fixtureSnapshot, loadFailed = false))
    }

    private fun awaitOrientation(orientation: Int) =
        await("The rotated activity is not in the requested orientation") {
            activity.resources.configuration.orientation == orientation
        }

    /** A restored scroll offset is the saved one, within the 2 px that rounding allows. */
    private fun restoresOffset(expected: Int, actual: Int): Boolean = abs(expected - actual) <= 2

    /**
     * Runs [block] on the main thread over every unmerged semantics node of the activity's Compose
     * roots. Unlike the accessibility tree this holds each Text's own layout and the real offset of
     * each scroll container, and it is read without any gesture.
     */
    private fun <T> readSemantics(block: (List<SemanticsNode>) -> T): T {
        var outcome: Result<T>? = null
        onMain {
            outcome = runCatching {
                val roots = ArrayList<ViewRootForTest>()
                fun collect(view: View) {
                    if (view is ViewRootForTest) roots.add(view)
                    if (view is ViewGroup) for (i in 0 until view.childCount) collect(view.getChildAt(i))
                }
                collect(activity.window.decorView)
                val all = ArrayList<SemanticsNode>()
                fun walk(node: SemanticsNode) {
                    all.add(node)
                    node.children.forEach { walk(it) }
                }
                roots.forEach { walk(it.semanticsOwner.unmergedRootSemanticsNode) }
                roots.firstOrNull()?.view?.getLocationOnScreen(composeOrigin)
                block(all)
            }
        }
        return requireNotNull(outcome) { "The main thread did not run the read" }.getOrThrow()
    }

    /** Where the Compose root's top left corner is on the screen, set by every [readSemantics]. */
    private val composeOrigin = IntArray(2)

    /**
     * Waits until the page has stopped moving: its scroll offset, read from the scroll container, is the
     * same on three reads 50 ms apart. A fling that is still running would otherwise move a text
     * between the moment the accessibility tree is read and the moment it is judged.
     */
    private fun settleScroll() {
        var last = -1
        var stable = 0
        val deadline = SystemClock.uptimeMillis() + 3_000L
        while (stable < 3 && SystemClock.uptimeMillis() < deadline) {
            val now = runCatching { scrollRead().value }.getOrDefault(-2)
            if (now == last) stable++ else { stable = 0; last = now }
            SystemClock.sleep(50L)
        }
    }

    private data class ScrollRead(val value: Int, val max: Int)

    /** The pixel offset and the largest offset of the page's vertical scroll container, read from it. */
    private fun scrollRead(): ScrollRead = readSemantics { all ->
        all.mapNotNull { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) }
            .map { ScrollRead(it.value().roundToInt(), it.maxValue().roundToInt()) }
            .maxByOrNull { it.max } ?: error("No vertical scroll container is composed")
    }

    /** Scrolls the page to exactly [target] px with the scroll container's own action and waits for it. */
    private fun scrollPageTo(target: Int) {
        val delta = target - scrollRead().value
        if (delta != 0) {
            val accepted = readSemantics { all ->
                val container = all
                    .filter { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null }
                    .maxByOrNull { requireNotNull(it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)).maxValue() }
                container?.config?.getOrNull(SemanticsActions.ScrollBy)?.action?.invoke(0f, delta.toFloat()) ?: false
            }
            assertTrue("The page does not accept a scroll by $delta px", accepted)
        }
        await("The page did not reach $target px: ${scrollRead()}") { abs(scrollRead().value - target) <= 1 }
        idle()
    }

    /**
     * Waits until the recreated page has been measured, which is when its scroll range is known: a
     * scroll state that has not been measured yet reports Int.MAX_VALUE as its largest offset.
     */
    private fun awaitPageLaidOut() =
        await("The page was not laid out after the activity was recreated") {
            runCatching { scrollRead().max in 1 until 1_000_000 }.getOrDefault(false)
        }

    /** How a text was laid out: the facts that tell a whole text from a shortened one. */
    private class LaidOut(
        val length: Int,
        val lines: Int,
        val ellipsized: List<Int>,
        val visibleEnd: Int,
        val overflowsHeight: Boolean,
    ) {
        /** Why the text is not drawn whole, or null when every character is drawn. */
        fun shortfall(): String? = when {
            ellipsized.isNotEmpty() -> "lines $ellipsized end in an ellipsis"
            overflowsHeight -> "the text overflows its height"
            visibleEnd != length -> "the last line ends at character $visibleEnd of $length"
            else -> null
        }
    }

    /** One Compose Text as laid out: its node in screen pixels (not cut by any parent) and its layout. */
    private class ComposeText(
        val bounds: RectF,
        val laidOut: LaidOut,
        val widthPx: Int,
        /** The largest vertical scroll container in screen pixels, read in the same pass. */
        val area: RectF?,
    )

    /** The one Compose Text whose text is exactly [text], or null when none or several are composed. */
    private fun composeText(text: String): ComposeText? = readSemantics { all ->
        val node = all.filter { it.config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text == text }
            .singleOrNull() ?: return@readSemantics null
        val results = ArrayList<TextLayoutResult>()
        node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
        val layout = results.firstOrNull() ?: return@readSemantics null
        // Root coordinates plus the root's place on the screen: every box comes from this one pass.
        val position = node.positionInRoot
        val left = position.x + composeOrigin[0]
        val top = position.y + composeOrigin[1]
        val container = all
            .filter { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null }
            .maxByOrNull { it.size.height }
        val last = layout.lineCount - 1
        ComposeText(
            bounds =RectF(left, top, left + node.size.width, top + node.size.height),
            area = container?.let {
                val origin = it.positionInRoot
                RectF(
                    origin.x + composeOrigin[0], origin.y + composeOrigin[1],
                    origin.x + composeOrigin[0] + it.size.width, origin.y + composeOrigin[1] + it.size.height,
                )
            },
            laidOut = LaidOut(
                length = text.length,
                lines = layout.lineCount,
                ellipsized = (0..last).filter { layout.isLineEllipsized(it) },
                visibleEnd = layout.getLineEnd(last, true),
                overflowsHeight = layout.didOverflowHeight,
            ),
            widthPx = layout.size.width,
        )
    }

    /** Every line of the Text [text] ends after a space or a hyphen, or at the end of the text. */
    private fun assertNoWordSplit(text: String) {
        val ends = readSemantics { all ->
            val node = all.single { it.config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text == text }
            val results = ArrayList<TextLayoutResult>()
            node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
            val layout = results.single()
            (0 until layout.lineCount - 1).map { layout.getLineEnd(it) }
        }
        for (end in ends) {
            assertTrue("'$text' is split inside a word at $end", text[end - 1].isWhitespace() || text[end - 1] == '-')
        }
    }

    /**
     * No line of [text] is punctuation alone: a lone full stop on its own line reads as a broken sentence (ru, 200 %).
     * The text is read from the unmerged tree; the read waits, up to ten seconds, until the screen has composed it.
     */
    private fun assertNoLonePunctuation(text: String) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (true) {
            val lines = readSemantics { all ->
                val node = all.firstOrNull { it.config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text == text }
                if (node == null) {
                    null
                } else {
                    val results = ArrayList<TextLayoutResult>()
                    node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
                    val layout = results.single()
                    (0 until layout.lineCount).map { text.substring(layout.getLineStart(it), layout.getLineEnd(it)) }
                }
            }
            if (lines != null) {
                for (line in lines) {
                    assertTrue("'$text' has a line of punctuation alone: '$line'", line.isBlank() || line.any { it.isLetterOrDigit() })
                }
                return
            }
            assertTrue("'$text' is not on the Settings screen", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(50L)
        }
    }

    /** The same text in the old two-line layout (maxLines 2, ellipsis at the end), or without that cap. */
    private fun staticLaidOut(text: String, paint: TextPaint, width: Int, maxLines: Int): LaidOut {
        val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setMaxLines(maxLines).setEllipsize(TextUtils.TruncateAt.END).build()
        val last = layout.lineCount - 1
        return LaidOut(
            length = text.length,
            lines = layout.lineCount,
            ellipsized = (0..last).filter { layout.getEllipsisCount(it) > 0 },
            visibleEnd = layout.getLineEnd(last) - layout.getEllipsisCount(last),
            overflowsHeight = false,
        )
    }

    /**
     * The hint of the Health estimate card is laid out in full: no line ends in an ellipsis and the
     * laid-out end of the last line is the end of the text, from the Compose layout itself, and every
     * character lies inside the scroll area. Where the card is too narrow for two lines
     * ([needsMoreThanTwoLines]) the layout must really use more, which is what the old two-line
     * ellipsis cut. The same check is run against that old layout to prove it fails there.
     */
    private fun assertHintDrawn(state: String, hint: String, needsMoreThanTwoLines: Boolean) {
        val shown = requireNotNull(composeText(hint)) { "$state: no single Text holds the hint '$hint'" }
        val laid = shown.laidOut
        assertNull("$state: the hint is not drawn whole (${laid.lines} lines, ${shown.widthPx} px wide)", laid.shortfall())
        val area = shown.area ?: RectF(requireNotNull(scrollViewport()))
        assertTrue(
            "$state: the hint is cut by the scroll area ${area.toShortString()}: text node ${shown.bounds.toShortString()}",
            shown.bounds.top >= area.top && shown.bounds.bottom <= area.bottom,
        )
        if (needsMoreThanTwoLines) {
            assertTrue("$state: the hint takes ${laid.lines} lines at ${shown.widthPx} px, so the old cap of two would not cut it", laid.lines > 2)
        }
        val words = hint.split(' ')
        if (words.size >= 3) {
            val paint = TextPaint().apply {
                textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11f, activity.resources.displayMetrics)
            }
            // Narrow enough that every word sits on its own line: three lines, so the cap of two cuts.
            val width = (words.maxOf { paint.measureText(it) } * 1.05f).toInt()
            val old = staticLaidOut(hint, paint, width, maxLines = 2)
            assertNotNull("$state: the check does not see the old two-line ellipsis (${old.lines} lines)", old.shortfall())
            val uncapped = staticLaidOut(hint, paint, width, maxLines = Int.MAX_VALUE)
            assertNull("$state: the check rejects the whole text: ${uncapped.shortfall()}", uncapped.shortfall())
        }
    }

    private fun scrollViewport(): Rect? =
        nodes().filter { it.isScrollable }.map(::bounds).maxByOrNull { it.height() }?.takeIf { it.height() >= 80 }

    /**
     * Scrolls to the top or the bottom of the current screen with the scroll container's own action,
     * so a later search starts from a known end instead of from wherever the last one stopped. A
     * screen without a scroll container is left as it is.
     */
    private fun scrollToEdge(top: Boolean) {
        idle()
        val read = runCatching { scrollRead() }.getOrNull() ?: return
        if (read.max >= 1_000_000) awaitPageLaidOut()
        val laidOut = scrollRead()
        scrollPageBy((if (top) -laidOut.value else laidOut.max - laidOut.value).toFloat())
    }

    /** Scrolls the page by [delta] px (positive: later content) with its own action and waits until it rests. */
    private fun scrollPageBy(delta: Float) {
        if (abs(delta) >= 0.5f) {
            val accepted = readSemantics { all ->
                val container = all
                    .filter { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null }
                    .maxByOrNull { it.size.height }
                container?.config?.getOrNull(SemanticsActions.ScrollBy)?.action?.invoke(0f, delta) ?: false
            }
            assertTrue("The page does not accept a scroll by $delta px", accepted)
        }
        idle()
        settleScroll()
    }

    /** Where an anchor is on the composed screen, read in one pass over the unmerged semantics. */
    private class Located(
        /** The anchor's own characters, or the node when the anchor is a description; in screen pixels. */
        val target: RectF,
        /** The largest vertical scroll container, or null on a screen that does not scroll. */
        val area: RectF?,
    )

    /**
     * Finds [text] among the composed Texts (or, with [asDescription] or when no Text holds it, the
     * content descriptions) and returns where its node is (unclipped, in screen pixels) with the
     * scroll area, from the same pass. The accessibility tree lags behind a
     * scroll; this does not, so it decides where the anchor is.
     */
    private fun locate(text: String, asDescription: Boolean, exact: Boolean): Located? = readSemantics { all ->
        fun matches(candidate: String) = if (exact) candidate == text else candidate.contains(text)
        val byText = if (asDescription) null else all.firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { matches(it.text) } == true
        }
        val node = byText ?: all.firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.ContentDescription)?.any { matches(it) } == true
        } ?: return@readSemantics null
        val position = node.positionInRoot
        val left = position.x + composeOrigin[0]
        val top = position.y + composeOrigin[1]
        val target = RectF(left, top, left + node.size.width, top + node.size.height)
        val container = all
            .filter { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null }
            .maxByOrNull { it.size.height }
        Located(
            target = target,
            area = container?.let {
                val origin = it.positionInRoot
                RectF(
                    origin.x + composeOrigin[0], origin.y + composeOrigin[1],
                    origin.x + composeOrigin[0] + it.size.width, origin.y + composeOrigin[1] + it.size.height,
                )
            },
        )
    }

    /**
     * The smallest node that satisfies [predicate] and holds the centre of the text [label]. Compose
     * exports text and state from separate nodes, so a control is found by where its text is, not by
     * expecting one node to carry both.
     */
    private fun control(
        label: String,
        exact: Boolean = false,
        predicate: (AccessibilityNodeInfo) -> Boolean,
    ): AccessibilityNodeInfo {
        val box = bounds(show(label, exact = exact))
        return nodes()
            .filter { it.isVisibleToUser && predicate(it) && bounds(it).contains(box.centerX(), box.centerY()) }
            .minByOrNull { bounds(it).width().toLong() * bounds(it).height() }
            ?: error("No control holds '$label' at ${box.flattenToString()}")
    }

    /** Scrolls until [label] and [hint] of one metric card are both whole on screen. */
    private fun showCard(label: String, hint: String) {
        scrollToEdge(top = true)
        show(label, scroll = true)
        show(hint, scroll = true)
        show(label)
    }

    /**
     * The texts of the metric card that holds [label]: the label's own text when the card is exported
     * as one node, otherwise the texts below the nearest ancestor that holds a title, value and hint.
     */
    private fun cardTexts(label: String): List<String> {
        val labelNode = findNow(label) ?: error("Not visible: $label")
        if ((labelNode.text?.length ?: 0) > label.length) return listOf(labelNode.text.toString())
        var node: AccessibilityNodeInfo? = labelNode
        while (node != null) {
            val texts = textsUnder(node)
            if (texts.size >= 3) return texts
            node = node.parent
        }
        error("No card around '$label'")
    }

    private fun textsUnder(node: AccessibilityNodeInfo): List<String> = buildList {
        fun visit(current: AccessibilityNodeInfo) {
            (current.text ?: current.contentDescription)?.let { add(it.toString()) }
            for (i in 0 until current.childCount) current.getChild(i)?.let(::visit)
        }
        visit(node)
    }

    /**
     * The three tick labels (top to bottom) are centred on the plot's grid lines: its top edge, its
     * middle and its bottom edge. A label squeezed inside the plot's height misses them by half a line.
     */
    private fun assertTicksOnGrid(chart: AccessibilityNodeInfo, ticks: List<String>) {
        val plot = bounds(chart)
        val lines = listOf(plot.top, plot.top + plot.height() / 2, plot.bottom)
        ticks.forEachIndexed { index, tick ->
            val node = findNow(tick, exact = true) ?: error("Tick '$tick' is not visible")
            val centre = bounds(node).centerY()
            assertTrue(
                "Tick '$tick' is centred at $centre but its grid line is at ${lines[index]}",
                abs(centre - lines[index]) <= 3,
            )
        }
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
            // The view model survives rotation; keep the real source from the first attachment.
            if (!::defaultSource.isInitialized) defaultSource = model.snapshotSource
        }
    }

    /**
     * Installs [state] after proving that reads begun before it cannot replace its readings. Two
     * reads are begun while the old state is current, one that will succeed with different data and
     * one that will fail, each held back until the fixture is in place and then released. The method
     * waits for each to finish (a read that finishes clears `isRefreshing`) and only then checks that
     * the fixture is the same instance and that no failure was reported.
     */
    private fun applyFixture(state: VoltraUiState) {
        val installed = requireNotNull(state.snapshot)
        settleStaleRead(state, installed.copy(retentionDays = installed.retentionDays + 1))
        settleStaleRead(state, null)
        idle()
    }

    /** A stale read yields [stale], or fails when [stale] is null. */
    private fun settleStaleRead(state: VoltraUiState, stale: BatterySnapshot?) {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        onMain {
            active.value = false
            model.snapshotSource = {
                started.countDown()
                check(release.await(10, TimeUnit.SECONDS)) { "The controlled read was never released" }
                stale ?: throw IOException("Controlled stale failure")
            }
            // Each refresh captures its source and revision here, before the fixture exists.
            model.refresh(userInitiated = true)
            model.snapshotSource = defaultSource
            revision.incrementAndGet()
            states.value = state.copy(isRefreshing = true)
        }
        assertTrue("The controlled read did not start", started.await(5, TimeUnit.SECONDS))
        release.countDown()
        await("The stale read did not finish") { !states.value.isRefreshing }
        assertSame("A stale read replaced the fixture readings", state.snapshot, states.value.snapshot)
        assertFalse("A stale read reported a load failure", states.value.loadFailed)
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

    /**
     * [currentsMa] replaces the three sample currents (oldest, start, end) in milliamps. [charges] adds
     * two charging sessions whose charge counters give two valid capacity estimates (3800 and 3750
     * mAh), which the Health capacity chart needs before it is drawn.
     */
    private fun fixture(
        currentsMa: Triple<Int, Int, Int>? = null,
        capacityMah: Int? = 3888,
        charges: Boolean = false,
    ): BatterySnapshot {
        val start = sample(NOW - 30 * 60_000L, 84, 32f, currentsMa?.second?.times(1000) ?: -420_000)
        val end = sample(NOW - 5 * 60_000L, 82, 33f, currentsMa?.third?.times(1000) ?: -420_000)
        val oldest = sample(NOW - 24 * 60 * 60_000L + 5_000L, 92, 23f, currentsMa?.first?.times(1000) ?: -420_000)
        val sessions = listOf(BatterySession(start, end, charging = false, sampleCount = 2, peakTemperature = 33f)) +
            (if (charges) chargingSessions() else emptyList())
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
                qualifyingCharges = sessions.count { it.capacity != null },
            ),
            observations = listOf(oldest, start, end),
            sessions = sessions,
            retentionDays = 30,
        )
    }

    /** 20% to 60% on 1520 mAh of charge counter is 3800 mAh; 25% to 85% on 2250 mAh is 3750 mAh. */
    private fun chargingSessions() = listOf(
        BatterySession(
            sample(NOW - 5 * 3_600_000L, 20, 25f, counter = 2_000_000),
            sample(NOW - 4 * 3_600_000L, 60, 30f, counter = 3_520_000),
            charging = true, sampleCount = 12, peakTemperature = 30f,
        ),
        BatterySession(
            sample(NOW - 3 * 3_600_000L, 25, 25f, counter = 1_500_000),
            sample(NOW - 2 * 3_600_000L, 85, 31f, counter = 3_750_000),
            charging = true, sampleCount = 12, peakTemperature = 31f,
        ),
    )

    private fun sample(
        time: Long,
        level: Int,
        temp: Float,
        currentMicroamps: Int = -420_000,
        counter: Int = 3_000_000,
    ) = Observation(
        time = time, level = level, plugged = false, charging = false, counter = counter,
        temperature = temp, screenOn = true, plugType = 0, currentMicroamps = currentMicroamps, voltageMv = 4100,
    )

    private fun select(destination: NavDestination) {
        onMain { states.value = states.value.copy(selectedTab = destination) }
        idle()
    }

    /**
     * A threshold slider as the accessibility tree exports it: one SeekBar that carries the name (its content
     * description), the value (its state description), the range and the set-progress action. No second node repeats
     * the name over it.
     */
    private fun checkSlider(name: String, labelId: Int, before: String, progress: Float, after: String) {
        val label = activity.getString(labelId)
        show(label, scroll = true, asDescription = true)
        /** The one visible node with the slider's name, from one fresh read of the tree; null while it is missing. */
        fun seekBar(): AccessibilityNodeInfo? =
            nodes().filter { it.isVisibleToUser && it.contentDescription?.toString() == label }.singleOrNull()
        val named = nodes().filter { it.isVisibleToUser && it.contentDescription?.toString() == label }
        assertEquals("Nodes named '$label': ${named.map { it.className }}", 1, named.size)
        val slider = named.single()
        assertEquals("android.widget.SeekBar", slider.className.toString())
        assertEquals("Nodes under the slider '$label'", 0, slider.childCount)
        assertEquals("State of the SeekBar '$label'", before, slider.stateDescription?.toString())
        assertNotNull("The SeekBar '$label' has no range", slider.rangeInfo)
        capture(name)
        // The action is posted to the main thread and answers at once. One action is sent and the value
        // the slider's own semantics report is awaited; the accessibility tree is not asked for it, because
        // on a large window the exported tree was seen to keep the old value for 15 s while the app state
        // and the semantics already held the new one.
        val accepted = slider.performAction(
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id,
            Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, progress) },
        )
        fun semanticsState(): String? = readSemantics { all ->
            all.firstOrNull { node ->
                node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true &&
                    node.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) != null
            }?.config?.getOrNull(SemanticsProperties.StateDescription)
        }
        var reported: String? = null
        val actedAt = SystemClock.uptimeMillis()
        val settled = runCatching {
            await("", timeoutMs = 15_000L) {
                reported = semanticsState()
                reported == after
            }
        }.isSuccess
        slow("slider '$label' reporting $after after the action", actedAt)
        if (!settled) runCatching { save("failure-slider", requireNotNull(automation.takeScreenshot())) }
        assertTrue(
            "The slider '$label' reports '$reported' instead of '$after' 15 s after the set-progress action " +
                "(accepted: $accepted, accessibility tree: '${seekBar()?.stateDescription}', the app state holds " +
                "${states.value.chargeAlertThreshold}%, ${states.value.tempAlertThreshold}, ${states.value.lowAlertThreshold}%)",
            settled,
        )
    }

    private fun captureAfter(
        name: String,
        text: String,
        scroll: Boolean = false,
        exact: Boolean = false,
    ) {
        show(text, scroll, exact = exact)
        capture(name)
    }

    /**
     * Brings [text] wholly into view and returns its accessibility node. Where the anchor is, and whether
     * its characters lie inside the scroll area, is read from the composed screen ([locate]); with [scroll]
     * the page is moved with its own scroll action until they do, so no gesture and no stale accessibility
     * bounds decide it. The node that is returned is one that has caught up with that position.
     */
    private fun show(
        text: String,
        scroll: Boolean = false,
        asDescription: Boolean = false,
        exact: Boolean = false,
    ): AccessibilityNodeInfo {
        val started = SystemClock.uptimeMillis()
        var diagnosis = "no composed text or description holds it"
        repeat(if (scroll) 12 else 5) { attempt ->
            idle()
            settleScroll()
            val spot = locate(text, asDescription, exact)
            if (spot != null) {
                val area = spot.area
                if (area == null || (spot.target.top >= area.top && spot.target.bottom <= area.bottom)) {
                    val node = awaitAccessibilityNode(text, asDescription, exact, spot.target)
                    if (node != null) {
                        slow("show '$text' (attempt ${attempt + 1})", started)
                        return node
                    }
                    diagnosis = "the accessibility tree has no node around ${spot.target.toShortString()}"
                } else {
                    diagnosis = "${spot.target.toShortString()} lies outside the scroll area ${area.toShortString()}, " +
                        "scroll ${runCatching { scrollRead() }.getOrNull()}"
                    if (scroll) scrollPageBy(spot.target.centerY() - area.centerY())
                }
            }
        }
        // Keep what was on screen, as a frame and as text, so that the failure can be read from the artifact.
        runCatching { save("failure-${text.filter { it.isLetterOrDigit() }.take(24)}", requireNotNull(automation.takeScreenshot())) }
        val onScreen = runCatching {
            nodes().filter { it.isVisibleToUser }
                .mapNotNull { (it.text ?: it.contentDescription)?.toString()?.take(60)?.let { label -> "$label ${bounds(it).flattenToString()}" } }
                .take(40)
        }.getOrNull()
        error("Could not show full anchor: $text ($diagnosis); on screen: $onScreen")
    }

    /**
     * The accessibility node that holds [text] and whose bounds have caught up with [target]: it spans
     * the target's height and overlaps it across (the page scrolls vertically, and that is where the
     * accessibility tree lags).
     */
    private fun awaitAccessibilityNode(text: String, asDescription: Boolean, exact: Boolean, target: RectF): AccessibilityNodeInfo? {
        val deadline = SystemClock.uptimeMillis() + 10_000L
        while (true) {
            val node = nodes().filter { it.isVisibleToUser }.firstOrNull { candidate ->
                val label = if (asDescription) candidate.contentDescription else candidate.text ?: candidate.contentDescription
                val box = bounds(candidate)
                label != null && (if (exact) label.toString() == text else label.contains(text)) &&
                    box.top <= target.top + 2 && box.bottom >= target.bottom - 2 &&
                    box.left < target.right && box.right > target.left
            }
            if (node != null) return node
            if (SystemClock.uptimeMillis() > deadline) return null
            SystemClock.sleep(100L)
            idle()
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

    /**
     * Every node of the active window, read afresh. The client side of the accessibility connection
     * caches nodes, and after a scroll it was seen to return some nodes at their old positions and with
     * their old text beside others at their new ones (the Settings page at 720x960), so the cache is
     * cleared before each read. The call may not exist on an older platform; then the cache stays.
     */
    private fun nodes(): List<AccessibilityNodeInfo> = buildList {
        runCatching { automation.clearCache() }
        fun visit(node: AccessibilityNodeInfo) {
            add(node)
            for (i in 0 until node.childCount) node.getChild(i)?.let(::visit)
        }
        automation.rootInActiveWindow?.let(::visit)
    }

    private fun bounds(node: AccessibilityNodeInfo) = Rect().apply(node::getBoundsInScreen)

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

    /**
     * The window background of a theme, the one shared value for the hosted screens and the widget frames: Ember Glow,
     * mirrors VoltraDarkColorScheme and VoltraLightColorScheme.
     */
    private fun themeBackground(dark: Boolean): Int = if (dark) 0xff0C1304.toInt() else 0xffF7F9EA.toInt()

    private fun drawWidgetFrames(reading: Reading, dark: Boolean) = onMain {
        val background = themeBackground(dark)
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
                canvas.drawColor(background)
                view.draw(canvas)
                // The card is rounded, so each corner of the frame must show the window background, not the card.
                for ((x, y) in listOf(0 to 0, width - 1 to 0, 0 to height - 1, width - 1 to height - 1)) {
                    val pixel = bitmap.getPixel(x, y)
                    check(pixel == background) {
                        "widget-$surface-${width}x$height corner ($x, $y) is ${Integer.toHexString(pixel)}, not ${Integer.toHexString(background)}"
                    }
                }
                save("widget-$surface-${width}x$height", bitmap)
            }
        }
    }

    private fun capture(name: String) {
        val started = SystemClock.uptimeMillis()
        idle()
        save(name, requireNotNull(automation.takeScreenshot()))
        slow("capture $name", started)
    }

    /** Sends a line to the output of `am instrument`, which the script keeps even if the run is cut short. */
    private fun trace(message: String) {
        runner.sendStatus(0, Bundle().apply { putString(Instrumentation.REPORT_KEY_STREAMRESULT, "$message\n") })
    }

    /** Reports a step that took more than a second and a half since [since]. */
    private fun slow(what: String, since: Long) {
        val ms = SystemClock.uptimeMillis() - since
        if (ms > 1_500L) trace("slow: $what took $ms ms")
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

    /** What a hosted widget shows: its card size and its detail line as laid out. */
    private class HostedDetail(
        val text: String,
        val lines: Int,
        val ellipsized: Boolean,
        val clipped: Boolean,
        val widthDp: Float,
        val heightDp: Float,
    )

    private companion object {
        const val NOW = 1_800_000_000_000L
        const val HOST_ID = 0x564F
    }
}

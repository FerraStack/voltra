package dev.voltra

import android.accessibilityservice.AccessibilityService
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
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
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
        // The failure is configured before the activity, and so its view model, exists: the refresh
        // that the view model's constructor starts is the first read, and it is the one that fails.
        val reads = AtomicInteger()
        defaultSource = { BatteryRepository.getInstance(target).snapshot() }
        VoltraViewModel.startupSource = {
            reads.incrementAndGet()
            throw IOException("Controlled first read failure")
        }
        try {
            activity = runner.startActivitySync(
                Intent(target, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            ) as MainActivity
        } finally {
            VoltraViewModel.startupSource = null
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
            await("The view model's first read did not fail") { states.value.loadFailed }
            assertNull("A failed first read left a snapshot", states.value.snapshot)
            assertTrue("The first read never ran", reads.get() >= 1)
            captureAfter("p00-retry-failed", loadFailed)
            val readsBeforeRetry = reads.get()
            tapText(retry, exact = true)
            await("The retry did not read again") { reads.get() > readsBeforeRetry && !states.value.isRefreshing }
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
            val rowBounds = bounds(row)
            capture("p03-switch-before")
            tap(rowBounds.centerX(), rowBounds.centerY())
            await("The switch row did not toggle from its title") {
                runCatching { control(switchTitle) { it.isCheckable }.isChecked != wasChecked }.getOrDefault(false)
            }
            capture("p04-switch-after")
            tap(rowBounds.centerX(), rowBounds.centerY())
            await("The switch row did not toggle back") {
                runCatching { control(switchTitle) { it.isCheckable }.isChecked == wasChecked }.getOrDefault(false)
            }

            // Export and clear buttons keep equal heights with whole labels.
            scrollToEdge(top = false)
            show(exportLabel, scroll = true, exact = true)
            show(clearLabel, scroll = true, exact = true)
            val exportButton = control(exportLabel, exact = true) { it.isClickable && !it.isCheckable }
            val clearButton = control(clearLabel, exact = true) { it.isClickable && !it.isCheckable }
            assertTrue(
                "Export and clear buttons differ in height: ${bounds(exportButton).height()} vs ${bounds(clearButton).height()}",
                abs(bounds(exportButton).height() - bounds(clearButton).height()) <= 1,
            )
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
            assertWhole(show(currentTicks[0], exact = true), 10f, bold = false)
            assertWhole(show(currentTicks[2], exact = true), 10f, bold = false)
            assertTicksOnGrid(show(currentChart, asDescription = true), currentTicks)
            capture("p07-history-current-ticks")

            // Health shows the capacity result as an estimate, known and unavailable.
            val measured = if (russian) "Измерено" else "Measured"
            val estimateLabel = activity.getString(R.string.metric_capacity_estimate)
            val estimateHint = activity.getString(R.string.metric_capacity_hint)
            applyFixture(fixtureState(dark, fixture()))
            select(NavDestination.HEALTH)
            showCard(estimateLabel, estimateHint)
            val known = cardTexts(estimateLabel)
            assertTrue(known.toString(), known.any { it.contains(activity.getString(R.string.format_mah, 3888)) })
            assertTrue(known.toString(), known.any { it.contains(estimateHint) })
            assertTrue("An estimate is still labelled as measured", findNow(measured) == null)
            findNow(estimateHint, exact = true)?.let { assertWhole(it, 11f, bold = false) }
            capture("p08-health-estimate-known")
            applyFixture(fixtureState(dark, fixture(capacityMah = null)))
            select(NavDestination.HEALTH)
            showCard(estimateLabel, estimateHint)
            val unknown = cardTexts(estimateLabel)
            assertTrue(unknown.toString(), unknown.any { it.contains(activity.getString(R.string.placeholder_dash)) })
            assertTrue(unknown.toString(), unknown.any { it.contains(estimateHint) })
            assertTrue("An estimate is still labelled as measured", findNow(measured) == null)
            findNow(estimateHint, exact = true)?.let { assertWhole(it, 11f, bold = false) }
            capture("p09-health-estimate-unavailable")

            // Recreate the open activity at the same size: Compose restores the scroll as a pixel
            // offset, so with an unchanged layout the section the user was reading must be exactly
            // where it was. A reset to the top and any other offset, nonzero or not, both fail.
            applyFixture(fixtureState(dark, fixtureSnapshot))
            select(NavDestination.SETTINGS)
            scrollToEdge(top = true)
            val anchor = activity.getString(R.string.settings_group_history).uppercase()
            val anchorBefore = bounds(show(anchor, scroll = true, exact = true)).top
            assertTrue("Precondition: Settings is scrolled away from the top", scrolledFromTop())
            capture("p10-anchor-before-recreate")
            recreateActivity(fixtureSnapshot) { onMain { activity.recreate() } }
            // Before any scroll: the same tab, the same anchor at the same place.
            assertEquals(NavDestination.SETTINGS, states.value.selectedTab)
            val anchorNode = findNow(anchor, exact = true) ?: error("Anchor '$anchor' is gone after recreation")
            val anchorAfter = bounds(anchorNode).top
            assertTrue(
                "Settings scroll was not restored: anchor '$anchor' moved from $anchorBefore to $anchorAfter",
                abs(anchorBefore - anchorAfter) <= 2,
            )
            capture("p11-anchor-after-recreate")

            // Rotate the open activity: the view model survives, and so do the tab and a nonzero scroll.
            // The layout changes size, so a pixel offset points at other content and no anchor is
            // promised; what must not happen is a reset to the top or to another tab.
            val firstSection = activity.getString(R.string.settings_group_battery).uppercase()
            scrollToEdge(top = false)
            show(clearLabel, scroll = true, exact = true)
            assertFalse("Precondition: the first section is scrolled out", isShown(firstSection, exact = true))
            recreateActivity(fixtureSnapshot) {
                assertTrue("Could not rotate the display", automation.setRotation(UiAutomation.ROTATION_FREEZE_90))
            }
            awaitOrientation(Configuration.ORIENTATION_LANDSCAPE)
            assertEquals(NavDestination.SETTINGS, states.value.selectedTab)
            assertTrue("Rotation to landscape reset Settings to the top", scrolledFromTop())
            assertFalse("Rotation to landscape reset Settings to the top", isShown(firstSection, exact = true))
            capture("p12-rotated-landscape")
            scrollToEdge(top = false)
            assertFalse("Precondition: the first section is scrolled out", isShown(firstSection, exact = true))
            recreateActivity(fixtureSnapshot) {
                assertTrue("Could not rotate the display", automation.setRotation(UiAutomation.ROTATION_FREEZE_0))
            }
            awaitOrientation(Configuration.ORIENTATION_PORTRAIT)
            assertEquals(NavDestination.SETTINGS, states.value.selectedTab)
            assertTrue("Rotation to portrait reset Settings to the top", scrolledFromTop())
            capture("p13-rotated-portrait")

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
            for (tick in capacityTicks) show(tick, exact = true)
            assertTicksOnGrid(show(capacityChart, asDescription = true), capacityTicks)
            capture("p14-health-capacity-chart")
        } finally {
            automation.setRotation(UiAutomation.ROTATION_FREEZE_0)
            onMain { activity.finish() }
            TimeZone.setDefault(previousZone)
        }
    }

    /**
     * The live widget in a real [AppWidgetHostView]. One instance reports two launcher configurations,
     * 180x110 dp and 260x80 dp, through the host's own size API, and the views the provider submitted
     * through the production [BatteryWidget.update] path are what the host selects from. The host view is
     * resized between the two and the device is rotated; the 180x110 area must show the temperature and
     * the health estimate, and the 260x80 area must show the compact line without them. Needs the bind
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
                "The app may not bind its own widget (the script grants it with cmd appwidget grantbind)",
                manager.bindAppWidgetIdIfAllowed(widgetId, provider),
            )
            host.startListening()
            val hostView = host.createView(target, widgetId, requireNotNull(manager.getAppWidgetInfo(widgetId)))
            val large = SizeF(180f, 110f)
            val compact = SizeF(260f, 80f)
            val density = activity.resources.displayMetrics.density
            val frame = FrameLayout(target).apply {
                setBackgroundColor(if (dark) 0xff101713.toInt() else 0xfff4f7f3.toInt())
                addView(hostView, FrameLayout.LayoutParams(1, 1, Gravity.CENTER))
            }
            container = frame
            fun resizeHost(size: SizeF) = onMain {
                hostView.layoutParams = FrameLayout.LayoutParams(
                    (size.width * density).toInt(), (size.height * density).toInt(), Gravity.CENTER,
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
            // The host reports both configurations of the one instance, as a launcher does per orientation.
            onMain { hostView.updateAppWidgetSize(Bundle(), listOf(large, compact)) }
            val reported = manager.getAppWidgetOptions(widgetId)
                .getParcelableArrayList<SizeF>(AppWidgetManager.OPTION_APPWIDGET_SIZES)
            assertEquals("The host sizes did not reach the widget options: $reported", 2, reported?.size)

            val temperature = target.getString(
                R.string.widget_temp_label, AppPreferences.temperatureUnit(target).format(target, requireNotNull(reading.temperature)),
            )
            val health = target.getString(R.string.widget_health_label, 94)
            fun hostedDetail(): String? {
                var text: String? = null
                onMain { text = hostView.findViewById<TextView>(R.id.widget_detail)?.text?.toString() }
                return text
            }
            // Each poll submits the fixture through the production path, so a refresh that the system
            // started with the emulator's own reading cannot leave the host on other data.
            fun awaitDetail(message: String, expectDetail: Boolean) = await(message, timeoutMs = 20_000L) {
                BatteryWidget.update(target, reading) { 94 }
                val text = hostedDetail()
                text != null && (text.contains(temperature) && text.contains(health)) == expectDetail &&
                    (expectDetail || !(text.contains(temperature) || text.contains(health)))
            }

            awaitDetail("The 180x110 dp area lost the temperature or the health estimate", expectDetail = true)
            capture("h00-host-180x110")
            resizeHost(compact)
            awaitDetail("The 260x80 dp area did not switch to the compact line after the resize", expectDetail = false)
            capture("h01-host-resized-260x80")

            // Rotation: the new activity hosts the same view, still with both configurations reported.
            recreateActivity(fixtureSnapshot) {
                assertTrue("Could not rotate the display", automation.setRotation(UiAutomation.ROTATION_FREEZE_90))
            }
            awaitOrientation(Configuration.ORIENTATION_LANDSCAPE)
            attachToActivity()
            resizeHost(compact)
            awaitDetail("The compact configuration lost its compact line after rotation", expectDetail = false)
            resizeHost(large)
            awaitDetail("The 180x110 dp area lost the temperature or the health estimate after rotation", expectDetail = true)
            capture("h02-host-rotated-landscape")
            recreateActivity(fixtureSnapshot) {
                assertTrue("Could not rotate the display", automation.setRotation(UiAutomation.ROTATION_FREEZE_0))
            }
            awaitOrientation(Configuration.ORIENTATION_PORTRAIT)
            attachToActivity()
            resizeHost(large)
            awaitDetail("The 180x110 dp area lost the temperature or the health estimate after rotating back", expectDetail = true)
            resizeHost(compact)
            awaitDetail("The 260x80 dp area did not switch to the compact line after rotating back", expectDetail = false)
            capture("h03-host-rotated-back")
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
        idle()
        attach()
        applyFixture(states.value.copy(snapshot = fixtureSnapshot, loadFailed = false))
    }

    private fun awaitOrientation(orientation: Int) =
        await("The rotated activity is not in the requested orientation") {
            activity.resources.configuration.orientation == orientation
        }

    /**
     * True when the scroll area can scroll back up, which is when its offset is not zero. Compose
     * offers the backward action only then.
     */
    private fun scrolledFromTop(): Boolean {
        val area = nodes().filter { it.isScrollable }.maxByOrNull { bounds(it).height() } ?: error("No scroll area")
        return area.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD }
    }

    private fun scrollViewport(): Rect? =
        nodes().filter { it.isScrollable }.map(::bounds).maxByOrNull { it.height() }?.takeIf { it.height() >= 80 }

    /**
     * Scrolls to the top or the bottom of the current screen by swiping until what is on screen stops
     * changing, so a later search starts from a known end instead of from wherever the last one stopped.
     */
    private fun scrollToEdge(top: Boolean) {
        var previous = ""
        repeat(16) {
            idle()
            val viewport = scrollViewport() ?: return
            val signature = nodes().filter { it.isVisibleToUser }
                .joinToString("|") { "${bounds(it).flattenToString()}${it.text ?: it.contentDescription}" }
            if (signature == previous) return
            previous = signature
            swipe(viewport, up = top, smallStep = false)
        }
        idle()
    }

    /** True when the text is at least partly inside the scroll viewport, without scrolling. */
    private fun isShown(text: String, exact: Boolean = false): Boolean {
        val all = nodes()
        val match = find(all, text, asDescription = false, exact = exact) ?: return false
        val viewport = all.filter { it.isScrollable }.map(::bounds).maxByOrNull { it.height() } ?: return true
        return Rect.intersects(viewport, bounds(match))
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
            sessions = listOf(BatterySession(start, end, charging = false, sampleCount = 2, peakTemperature = 33f)) +
                (if (charges) chargingSessions() else emptyList()),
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
        const val HOST_ID = 0x564F
    }
}

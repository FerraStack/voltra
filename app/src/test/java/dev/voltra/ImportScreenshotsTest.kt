package dev.voltra

import android.content.Intent
import android.os.BatteryManager
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ActivityScenario
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.voltra.ui.Formatters
import dev.voltra.ui.ImportDialogs
import dev.voltra.ui.NavDestination
import dev.voltra.ui.PageAboveSnackbar
import dev.voltra.ui.VoltraNavigationBar
import dev.voltra.ui.VoltraUiState
import dev.voltra.ui.importErrorText
import dev.voltra.ui.importRefusedText
import dev.voltra.ui.importSummaryText
import dev.voltra.ui.screens.HealthScreen
import dev.voltra.ui.theme.VoltraTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.Locale
import java.util.TimeZone

/**
 * Renders the Appearance and History & Data sections (idle, while a picked file is being read, and while the import
 * commits) and the import preview (backup and plain CSV) to PNG files, so a reviewer can look at them. It runs only when CI passes `-Pvoltra.screenshotDir=<dir>` (see app/build.gradle.kts); an ordinary test run
 * skips it and writes nothing.
 *
 * Each case is one (language, theme, font scale) on a phone-sized screen (411 x 891 dp). The language, night mode and
 * font scale are set on the Robolectric device before the activity starts, so every window (dialogs included) uses
 * them; the text and the dates come from the app's own resources and formatters. Only the numbers in the preview are
 * made up.
 *
 * A dialog body scrolls, so one frame shows only part of it. Every dialog is captured page by page until the end, and
 * the test fails unless every line of the body was shown whole in at least one page. A page stops on a line boundary
 * (the first line that did not fit whole becomes the top of the next page), and a frame is only written when no line
 * is cut at its top edge: the only cut a written frame can show is the next line starting at the bottom edge, which is
 * what tells a reader the body continues. The end of the body cannot always stop on a boundary (the scroll range ends
 * where the content ends), so that last position is checked for line coverage but not written as a frame; the same
 * dialogs are captured whole, with no scrolling and no cut line, on a screen tall enough for them. The result and error
 * messages the import shows are captured in the app's own chrome (Scaffold, navigation bar and the page that ends
 * above the snackbar), and the Health screen and the home-screen widget after an import from a real repository. The
 * theme chips are checked to lie inside the screen.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class ImportScreenshotsTest(
    private val language: String,
    private val dark: Boolean,
    private val fontScale: Float,
) {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private enum class Screen { SETTINGS, READING, COMMITTING, PREVIEW, LEGACY }

    private val now = 1_796_000_000_000L
    private var previousLocale: Locale? = null
    private var previousZone: TimeZone? = null
    private var scenario: ActivityScenario<ComponentActivity>? = null
    private lateinit var directory: File
    private lateinit var suffix: String

    @Before
    fun setUp() {
        val target = System.getProperty("voltra.screenshotDir")
        assumeTrue("screenshots are only rendered when CI sets voltra.screenshotDir", target != null)
        directory = File(requireNotNull(target)).also { it.mkdirs() }
        previousLocale = Locale.getDefault()
        previousZone = TimeZone.getDefault()
        RuntimeEnvironment.setQualifiers("+$language-${if (dark) "night" else "notnight"}")
        RuntimeEnvironment.setFontScale(fontScale)
        Locale.setDefault(Locale.forLanguageTag(language))
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        suffix = "$language-${if (dark) "dark" else "light"}-font${(fontScale * 100).toInt()}"
    }

    /** Starts the activity; [tallDp] makes the screen that high (for the frames that show a whole dialog). */
    private fun launch(tallDp: Int? = null) {
        if (tallDp != null) RuntimeEnvironment.setQualifiers("+h${tallDp}dp")
        scenario = ActivityScenario.launch(ComponentActivity::class.java)
    }

    @After
    fun tearDown() {
        scenario?.close()
        previousLocale?.let { Locale.setDefault(it) }
        previousZone?.let { TimeZone.setDefault(it) }
    }

    private fun string(id: Int, vararg args: Any): String = RuntimeEnvironment.getApplication().getString(id, *args)

    private fun frame(name: String) {
        composeRule.waitForIdle()
        // The clock is paused in tests; let the progress indicator draw before the frame is taken.
        composeRule.mainClock.advanceTimeBy(700)
        composeRule.waitForIdle()
        captureScreenRoboImage(File(directory, "$name-$suffix.png").path)
    }

    /**
     * Captures the scrolling body of the dialog whose first line is [firstLine], page by page, and fails unless each of
     * its lines was inside the visible part of the body, whole, in at least one page. A page stops on a line boundary:
     * the next page starts at the first line that did not fit whole. A position where a line is cut at the top edge (the
     * scroll limit, when the rest of the body is shorter than a page) counts towards coverage but is not written as a
     * frame. Returns the number of frames written.
     */
    private fun capturePages(name: String, firstLine: String): Int {
        val body = hasScrollAction() and hasAnyDescendant(hasText(firstLine, substring = true))
        val scroller = composeRule.onNode(body)
        val lines = scroller.fetchSemanticsNode().children.size
        assertTrue("$name has body lines", lines >= 2)
        val seen = HashSet<Int>()
        var position = 0
        var written = 0
        while (true) {
            composeRule.waitForIdle()
            val node = scroller.fetchSemanticsNode()
            val top = node.positionInRoot.y
            val bottom = top + node.size.height
            var cutAtTop = false
            var firstCutAtBottom: Int? = null
            node.children.forEachIndexed { index, child ->
                val childTop = child.positionInRoot.y
                val childBottom = childTop + child.size.height
                val visible = childBottom > top + 1f && childTop < bottom - 1f
                when {
                    childTop >= top - 1f && childBottom <= bottom + 1f -> seen.add(index)
                    visible && childTop < top - 1f -> cutAtTop = true
                    visible && firstCutAtBottom == null -> firstCutAtBottom = index
                }
            }
            position++
            if (!cutAtTop) {
                written++
                frame("$name-page$written")
            }
            val range = node.config[SemanticsProperties.VerticalScrollAxisRange]
            if (range.value() >= range.maxValue() - 1f) break
            assertTrue("$name needs at most 12 pages", position < 12)
            val toNextLine = firstCutAtBottom?.let { node.children[it].positionInRoot.y - top } ?: 0f
            // A line taller than the body cannot start a page of its own: move by most of a page instead.
            val step = if (toNextLine >= 1f) toNextLine else node.size.height * 0.7f
            scroller.performSemanticsAction(SemanticsActions.ScrollBy) { it.invoke(0f, step) }
        }
        assertEquals("every line of $name was shown whole in some page ($position positions)", lines, seen.size)
        assertTrue("$name wrote at least its first page", written >= 1)
        return written
    }

    /** Captures the whole body of the dialog whose first line is [firstLine] in one frame: nothing scrolls, nothing is cut. */
    private fun captureWhole(name: String, firstLine: String) {
        val body = hasScrollAction() and hasAnyDescendant(hasText(firstLine, substring = true))
        val scroller = composeRule.onNode(body)
        composeRule.waitForIdle()
        val node = scroller.fetchSemanticsNode()
        val top = node.positionInRoot.y
        val bottom = top + node.size.height
        val range = node.config[SemanticsProperties.VerticalScrollAxisRange]
        assertTrue("$name does not scroll on a tall screen (range ${range.maxValue()})", range.maxValue() <= 1f)
        node.children.forEachIndexed { index, child ->
            assertTrue(
                "$name line $index lies whole inside the body",
                child.positionInRoot.y >= top - 1f && child.positionInRoot.y + child.size.height <= bottom + 1f,
            )
        }
        frame("$name-whole")
    }

    @Test
    fun capturesTheHistoryAndImportScreens() {
        launch()
        val full = sampleImportPreview(now)
        val legacy = sampleImportPreview(now, legacy = true)
        var screen by mutableStateOf(Screen.SETTINGS)

        scenario!!.onActivity { activity ->
            activity.setContent {
                VoltraTheme(darkTheme = dark) {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                        SettingsScreenForTest(
                            state = VoltraUiState(
                                importReading = screen == Screen.READING,
                                importBusy = screen == Screen.COMMITTING,
                            ),
                        )
                        when (screen) {
                            Screen.PREVIEW, Screen.LEGACY -> ImportDialogs(
                                preview = if (screen == Screen.LEGACY) legacy else full,
                                onDismissImport = {},
                                onConfirm = {},
                            )
                            else -> Unit
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()

        // Appearance: every theme label lies inside the screen (it used to run into the edge of a scroll container).
        val screenWidth = composeRule.onRoot().fetchSemanticsNode().size.width
        val themeLight = composeRule.onNodeWithText(string(R.string.theme_light))
        themeLight.performScrollTo()
        for (id in listOf(R.string.theme_system, R.string.theme_dark, R.string.theme_light)) {
            val label = composeRule.onNodeWithText(string(id))
            label.assertIsDisplayed()
            val node = label.fetchSemanticsNode()
            val left = node.positionInRoot.x
            assertTrue("${string(id)} starts inside the screen", left >= 0f)
            assertTrue(
                "${string(id)} ends inside the screen: ${left + node.size.width} of $screenWidth",
                left + node.size.width <= screenWidth,
            )
        }
        frame("1-appearance")

        // History & Data, idle: scrolled to its last control.
        composeRule.onNodeWithText(string(R.string.action_clear_history)).performScrollTo()
        frame("2-history-and-data")

        // A picked file is being read: the status line and its Cancel are on screen, the import button is disabled.
        screen = Screen.READING
        composeRule.waitForIdle()
        composeRule.onNodeWithText(string(R.string.import_reading)).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText(string(R.string.action_import_backup)).assertIsNotEnabled()
        frame("3-history-and-data-reading")

        // The import commits: the status text says so, and every history button is disabled meanwhile.
        screen = Screen.COMMITTING
        composeRule.waitForIdle()
        composeRule.onNodeWithText(string(R.string.import_committing)).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText(string(R.string.action_import_backup)).assertIsNotEnabled()
        composeRule.onNodeWithText(string(R.string.action_export_backup)).assertIsNotEnabled()
        frame("4-history-and-data-committing")

        screen = Screen.PREVIEW
        composeRule.waitForIdle()
        capturePages(
            "5-import-preview",
            string(R.string.dialog_import_range, full.sampleCount, Formatters.date(full.firstMs), Formatters.date(full.lastMs)),
        )
        screen = Screen.LEGACY
        composeRule.waitForIdle()
        capturePages(
            "6-import-preview-plain-csv",
            string(R.string.dialog_import_range, legacy.sampleCount, Formatters.date(legacy.firstMs), Formatters.date(legacy.lastMs)),
        )
    }

    @Test
    fun capturesEveryImportDialogWholeOnATallScreen() {
        launch(tallDp = 2_400)
        val full = sampleImportPreview(now)
        val legacy = sampleImportPreview(now, legacy = true)
        var screen by mutableStateOf(Screen.PREVIEW)
        scenario!!.onActivity { activity ->
            activity.setContent {
                VoltraTheme(darkTheme = dark) {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                        SettingsScreenForTest(state = VoltraUiState())
                        ImportDialogs(
                            preview = if (screen == Screen.LEGACY) legacy else full,
                            onDismissImport = {},
                            onConfirm = {},
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        captureWhole(
            "5-import-preview",
            string(R.string.dialog_import_range, full.sampleCount, Formatters.date(full.firstMs), Formatters.date(full.lastMs)),
        )
        screen = Screen.LEGACY
        composeRule.waitForIdle()
        captureWhole(
            "6-import-preview-plain-csv",
            string(R.string.dialog_import_range, legacy.sampleCount, Formatters.date(legacy.firstMs), Formatters.date(legacy.lastMs)),
        )
    }

    /**
     * The two states of the preview that the sample file does not reach: a file whose every row retention refuses
     * (nothing to add: Merge is disabled and Cancel is the way out) and a file that does not fit under the history size
     * limit (a nonzero over-cap count in the "will not keep" line). The refusal text must be whole on the first screen,
     * without scrolling, with Merge disabled and Cancel on screen.
     */
    @Test
    fun capturesTheRefusedAndTheOverCapPreview() {
        launch()
        val refused = refusedImportPreview(now)
        val overCap = overCapImportPreview(now)
        assertEquals("the refused file keeps nothing", 0, refused.merge.stored)
        assertEquals(refused.sampleCount, refused.merge.outsideRetention)
        assertEquals(501, overCap.merge.overCap)
        assertEquals(30, overCap.merge.retentionDays)
        assertEquals(499, overCap.merge.stored)
        var showOverCap by mutableStateOf(false)
        scenario!!.onActivity { activity ->
            activity.setContent {
                VoltraTheme(darkTheme = dark) {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                        SettingsScreenForTest(state = VoltraUiState())
                        ImportDialogs(
                            preview = if (showOverCap) overCap else refused,
                            onDismissImport = {},
                            onConfirm = {},
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()

        // The refusal: every line of the body is whole on the first screen, nothing has been scrolled.
        val firstLine = string(R.string.dialog_import_range, refused.sampleCount, Formatters.date(refused.firstMs), Formatters.date(refused.lastMs))
        val scroller = composeRule.onNode(hasScrollAction() and hasAnyDescendant(hasText(firstLine, substring = true)))
        val body = scroller.fetchSemanticsNode()
        assertEquals("the refusal body starts unscrolled", 0f, body.config[SemanticsProperties.VerticalScrollAxisRange].value(), 0.5f)
        assertEquals("range line, nothing-to-add line, will-not-keep line", 3, body.children.size)
        val top = body.positionInRoot.y
        val bottom = top + body.size.height
        body.children.forEachIndexed { index, child ->
            assertTrue(
                "refusal line $index lies whole on the first screen",
                child.positionInRoot.y >= top - 1f && child.positionInRoot.y + child.size.height <= bottom + 1f,
            )
        }
        composeRule.onNodeWithText(string(R.string.dialog_import_nothing)).assertIsDisplayed()
        composeRule.onNodeWithText(string(R.string.dialog_import_merge_not_kept, 0, refused.merge.outsideRetention, refused.merge.retentionDays, 0)).assertIsDisplayed()
        composeRule.onNodeWithText(string(R.string.action_merge)).assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithText(string(R.string.action_cancel)).assertIsDisplayed().assertIsEnabled()
        frame("12-import-refused-nothing-to-add")

        // A nonzero over-cap count: the line that names it is shown whole, Merge is enabled.
        showOverCap = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText(string(R.string.dialog_import_merge_not_kept, 0, 0, 30, 501)).assertExists()
        composeRule.onNodeWithText(string(R.string.action_merge)).assertIsEnabled()
        capturePages(
            "13-import-preview-over-cap",
            string(R.string.dialog_import_range, overCap.sampleCount, Formatters.date(overCap.firstMs), Formatters.date(overCap.lastMs)),
        )
    }

    /**
     * The messages the import shows after the dialogs, as the user sees them: in the app's own Scaffold, above its own
     * navigation bar, with the texts the app builds ([importSummaryText], [importRefusedText]). A snackbar that stays
     * until the next one replaces it, so each frame holds exactly one.
     */
    @Test
    fun capturesTheImportResultAndErrorMessagesInTheAppChrome() {
        launch()
        val preview = sampleImportPreview(now)
        val app = RuntimeEnvironment.getApplication()
        val hostState = SnackbarHostState()
        var message by mutableStateOf<String?>(null)
        scenario!!.onActivity { activity ->
            activity.setContent {
                VoltraTheme(darkTheme = dark) {
                    LaunchedEffect(message) {
                        message?.let { hostState.showSnackbar(it, duration = SnackbarDuration.Indefinite) }
                    }
                    Scaffold(
                        containerColor = MaterialTheme.colorScheme.background,
                        bottomBar = { VoltraNavigationBar(selected = NavDestination.SETTINGS, onSelect = {}) },
                    ) { padding ->
                        PageAboveSnackbar(hostState, Modifier.padding(padding)) { page ->
                            Box(page) { SettingsScreenForTest(state = VoltraUiState()) }
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
        val screenWidth = composeRule.onRoot().fetchSemanticsNode().size.width
        val screenHeight = composeRule.onRoot().fetchSemanticsNode().size.height

        fun show(name: String, text: String) {
            message = text
            composeRule.waitForIdle()
            val shown = composeRule.onNodeWithText(text)
            shown.assertIsDisplayed()
            val box = shown.fetchSemanticsNode().boundsInRoot
            assertTrue("$name lies inside the screen: $box of ${screenWidth}x$screenHeight", box.left >= 0f && box.right <= screenWidth && box.top >= 0f && box.bottom <= screenHeight)
            // The Monitoring text, which the message used to cover, can be read whole above it.
            val description = composeRule.onNodeWithText(string(R.string.settings_continuous_desc), useUnmergedTree = true)
            description.performScrollTo()
            composeRule.waitForIdle()
            val monitoring = description.fetchSemanticsNode()
            assertEquals("$name: the monitoring text is whole", monitoring.size.height.toFloat(), monitoring.boundsInRoot.height, 1f)
            assertTrue("$name: the monitoring text lies above the message", monitoring.boundsInRoot.bottom <= box.top)
            frame(name)
        }

        show("8-snackbar-merged-and-pruned", importSummaryText(app, preview.merge))
        show("9-snackbar-provider-busy", importRefusedText(app, BackupException(BackupError.PROVIDER_BUSY)))
        show("10-snackbar-readers-busy", importRefusedText(app, BackupException(BackupError.READERS_BUSY)))
        show("11-snackbar-refused-corrupt", importRefusedText(app, BackupException(BackupError.CHECKSUM_MISMATCH)))
        // The two saturation causes read differently and each names its own way out.
        assertTrue(
            importErrorText(app, BackupException(BackupError.PROVIDER_BUSY)) != importErrorText(app, BackupException(BackupError.READERS_BUSY)),
        )
    }

    /** One charge from 40 % to 80 % on a battery of [capacityMah], as the recorder would have stored it. */
    private fun charge(start: Long, capacityMah: Int): List<Observation> = listOf(40, 60, 80).mapIndexed { index, level ->
        Observation(
            time = start + index * 30 * 60_000L,
            level = level,
            plugged = true,
            charging = true,
            // Microampere-hours at this level of a battery of that capacity.
            counter = level * capacityMah * 10,
            temperature = 25f,
            screenOn = false,
            plugType = 1,
        )
    }

    /**
     * What the Health screen and the widget say after an import, from a real repository and database: this phone's own
     * charges measure 3600 mAh of 4000 (90 %), the imported old phone's 2800 mAh. The estimate stays this phone's; the
     * capacity history shows both. On a phone with no charges of its own the estimate stays unknown after the import.
     */
    @Test
    @Suppress("DEPRECATION")
    fun capturesTheHealthScreenAndTheWidgetAfterAnImport() {
        launch()
        val app = RuntimeEnvironment.getApplication()
        val day = HistoryStore.DAY_MS
        val dbName = "import-health-frames-$suffix.db"
        app.deleteDatabase(dbName)
        app.sendStickyBroadcast(
            Intent(Intent.ACTION_BATTERY_CHANGED)
                .putExtra(BatteryManager.EXTRA_LEVEL, 70)
                .putExtra(BatteryManager.EXTRA_SCALE, 100),
        )
        val store = HistoryStore(app, dbName)
        val repository = BatteryRepository(app, store, ownsStore = true, clock = { now })
        try {
            val oldPhone = charge(now - 5 * day, 2800) + charge(now - 4 * day, 2800)
            val backup = BackupContents(1, HistoryStore.SCHEMA_VERSION, "1.0.0", now, 30, oldPhone)

            // A new phone: nothing of its own yet.
            repository.clear()
            repository.setDesign(4000)
            assertEquals(6, repository.importHistory(backup, now = now).stored)
            val restored = repository.snapshot(record = false)
            assertEquals("a restored history does not decide the estimate", null, restored.estimates.healthPercent)
            assertEquals("a restored history has no charge of this phone", 0, restored.estimates.qualifyingCharges)

            // A phone with its own charges, then the same import.
            repository.clear()
            repository.setDesign(4000)
            for (row in charge(now - 2 * day, 3600) + charge(now - day, 3600)) {
                store.writableDatabase.execSQL(
                    "INSERT INTO samples(time,level,plugged,charging,counter,temperature,plug_type) VALUES (?,?,1,1,?,?,1)",
                    arrayOf<Any>(row.time, row.level, row.counter!!, row.temperature!!),
                )
            }
            assertEquals(6, repository.importHistory(backup, now = now).stored)
            // The import dropped the cached estimate; this is the value the widget computes next.
            val widgetHealth = repository.cachedHealthPercent()
            assertEquals(90, widgetHealth)
            val merged = repository.snapshot(record = false)
            assertEquals(90, merged.estimates.healthPercent)
            assertEquals("both phones' charges are in the history", 4, merged.sessions.count { it.capacity != null })
            assertEquals("the count is this phone's charges only", 2, merged.estimates.qualifyingCharges)

            var shown by mutableStateOf(merged)
            scenario!!.onActivity { activity ->
                activity.setContent {
                    VoltraTheme(darkTheme = dark) {
                        Scaffold(
                            containerColor = MaterialTheme.colorScheme.background,
                            bottomBar = { VoltraNavigationBar(selected = NavDestination.HEALTH, onSelect = {}) },
                        ) { padding ->
                            HealthScreen(
                                state = VoltraUiState(designCapacity = 4000),
                                snapshot = shown,
                                onOpenSettings = {},
                                modifier = Modifier.padding(padding),
                            )
                        }
                    }
                }
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithText(string(R.string.format_percent, 90)).assertIsDisplayed()
            composeRule.onNodeWithText(string(R.string.health_summary_detail, 2)).assertIsDisplayed()
            frame("15-health-after-import")
            composeRule.onNodeWithText(string(R.string.capacity_chart_range, 2800, 3600, 4)).performScrollTo().assertIsDisplayed()
            frame("16-health-capacity-history-after-import")
            shown = restored
            composeRule.waitForIdle()
            composeRule.onNodeWithText(string(R.string.health_of_design_capacity)).performScrollTo().assertIsDisplayed()
            composeRule.onNodeWithText(string(R.string.format_percent, 90)).assertDoesNotExist()
            // Imported charges are shown in History, never counted as this phone's qualifying charges.
            composeRule.onNodeWithText(string(R.string.health_summary_detail, 0)).assertIsDisplayed()
            frame("17-health-restored-on-a-new-phone")

            scenario!!.onActivity { activity ->
                val host = FrameLayout(activity)
                val widget = BatteryWidget.buildViews(activity, merged.reading, heightDp = 110) { widgetHealth }
                    .apply(activity, host)
                val density = activity.resources.displayMetrics.density
                host.addView(widget, FrameLayout.LayoutParams((180 * density).toInt(), (110 * density).toInt(), Gravity.CENTER))
                activity.setContentView(host)
                val detail = widget.findViewById<TextView>(R.id.widget_detail).text.toString()
                assertTrue(detail, detail.contains(string(R.string.widget_health_label, 90)))
            }
            frame("18-widget-after-import")
        } finally {
            repository.clear()
            repository.close()
            app.deleteDatabase(dbName)
        }
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}-dark={1}-font={2}")
        fun cases(): List<Array<Any>> = listOf("en", "ru").flatMap { language ->
            listOf(false, true).flatMap { dark ->
                listOf(1.0f, 1.3f).map { fontScale -> arrayOf<Any>(language, dark, fontScale) }
            }
        }
    }
}

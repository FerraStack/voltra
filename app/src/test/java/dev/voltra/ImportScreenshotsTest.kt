package dev.voltra

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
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
import dev.voltra.ui.VoltraUiState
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
 * commits), the import preview (backup and plain CSV) and the Replace confirmation to PNG files, so a reviewer can look
 * at them. It runs only when CI passes `-Pvoltra.screenshotDir=<dir>` (see app/build.gradle.kts); an ordinary test run
 * skips it and writes nothing.
 *
 * Each case is one (language, theme, font scale) on a phone-sized screen (411 x 891 dp). The language, night mode and
 * font scale are set on the Robolectric device before the activity starts, so every window (dialogs included) uses
 * them; the text and the dates come from the app's own resources and formatters. Only the numbers in the preview are
 * made up.
 *
 * A dialog body scrolls, so one frame shows only part of it. Every dialog is captured page by page (each page moves
 * the body by 70 % of its height) until the end, and the test fails unless every line of the body was shown whole in at
 * least one page. The theme chips are checked to lie inside the screen.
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

    private enum class Screen { SETTINGS, READING, COMMITTING, PREVIEW, LEGACY, REPLACE }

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
     * its lines was inside the visible part of the body, whole, in at least one page. Returns the number of pages.
     */
    private fun capturePages(name: String, firstLine: String): Int {
        val body = hasScrollAction() and hasAnyDescendant(hasText(firstLine, substring = true))
        val scroller = composeRule.onNode(body)
        val lines = scroller.fetchSemanticsNode().children.size
        assertTrue("$name has body lines", lines >= 2)
        val seen = HashSet<Int>()
        var page = 0
        while (true) {
            composeRule.waitForIdle()
            val node = scroller.fetchSemanticsNode()
            val top = node.positionInRoot.y
            val bottom = top + node.size.height
            node.children.forEachIndexed { index, child ->
                val childTop = child.positionInRoot.y
                if (childTop >= top - 1f && childTop + child.size.height <= bottom + 1f) seen.add(index)
            }
            page++
            frame("$name-page$page")
            val range = node.config[SemanticsProperties.VerticalScrollAxisRange]
            if (range.value() >= range.maxValue() - 1f) break
            assertTrue("$name needs at most 12 pages", page < 12)
            scroller.performSemanticsAction(SemanticsActions.ScrollBy) { it.invoke(0f, node.size.height * 0.7f) }
        }
        assertEquals("every line of $name was shown whole in some page ($page pages)", lines, seen.size)
        return page
    }

    @Test
    fun capturesTheHistoryAndImportScreens() {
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
                            Screen.PREVIEW, Screen.LEGACY, Screen.REPLACE -> ImportDialogs(
                                preview = if (screen == Screen.LEGACY) legacy else full,
                                confirmReplace = screen == Screen.REPLACE,
                                onDismissImport = {},
                                onDismissReplace = {},
                                onRequestReplace = {},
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
        screen = Screen.REPLACE
        composeRule.waitForIdle()
        val replace = requireNotNull(full.replace)
        capturePages(
            "7-replace-confirmation",
            string(R.string.dialog_replace_body, full.existingCount, replace.stored, replace.retentionDays),
        )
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

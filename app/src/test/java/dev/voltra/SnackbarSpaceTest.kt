package dev.voltra

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.BatteryManager
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ActivityScenario
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.voltra.ui.NavDestination
import dev.voltra.ui.VoltraApp
import dev.voltra.ui.VoltraViewModel
import dev.voltra.ui.importRefusedText
import dev.voltra.ui.theme.VoltraTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.Locale
import java.util.TimeZone

/**
 * The longest message of the import (every reader is busy) in the real app: [VoltraApp] with its own view model, on the
 * Settings tab. Every reader slot of [ProviderRead.shared] is taken by the test, so picking a file is refused before any
 * provider is opened and the view model shows the message itself. While it shows, the page has to end above it, so the
 * Monitoring text under it can be read whole.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "ru-w411dp-h891dp-port-notnight-xxhdpi")
class SnackbarSpaceTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private val now = 1_796_000_000_000L
    private val dbName = "snackbar-space-unit-test.db"
    private val stuck = listOf("test.a", "test.a", "test.b", "test.b")
    private val taken = ArrayList<String>()
    private lateinit var app: Application
    private var repository: BatteryRepository? = null
    private var scenario: ActivityScenario<ComponentActivity>? = null
    private var previousLocale: Locale? = null
    private var previousZone: TimeZone? = null

    @Before
    @Suppress("DEPRECATION")
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        previousLocale = Locale.getDefault()
        previousZone = TimeZone.getDefault()
        Locale.setDefault(Locale.forLanguageTag("ru"))
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        app.deleteDatabase(dbName)
        app.sendStickyBroadcast(
            Intent(Intent.ACTION_BATTERY_CHANGED)
                .putExtra(BatteryManager.EXTRA_LEVEL, 70)
                .putExtra(BatteryManager.EXTRA_SCALE, 100),
        )
        for (key in stuck) {
            assertEquals(ProviderRead.Admission.ADMITTED, ProviderRead.shared.tryStartWorker(key))
            taken.add(key)
        }
    }

    @After
    fun tearDown() {
        scenario?.close()
        // Only the slots this test took.
        taken.forEach { ProviderRead.shared.finishWorker(it) }
        repository?.close()
        app.deleteDatabase(dbName)
        previousLocale?.let { Locale.setDefault(it) }
        previousZone?.let { TimeZone.setDefault(it) }
    }

    private fun string(id: Int): String = app.getString(id)

    private fun waitFor(what: String, condition: () -> Boolean) {
        composeRule.waitUntil(what, 20_000) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
    }

    /** Opens the app on Settings and picks a file of [authority]; returns the message that is then showing. */
    private fun pickWhileEveryReaderIsBusy(authority: String): String {
        val history = BatteryRepository(app, HistoryStore(app, dbName), ownsStore = true, clock = { now })
        repository = history
        val viewModel = VoltraViewModel(app, history) { now }
        scenario = ActivityScenario.launch(ComponentActivity::class.java)
        scenario!!.onActivity { activity ->
            activity.setContent {
                VoltraTheme(darkTheme = false) { VoltraApp(viewModel = viewModel, isActive = false) }
            }
        }
        waitFor("the first reading") { viewModel.uiState.value.snapshot != null }
        viewModel.selectTab(NavDestination.SETTINGS)
        composeRule.waitForIdle()
        viewModel.onImportFilePicked(Uri.parse("content://$authority/backup"))
        val message = importRefusedText(app, BackupException(BackupError.READERS_BUSY))
        val other = importRefusedText(app, BackupException(BackupError.PROVIDER_BUSY))
        waitFor("a refusal message") {
            listOf(message, other).any { composeRule.onAllNodesWithText(it).fetchSemanticsNodes().isNotEmpty() }
        }
        composeRule.onNodeWithText(message).assertExists("the message names every reader being busy")
        composeRule.waitForIdle()
        return message
    }

    private fun assertThePageEndsAboveTheMessage(frame: String) {
        val message = pickWhileEveryReaderIsBusy("test.c")
        val shown = composeRule.onNodeWithText(message).fetchSemanticsNode()
        assertEquals("the message is whole", shown.size.height.toFloat(), shown.boundsInRoot.height, 1f)
        val messageTop = shown.boundsInRoot.top

        val description = composeRule.onNodeWithText(string(R.string.settings_continuous_desc), useUnmergedTree = true)
        description.performScrollTo()
        composeRule.waitForIdle()
        System.getProperty("voltra.screenshotDir")?.let { directory ->
            File(directory).mkdirs()
            captureScreenRoboImage(File(directory, "$frame.png").path)
        }

        val title = string(R.string.settings_continuous_title)
        val page = composeRule
            .onNode(hasScrollAction() and hasAnyDescendant(hasText(title)))
            .fetchSemanticsNode().boundsInRoot
        assertTrue("the page ends at ${page.bottom}, above the message at $messageTop", page.bottom <= messageTop)
        val text = description.fetchSemanticsNode()
        assertEquals("the monitoring text is whole", text.size.height.toFloat(), text.boundsInRoot.height, 1f)
        assertTrue(
            "the monitoring text ends at ${text.boundsInRoot.bottom}, above the message at $messageTop",
            text.boundsInRoot.bottom <= messageTop,
        )
    }

    @Test
    fun onAPhoneAtLargeTextTheMessageHasItsOwnSpaceUnderThePage() {
        RuntimeEnvironment.setFontScale(1.3f)
        assertThePageEndsAboveTheMessage("14-snackbar-space-phone-ru-light-font130")
    }

    @Test
    @Config(qualifiers = "ru-w891dp-h411dp-land-notnight-xxhdpi")
    fun besideTheNavigationRailTheMessageHasItsOwnSpaceUnderThePage() {
        assertThePageEndsAboveTheMessage("14-snackbar-space-rail-ru-light-font100")
    }

    @Test
    fun aRetryFromABusyProviderIsToldThatNoLocationCanBeOpened() {
        // "test.a" holds two of the four stuck reads: with the total used up, picking another location would not help.
        pickWhileEveryReaderIsBusy("test.a")
    }

    /**
     * The text is laid out whole: the layout did not overflow the height it was given, and its last line ends inside it.
     * A line that is cut by a snackbar or a header is measured here, not by the bounds of its box.
     */
    private fun assertWhole(what: String, node: SemanticsNode) {
        val results = ArrayList<TextLayoutResult>()
        node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
        val layout = checkNotNull(results.singleOrNull()) { "$what has no text layout" }
        val last = layout.lineCount - 1
        assertFalse("$what overflows the ${layout.size.height} px it was given", layout.didOverflowHeight)
        assertTrue(
            "$what: its last line ends at ${layout.getLineBottom(last)} px, below the ${layout.size.height} px it was given",
            layout.getLineBottom(last) <= layout.size.height + 1f,
        )
    }

    /** The real Settings header and the longest refusal on the same window: both whole, and one above the other. */
    private fun assertTheHeaderAndTheMessageAreWhole(frame: String, header: Int) {
        val message = pickWhileEveryReaderIsBusy("test.c")
        // The title is the one node with this text that the heading modifier marks (the rail item may share the text).
        val title = composeRule.onAllNodesWithText(string(header)).fetchSemanticsNodes()
            .single { SemanticsProperties.Heading in it.config }
        val shown = composeRule.onNodeWithText(message).fetchSemanticsNode()
        assertWhole("the header", title)
        assertWhole("the message", shown)
        val root = composeRule.onRoot().fetchSemanticsNode().boundsInRoot
        assertTrue(
            "the header ends at ${title.boundsInRoot.bottom}, below the message at ${shown.boundsInRoot.top}",
            title.boundsInRoot.bottom <= shown.boundsInRoot.top + 1f,
        )
        assertTrue(
            "the message ends at ${shown.boundsInRoot.bottom}, below the window at ${root.bottom}",
            shown.boundsInRoot.bottom <= root.bottom + 1f,
        )
        System.getProperty("voltra.screenshotDir")?.let { directory ->
            File(directory).mkdirs()
            captureScreenRoboImage(File(directory, "$frame.png").path)
        }
    }

    @Test
    @Config(qualifiers = "ru-w800dp-h360dp-land-notnight-mdpi")
    fun onTheShortLandscapeWindowAtLargeTextTheRussianHeaderAndTheLongestMessageAreWhole() {
        RuntimeEnvironment.setFontScale(2f)
        assertTheHeaderAndTheMessageAreWhole("14-snackbar-header-short-ru-font200", R.string.header_settings)
    }

    @Test
    @Config(qualifiers = "en-w800dp-h360dp-land-notnight-mdpi")
    fun onTheShortLandscapeWindowAtLargeTextTheEnglishHeaderAndTheLongestMessageAreWhole() {
        RuntimeEnvironment.setFontScale(2f)
        assertTheHeaderAndTheMessageAreWhole("14-snackbar-header-short-en-font200", R.string.header_settings)
    }
}

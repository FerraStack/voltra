package dev.voltra

import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import dev.voltra.ui.VoltraUiState
import dev.voltra.ui.screens.SettingsScreen
import dev.voltra.ui.theme.VoltraTheme
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The Settings screen as accessibility services and a reader at a large font meet it. The window is tall enough to
 * hold the whole page, so every control is on screen without scrolling.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h5000dp-mdpi")
class SettingsScreenAccessibilityTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private var previousLocale: Locale? = null
    private var scenario: ActivityScenario<ComponentActivity>? = null
    private val previewed = mutableListOf<Int>()
    private var committed = 0

    @Before
    fun setUp() {
        previousLocale = Locale.getDefault()
    }

    @After
    fun tearDown() {
        scenario?.close()
        previousLocale?.let { Locale.setDefault(it) }
    }

    private fun string(id: Int, vararg args: Any): String {
        var text = ""
        requireNotNull(scenario).onActivity { text = it.getString(id, *args) }
        return text
    }

    private fun showSettings() {
        val state = VoltraUiState(
            chargeAlertEnabled = true,
            chargeAlertThreshold = 85,
            tempAlertEnabled = true,
            tempAlertThreshold = 40,
            lowAlertEnabled = true,
            lowAlertThreshold = 15,
        )
        scenario = ActivityScenario.launch(ComponentActivity::class.java)
        requireNotNull(scenario).onActivity { activity ->
            activity.setContent {
                VoltraTheme(darkTheme = false) {
                    SettingsScreen(
                        state = state,
                        retentionDays = 30,
                        onDesignInputChanged = {},
                        onSaveDesign = {},
                        onSelectMultiplier = {},
                        onToggleMonitoring = {},
                        onToggleBackground = {},
                        onToggleChargeAlert = {},
                        onPreviewChargeThreshold = { previewed.add(it) },
                        onCommitChargeThreshold = { committed++ },
                        onToggleTempAlert = {},
                        onPreviewTempThreshold = { previewed.add(it) },
                        onCommitTempThreshold = { committed++ },
                        onToggleLowAlert = {},
                        onPreviewLowThreshold = { previewed.add(it) },
                        onCommitLowThreshold = { committed++ },
                        onOpenNotificationSettings = {},
                        onSelectTheme = {},
                        onSelectTemperatureUnit = {},
                        onSelectRetention = {},
                        onExportCsv = {},
                        onExportBackup = {},
                        onExportSessionsCsv = {},
                        onImportBackup = {},
                        onCancelImportRead = {},
                        onRequestClearHistory = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()
    }

    /** What the platform is told about [node]: the answer of the Compose view's own accessibility provider. */
    private fun exported(node: SemanticsNode): Pair<android.view.View, AccessibilityNodeInfo> {
        val view = (node.root as ViewRootForTest).view
        var info: AccessibilityNodeInfo? = null
        composeRule.runOnUiThread { info = view.accessibilityNodeProvider.createAccessibilityNodeInfo(node.id) }
        assertNotNull("The slider is not exported", info)
        return view to info!!
    }

    @Test
    fun eachThresholdSliderIsExportedOnceWithNameValueAndAction() {
        showSettings()
        var temperature = ""
        requireNotNull(scenario).onActivity { temperature = TemperatureUnit.CELSIUS.formatIntThreshold(it, 40) }
        val sliders = listOf(
            Triple(string(R.string.settings_charge_alert_threshold), string(R.string.format_percent, 85), 90),
            Triple(string(R.string.settings_temp_alert_threshold), temperature, 41),
            Triple(string(R.string.settings_low_alert_threshold), string(R.string.format_percent, 15), 20),
        )
        for ((label, value, next) in sliders) {
            composeRule.onAllNodesWithContentDescription(label, useUnmergedTree = true).assertCountEquals(1)
            composeRule.onAllNodes(
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, value),
                useUnmergedTree = true,
            ).assertCountEquals(1)
            val node = composeRule.onNodeWithContentDescription(label, useUnmergedTree = true).fetchSemanticsNode()
            val (view, info) = exported(node)
            // One node holds everything. A second, name-only node over the slider shows up here as a child and
            // leaves the slider itself without a name.
            assertEquals("$label: name on the slider itself", label, info.contentDescription?.toString())
            assertEquals("$label: nodes under the slider", 0, info.childCount)
            assertEquals(value, info.stateDescription?.toString())
            assertEquals("android.widget.SeekBar", info.className.toString())
            assertNotNull("$label: range", info.rangeInfo)
            assertTrue(
                "$label: set-value action",
                info.actionList.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS),
            )
            previewed.clear()
            committed = 0
            composeRule.runOnUiThread {
                view.accessibilityNodeProvider.performAction(
                    node.id,
                    AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id,
                    Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, next.toFloat()) },
                )
            }
            composeRule.waitForIdle()
            assertEquals("$label: value set through accessibility", listOf(next), previewed)
            assertEquals("$label: value saved", 1, committed)
        }
        composeRule.onAllNodes(hasContentDescription(sliders[0].first), useUnmergedTree = true).assertCountEquals(1)
    }

    /** Line ends of [text] that fall inside a word: not after a space or a hyphen. */
    private fun midWordBreaks(text: String): List<String> {
        val node = composeRule.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode()
        val results = ArrayList<TextLayoutResult>()
        composeRule.runOnUiThread { node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(results) }
        val layout = results.single()
        return (0 until layout.lineCount - 1)
            .map { layout.getLineEnd(it) }
            .filter { end -> !text[end - 1].isWhitespace() && text[end - 1] != '-' }
            .map { end -> text.substring(0, end) + "|" + text.substring(end) }
    }

    @Test
    fun historyButtonsBreakNoWordInRussianAtDoubleFontSize() {
        RuntimeEnvironment.setQualifiers("+ru")
        RuntimeEnvironment.setFontScale(2f)
        Locale.setDefault(Locale.forLanguageTag("ru"))
        showSettings()
        val labels = listOf(
            R.string.action_export_backup,
            R.string.action_import_backup,
            R.string.action_export_csv,
            R.string.action_export_sessions_csv,
            R.string.action_clear_history,
        ).map { string(it) }
        assertTrue("Not the Russian strings: $labels", labels.all { label -> label.any { it in 'А'..'я' } })
        for (label in labels) assertEquals("A word is split", emptyList<String>(), midWordBreaks(label))
        val widths = labels.map { composeRule.onNodeWithText(it).fetchSemanticsNode().size.width }
        assertEquals("The buttons are stacked at one full width: $widths", 1, widths.toSet().size)
    }

    /** The control for the check above: a word that does not fit its width is reported. */
    @Test
    fun aWordSplitAcrossLinesIsReported() {
        val word = "Экспортировать"
        scenario = ActivityScenario.launch(ComponentActivity::class.java)
        requireNotNull(scenario).onActivity { activity ->
            activity.setContent { Text(word, modifier = Modifier.width(40.dp)) }
        }
        composeRule.waitForIdle()
        assertTrue(midWordBreaks(word).isNotEmpty())
    }
}

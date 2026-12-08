package dev.voltra

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.test.core.app.ActivityScenario
import dev.voltra.ui.NavDestination
import dev.voltra.ui.VoltraNavigationBar
import dev.voltra.ui.VoltraNavigationRail
import dev.voltra.ui.theme.VoltraTheme
import java.util.Locale
import kotlin.math.abs
import org.junit.After
import org.junit.Assert.assertEquals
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
 * The selected tab of the bottom bar and of the rail must be told apart without colour: its colours differ from the
 * other tabs' by less than 3:1, so it also takes a filled glyph and a bold label. Each tab stays one node for
 * accessibility services, with its selected state.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w720dp-h960dp-mdpi")
class NavigationSelectionTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private var previousLocale: Locale? = null
    private var scenario: ActivityScenario<ComponentActivity>? = null
    private var selected by mutableStateOf(NavDestination.OVERVIEW)

    private class Tab(val destination: NavDestination, val label: Int, val outlined: String, val filled: String)

    private val tabs = listOf(
        Tab(NavDestination.OVERVIEW, R.string.nav_overview, "Outlined.OfflineBolt", "Rounded.OfflineBolt"),
        Tab(NavDestination.HISTORY, R.string.nav_history, "Outlined.Assessment", "Rounded.Assessment"),
        Tab(NavDestination.HEALTH, R.string.nav_health, "Outlined.FavoriteBorder", "Rounded.Favorite"),
        Tab(NavDestination.SETTINGS, R.string.nav_settings, "Outlined.Settings", "Rounded.Settings"),
    )

    @Before
    fun setUp() {
        previousLocale = Locale.getDefault()
        Locale.setDefault(Locale.ENGLISH)
    }

    @After
    fun tearDown() {
        scenario?.close()
        previousLocale?.let { Locale.setDefault(it) }
    }

    private fun show(rail: Boolean) {
        scenario = ActivityScenario.launch(ComponentActivity::class.java)
        requireNotNull(scenario).onActivity { activity ->
            activity.setContent {
                VoltraTheme(darkTheme = false) {
                    if (rail) {
                        VoltraNavigationRail(selected = selected, onSelect = { selected = it })
                    } else {
                        VoltraNavigationBar(selected = selected, onSelect = { selected = it })
                    }
                }
            }
        }
        composeRule.waitForIdle()
    }

    private fun string(id: Int): String = RuntimeEnvironment.getApplication().getString(id)

    private fun item(tab: Tab) = isSelectable() and hasText(string(tab.label))

    /** The same tab in the unmerged tree, where its text sits on a child. */
    private fun inside(tab: Tab) = hasAnyAncestor(isSelectable() and hasAnyDescendant(hasText(string(tab.label))))

    private fun iconIn(tab: Tab, name: String) =
        SemanticsMatcher.expectValue(SemanticsProperties.TestTag, name) and inside(tab)

    private fun labelWeight(tab: Tab): FontWeight? {
        val node = composeRule.onNode(hasText(string(tab.label)) and inside(tab), useUnmergedTree = true)
            .fetchSemanticsNode()
        val results = ArrayList<TextLayoutResult>()
        composeRule.runOnUiThread { node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(results) }
        return results.single().layoutInput.style.fontWeight
    }

    /** How many pixels of the icon drawn as [name] are painted over its background (its corners are empty). */
    private fun ink(tab: Tab, name: String): Int {
        composeRule.waitForIdle()
        val node = composeRule.onNode(iconIn(tab, name), useUnmergedTree = true).fetchSemanticsNode()
        val view = (node.root as ViewRootForTest).view
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        composeRule.runOnUiThread { view.draw(Canvas(bitmap)) }
        val box = node.boundsInRoot
        val background = bitmap.getPixel(box.left.toInt(), box.top.toInt())
        var painted = 0
        for (x in box.left.toInt() until box.right.toInt()) {
            for (y in box.top.toInt() until box.bottom.toInt()) {
                val pixel = bitmap.getPixel(x, y)
                val difference = (0..16 step 8).sumOf { abs(((pixel shr it) and 0xFF) - ((background shr it) and 0xFF)) }
                if (difference > 150) painted++
            }
        }
        return painted
    }

    private fun checkEveryTab() {
        for (current in tabs) {
            composeRule.onNode(item(current)).performClick()
            composeRule.waitForIdle()
            assertEquals(current.destination, selected)
            for (tab in tabs) {
                val chosen = tab === current
                val where = "${string(tab.label)} while ${string(current.label)} is selected"
                // One node per tab for accessibility services: it holds the label once, the role and the state.
                val nodes = composeRule.onAllNodes(item(tab)).fetchSemanticsNodes()
                assertEquals("$where: nodes", 1, nodes.size)
                val config = nodes.single().config
                assertEquals(where, chosen, config[SemanticsProperties.Selected])
                assertEquals(where, Role.Tab, config[SemanticsProperties.Role])
                assertEquals(where, listOf(string(tab.label)), config[SemanticsProperties.Text].map { it.text })
                assertEquals(where, null, config.getOrNull(SemanticsProperties.ContentDescription))
                // The cue: filled glyph and bold label on the selected tab only.
                val drawn = if (chosen) tab.filled else tab.outlined
                val other = if (chosen) tab.outlined else tab.filled
                assertEquals(
                    "$where: $drawn is drawn", 1,
                    composeRule.onAllNodes(iconIn(tab, drawn), useUnmergedTree = true).fetchSemanticsNodes().size,
                )
                assertEquals(
                    "$where: $other is not drawn", 0,
                    composeRule.onAllNodes(iconIn(tab, other), useUnmergedTree = true).fetchSemanticsNodes().size,
                )
                val weight = labelWeight(tab)
                if (chosen) {
                    assertEquals("$where: label weight", FontWeight.Bold, weight)
                } else {
                    assertTrue("$where: label weight $weight", weight != null && weight.weight <= FontWeight.Medium.weight)
                }
            }
        }
    }

    /** The glyph's name alone proves nothing: some Material pairs are the same drawing. The filled one paints more. */
    private fun checkFilledGlyphsPaintMore() {
        for (tab in tabs) {
            selected = tab.destination
            val filled = ink(tab, tab.filled)
            selected = tabs.first { it !== tab }.destination
            val outlined = ink(tab, tab.outlined)
            assertTrue(
                "${string(tab.label)}: filled paints $filled pixels, outlined $outlined",
                outlined > 0 && filled >= outlined * 1.2,
            )
        }
    }

    /** Bold text is wider; choosing a tab must not resize the navigation or move any label. */
    private fun checkNothingMoves() {
        fun places() = tabs.map { tab ->
            val node = composeRule.onNode(item(tab)).fetchSemanticsNode()
            node.boundsInRoot
        }
        selected = tabs.first().destination
        composeRule.waitForIdle()
        val before = places()
        for (tab in tabs) {
            selected = tab.destination
            composeRule.waitForIdle()
            assertEquals("tab bounds with ${string(tab.label)} selected", before, places())
        }
    }

    @Test
    fun barMarksTheSelectedTabByShapeAndWeight() {
        show(rail = false)
        checkEveryTab()
        checkFilledGlyphsPaintMore()
    }

    @Test
    fun railMarksTheSelectedTabByShapeAndWeight() {
        show(rail = true)
        checkEveryTab()
        checkFilledGlyphsPaintMore()
    }

    /** At a large font the rail is as wide as its widest label, here "Настройки". */
    @Test
    fun choosingATabMovesNothingInTheRailAtALargeFont() {
        RuntimeEnvironment.setQualifiers("+ru")
        RuntimeEnvironment.setFontScale(2f)
        Locale.setDefault(Locale.forLanguageTag("ru"))
        show(rail = true)
        checkNothingMoves()
    }
}

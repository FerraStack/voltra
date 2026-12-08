package dev.voltra

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import dev.voltra.ui.SCROLL_RESTORE_WINDOW_MS
import dev.voltra.ui.rememberRestoredScrollState
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A recreated page whose window insets arrive after its first layout, as on a real activity. At mdpi one dp is one
 * pixel: the content is 1000 tall and the page 400 without the 67 of insets and 333 with them, so the end of the page
 * is at 667 and the first layout of a recreated page can only reach 600.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-mdpi")
class RestoredScrollStateTest {
    @get:Rule
    val composeRule = createComposeRule()

    private var insetsMayArrive by mutableStateOf(true)
    // Not a state: a change shows only in the next composition from scratch, which is the recreated page.
    private var contentHeight = 1000
    private lateinit var scroll: ScrollState

    private fun page(state: @Composable () -> ScrollState): StateRestorationTester {
        val tester = StateRestorationTester(composeRule)
        tester.setContent {
            // Not saved, so a restored page starts without insets again.
            var inset by remember { mutableStateOf(0) }
            LaunchedEffect(Unit) {
                snapshotFlow { insetsMayArrive }.first { it }
                inset = 67
            }
            scroll = state()
            Column(Modifier.size(300.dp, (400 - inset).dp).verticalScroll(scroll)) {
                Box(Modifier.size(300.dp, contentHeight.dp))
            }
        }
        return tester
    }

    private fun scrollTo(offset: Int) {
        composeRule.runOnIdle { scroll.dispatchRawDelta((offset - scroll.value).toFloat()) }
        composeRule.runOnIdle { assertEquals(offset, scroll.value) }
    }

    /** Recreates the page and holds the insets back until the returned state has been looked at. */
    private fun recreate(tester: StateRestorationTester) {
        composeRule.runOnIdle { insetsMayArrive = false }
        tester.emulateSavedInstanceStateRestore()
        composeRule.waitForIdle()
    }

    private fun insetsArrive() {
        composeRule.runOnIdle { insetsMayArrive = true }
        composeRule.waitForIdle()
    }

    /** The control: without the restore, this page loses the inset height, so the checks below can fail. */
    @Test
    fun aPlainScrollStateLosesTheInsetHeightAtTheEnd() {
        val tester = page { rememberScrollState() }
        scrollTo(667)
        recreate(tester)
        insetsArrive()
        composeRule.runOnIdle {
            assertEquals(667, scroll.maxValue)
            assertEquals(600, scroll.value)
        }
    }

    @Test
    fun theEndOfThePageIsRestored() {
        val tester = page { rememberRestoredScrollState() }
        scrollTo(667)
        recreate(tester)
        composeRule.runOnIdle { assertEquals("The first layout cuts the offset", 600, scroll.value) }
        insetsArrive()
        composeRule.runOnIdle { assertEquals(667, scroll.value) }
    }

    @Test
    fun anOffsetAwayFromTheEndIsLeftAlone() {
        val tester = page { rememberRestoredScrollState() }
        scrollTo(137)
        recreate(tester)
        composeRule.runOnIdle { assertEquals(137, scroll.value) }
        insetsArrive()
        composeRule.runOnIdle { assertEquals(137, scroll.value) }
    }

    @Test
    fun aPageThatIsShorterNowEndsAtItsNewEnd() {
        val tester = page { rememberRestoredScrollState() }
        scrollTo(667)
        // The content shrinks while the page is away: its end is now at 617, and at 550 before the insets.
        contentHeight = 950
        recreate(tester)
        composeRule.runOnIdle { assertEquals(550, scroll.value) }
        insetsArrive()
        composeRule.mainClock.advanceTimeBy(SCROLL_RESTORE_WINDOW_MS + 100)
        composeRule.runOnIdle {
            assertEquals(617, scroll.maxValue)
            assertEquals(617, scroll.value)
        }
    }

    @Test
    fun aPageMovedBeforeTheInsetsArriveStaysWhereItWasMoved() {
        val tester = page { rememberRestoredScrollState() }
        scrollTo(667)
        recreate(tester)
        scrollTo(100)
        insetsArrive()
        composeRule.mainClock.advanceTimeBy(SCROLL_RESTORE_WINDOW_MS + 100)
        composeRule.runOnIdle { assertEquals(100, scroll.value) }
    }

    @Test
    fun aPageAtTheTopStaysThere() {
        val tester = page { rememberRestoredScrollState() }
        recreate(tester)
        insetsArrive()
        composeRule.runOnIdle { assertEquals(0, scroll.value) }
    }
}

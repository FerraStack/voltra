package dev.voltra

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.voltra.ui.PageAboveSnackbar
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The header of a page keeps its whole height under a snackbar on the short landscape window, 800×360 dp at 200 % font:
 * the header sits above the page and above the snackbar, and its text is laid out at no less than its own height. The
 * message is an English stand-in long enough to fill the snackbar's lines.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w800dp-h360dp-land-notnight-mdpi")
class SnackbarHeaderTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val longest = "Import is refused while another import still reads the file. Wait for it to finish, " +
        "then choose the file again. Nothing in the history has changed, and nothing was deleted."

    @Composable
    private fun ShortLandscapeWindow(message: String) {
        val hostState = remember { SnackbarHostState() }
        LaunchedEffect(message) { hostState.showSnackbar(message) }
        CompositionLocalProvider(LocalDensity provides Density(density = 1f, fontScale = 2f)) {
            MaterialTheme {
                Box(Modifier.size(800.dp, 360.dp)) {
                    PageAboveSnackbar(
                        hostState = hostState,
                        header = { Text("Overview", fontSize = 27.sp, modifier = Modifier.testTag("header")) },
                        page = { modifier -> Box(modifier.testTag("page")) {} },
                    )
                }
            }
        }
    }

    @Test
    fun theHeaderStaysWholeAboveTheLongestSnackbarOnTheShortLandscapeWindow() {
        composeRule.setContent { ShortLandscapeWindow(longest) }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("header").assertIsDisplayed()
        composeRule.onNodeWithText(longest).assertIsDisplayed()
        val root = composeRule.onRoot().fetchSemanticsNode().boundsInRoot
        val header = composeRule.onNodeWithTag("header").fetchSemanticsNode().boundsInRoot
        val page = composeRule.onNodeWithTag("page").fetchSemanticsNode().boundsInRoot
        val snackbar = composeRule.onNodeWithText(longest).fetchSemanticsNode().boundsInRoot

        assertTrue("the header ($header) is not above the page ($page)", header.bottom <= page.top + 0.5f)
        assertTrue("the header ($header) overlaps the snackbar ($snackbar)", header.bottom <= snackbar.top + 0.5f)
        assertTrue("the snackbar ($snackbar) ends below the window ($root)", snackbar.bottom <= root.bottom + 0.5f)
        // The title at 27 sp and 200 % font is 54 px tall at this density; a clipped title would measure less.
        assertTrue("the header is shorter than its title ($header)", header.height >= 54f)
    }
}

package dev.voltra

import android.view.KeyEvent as AndroidKeyEvent
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.test.core.app.ActivityScenario
import dev.voltra.ui.ImportDialogs
import dev.voltra.ui.VoltraUiState
import dev.voltra.ui.theme.VoltraTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.util.Locale
import java.util.TimeZone

/**
 * How the import dialogs react to the system's ways of leaving a dialog, and to the keyboard. A dialog is modal: Back
 * and a tap outside it mean "not now" (the summary closes; the Replace confirmation returns to the summary), and
 * neither can ever confirm a Merge or a Replace. Only an activation of the Merge or Replace button does, once. With a
 * hardware keyboard that is Enter on the focused button.
 *
 * Runs in every test run (no screenshots needed). The window is the phone size, which is where the dialogs are used.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class ImportDialogsBehaviourTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    private var scenario: ActivityScenario<ComponentActivity>? = null
    private var previousLocale: Locale? = null
    private var previousZone: TimeZone? = null
    private val calls = java.util.Collections.synchronizedList(ArrayList<String>())
    private var showReplace by mutableStateOf(false)

    @Before
    fun setUp() {
        previousLocale = Locale.getDefault()
        previousZone = TimeZone.getDefault()
        Locale.setDefault(Locale.ENGLISH)
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        calls.clear()
        showReplace = false
        val preview = sampleImportPreview(1_796_000_000_000L)
        scenario = ActivityScenario.launch(ComponentActivity::class.java)
        scenario!!.onActivity { activity ->
            activity.setContent {
                VoltraTheme(darkTheme = false) {
                    ImportDialogs(
                        preview = preview,
                        confirmReplace = showReplace,
                        onDismissImport = { calls.add("dismiss-import") },
                        onDismissReplace = { calls.add("dismiss-replace"); showReplace = false },
                        onRequestReplace = { calls.add("request-replace"); showReplace = true },
                        onConfirm = { calls.add("confirm-$it") },
                    )
                }
            }
        }
        composeRule.waitForIdle()
    }

    @After
    fun tearDown() {
        scenario?.close()
        previousLocale?.let { Locale.setDefault(it) }
        previousZone?.let { TimeZone.setDefault(it) }
    }

    private fun text(id: Int): String = RuntimeEnvironment.getApplication().getString(id)

    private fun dialog(): ComponentDialog = ShadowDialog.getLatestDialog() as ComponentDialog

    private fun back() {
        composeRule.runOnUiThread { dialog().onBackPressedDispatcher.onBackPressed() }
        composeRule.waitForIdle()
    }

    private fun backKey() {
        composeRule.runOnUiThread {
            val d = dialog()
            d.dispatchKeyEvent(AndroidKeyEvent(AndroidKeyEvent.ACTION_DOWN, AndroidKeyEvent.KEYCODE_BACK))
            d.dispatchKeyEvent(AndroidKeyEvent(AndroidKeyEvent.ACTION_UP, AndroidKeyEvent.KEYCODE_BACK))
        }
        composeRule.waitForIdle()
    }

    private fun tapOutside() {
        composeRule.runOnUiThread {
            val d = dialog()
            val down = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_DOWN, -2_000f, -2_000f, 0)
            val up = MotionEvent.obtain(0L, 10L, MotionEvent.ACTION_UP, -2_000f, -2_000f, 0)
            d.window!!.decorView.dispatchTouchEvent(down)
            d.window!!.decorView.dispatchTouchEvent(up)
            down.recycle()
            up.recycle()
        }
        composeRule.waitForIdle()
    }

    private fun enterOn(label: String) {
        // A test window is never given window focus by the system; without it Compose does not hand out keyboard focus.
        composeRule.runOnUiThread { dialog().window!!.decorView.dispatchWindowFocusChanged(true) }
        composeRule.waitForIdle()
        val button = composeRule.onNodeWithText(label)
        button.performSemanticsAction(SemanticsActions.RequestFocus)
        composeRule.waitForIdle()
        button.assertIsFocused()
        button.performKeyInput { pressKey(Key.Enter) }
        composeRule.waitForIdle()
    }

    @Test
    fun backClosesTheSummaryOnceAndConfirmsNothing() {
        back()
        assertEquals(listOf("dismiss-import"), calls.toList())
    }

    @Test
    fun theBackKeyClosesTheSummaryOnceAndConfirmsNothing() {
        backKey()
        assertEquals(listOf("dismiss-import"), calls.toList())
    }

    @Test
    fun aTapOutsideTheSummaryClosesItOnceAndConfirmsNothing() {
        tapOutside()
        assertEquals(listOf("dismiss-import"), calls.toList())
    }

    @Test
    fun enterOnMergeConfirmsAMergeOnceAndEnterOnReplaceEllipsisOnlyAsksForTheConfirmation() {
        enterOn(text(R.string.action_merge))
        assertEquals(listOf("confirm-MERGE"), calls.toList())
        calls.clear()
        enterOn(text(R.string.action_replace_ellipsis))
        // Replace… asks for the separate confirmation; it does not replace anything.
        assertEquals(listOf("request-replace"), calls.toList())
        composeRule.onNodeWithText(text(R.string.dialog_replace_title)).assertIsDisplayed()
    }

    @Test
    fun theReplaceConfirmationReturnsToTheSummaryOnBackAndOnATapOutsideNeverConfirming() {
        showReplace = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText(text(R.string.dialog_replace_title)).assertIsDisplayed()
        back()
        assertEquals(listOf("dismiss-replace"), calls.toList())
        composeRule.onNodeWithText(text(R.string.dialog_import_title)).assertIsDisplayed()
        composeRule.onNodeWithText(text(R.string.dialog_replace_title)).assertDoesNotExist()

        calls.clear()
        showReplace = true
        composeRule.waitForIdle()
        tapOutside()
        assertEquals(listOf("dismiss-replace"), calls.toList())
        composeRule.onNodeWithText(text(R.string.dialog_import_title)).assertIsDisplayed()
    }

    @Test
    fun onlyAnActivationOfReplaceInTheConfirmationReplaces() {
        showReplace = true
        composeRule.waitForIdle()
        enterOn(text(R.string.action_cancel))
        assertEquals(listOf("dismiss-replace"), calls.toList())
        calls.clear()
        showReplace = true
        composeRule.waitForIdle()
        enterOn(text(R.string.action_replace))
        assertEquals(listOf("confirm-REPLACE"), calls.toList())
    }

    @Test
    fun whileTheImportCommitsTheHistoryButtonsAreDisabledAndTheStatusIsShown() {
        scenario!!.onActivity { activity ->
            activity.setContent {
                VoltraTheme(darkTheme = false) { SettingsScreenForTest(VoltraUiState(importBusy = true)) }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(text(R.string.import_committing)).assertExists()
        for (id in listOf(R.string.action_import_backup, R.string.action_export_backup)) {
            composeRule.onNodeWithText(text(id)).assertIsNotEnabled()
        }
    }
}

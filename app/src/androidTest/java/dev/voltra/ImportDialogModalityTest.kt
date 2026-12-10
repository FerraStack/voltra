package dev.voltra

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.compose.runtime.MutableState
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import dev.voltra.ui.NavDestination
import dev.voltra.ui.VoltraUiState
import dev.voltra.ui.VoltraViewModel
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The screen behind the import summary is inert, shown with the system's own input on an emulator: a touch injected at a
 * control of that screen, and a hardware keyboard's traversal and Enter. Both forms of the summary are covered (a
 * backup and a plain sample CSV). Each check has its control: the same touch and the same keys do work the control once
 * the summary is gone.
 *
 * Opt-in (`-e modality 1`, see render-ui-audit.sh): it starts the real app, which records a reading, so it only runs on
 * a disposable emulator. It never presses Merge.
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 34)
class ImportDialogModalityTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val automation get() = runner.uiAutomation
    private var activity: MainActivity? = null
    private lateinit var states: MutableStateFlow<VoltraUiState>
    private lateinit var frames: File

    @Before
    fun setUp() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("modality") == "1")
        // Lets the test see every window, so it can tell which one a node belongs to.
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        frames = File(runner.targetContext.filesDir, "ui-audit/modality").apply { mkdirs() }
        val started = runner.startActivitySync(
            Intent(runner.targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as MainActivity
        activity = started
        runner.runOnMainSync {
            val model = ViewModelProvider(started)[VoltraViewModel::class.java]
            // Stops the activity's own refresh loop; the screen itself stays the app's.
            @Suppress("UNCHECKED_CAST")
            (MainActivity::class.java.getDeclaredField("active").apply { isAccessible = true }
                .get(started) as MutableState<Boolean>).value = false
            @Suppress("UNCHECKED_CAST")
            states = VoltraViewModel::class.java.getDeclaredField("_uiState").apply { isAccessible = true }
                .get(model) as MutableStateFlow<VoltraUiState>
        }
        await("the first reading") { states.value.snapshot != null }
    }

    @After
    fun tearDown() {
        activity?.let { started -> runner.runOnMainSync { started.finish() } }
    }

    private fun text(id: Int): String = runner.targetContext.getString(id)

    private fun previews(): List<Pair<String, ImportPreview>> {
        val now = System.currentTimeMillis()
        val day = HistoryStore.DAY_MS
        val rows = (1..40).map { Observation(now - 3 * day + it * 60_000L, 20 + it, false, false, null, null) }
        val backup = BackupContents(1, HistoryStore.SCHEMA_VERSION, "test", now, 30, rows)
        val plain = backup.copy(formatVersion = 0, retentionDays = null)
        return listOf("backup" to backup, "plain-csv" to plain).map { (name, contents) ->
            name to HistoryBackup.preview(contents, emptyList(), 30, now)
        }
    }

    /** The Settings tab with nothing over it. */
    private fun showSettings() {
        runner.runOnMainSync {
            states.value = states.value.copy(selectedTab = NavDestination.SETTINGS, importPreview = null)
        }
        await("Settings without a dialog") { dialogWindow() == null && node(text(R.string.nav_overview)) != null }
    }

    private fun showSummary(preview: ImportPreview) {
        runner.runOnMainSync { states.value = states.value.copy(importPreview = preview) }
        await("the import summary") { dialogWindow() != null }
        idle()
    }

    /** What nothing done to the summary may change. */
    private fun background() = states.value.let {
        listOf(it.selectedTab, it.themeMode, it.temperatureUnit, it.confirmClearDialog, it.pendingRetentionDays, it.importReading)
    }

    @Test
    fun aTouchAtAControlBehindTheSummaryNeverReachesIt() {
        for ((name, preview) in previews()) {
            showSettings()
            val target = bounds(requireNotNull(node(text(R.string.nav_overview))))
            val before = background()
            showSummary(preview)
            val dialogBottom = textBounds(requireNotNull(dialogWindow())).maxOf { it.bottom }
            assertTrue("$name: the target $target lies below the summary ($dialogBottom)", target.top > dialogBottom)
            screenshot("$name-dialog-over-target")

            tap(target.centerX(), target.centerY())
            await("$name: the touch outside did not close the summary") { states.value.importPreview == null }
            settle("$name: the touch outside")
            assertEquals("$name: the touch reached the screen behind the summary", before, background())

            // Control: the same touch at the same place does work the control without the summary.
            await("$name: the summary window did not go") { dialogWindow() == null }
            tap(target.centerX(), target.centerY())
            await("$name: the control does not react to this touch") { states.value.selectedTab == NavDestination.OVERVIEW }
        }
    }

    @Test
    fun keyboardTraversalAndEnterStayInsideTheSummary() {
        val merge = text(R.string.action_merge)
        val cancel = text(R.string.action_cancel)
        val keys = listOf(
            KeyEvent.KEYCODE_TAB to 0,
            KeyEvent.KEYCODE_TAB to (KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON),
            KeyEvent.KEYCODE_DPAD_DOWN to 0,
            KeyEvent.KEYCODE_DPAD_UP to 0,
            KeyEvent.KEYCODE_DPAD_LEFT to 0,
            KeyEvent.KEYCODE_DPAD_RIGHT to 0,
        )
        for ((name, preview) in previews()) {
            showSettings()
            val before = background()
            showSummary(preview)
            val reached = LinkedHashSet<String>()
            for ((code, meta) in keys) {
                repeat(8) { step ->
                    press(code, meta)
                    val dialog = requireNotNull(dialogWindow()) { "$name: the summary closed during traversal" }
                    val focused = focused()
                    focused.forEach { (window, node) ->
                        assertEquals(
                            "$name: ${KeyEvent.keyCodeToString(code)} #$step put focus on '${label(node)}' behind the summary",
                            dialog.id,
                            window.id,
                        )
                        reached.add(label(node))
                    }
                    assertEquals("$name: a traversal key changed the screen behind", before, background())
                }
            }
            assertTrue("$name: traversal reached Merge and Cancel, got $reached", reached.containsAll(listOf(merge, cancel)))

            tabTo(cancel, "$name: Cancel")
            screenshot("$name-keyboard-focus-in-dialog")
            press(KeyEvent.KEYCODE_ENTER)
            await("$name: Enter on Cancel did not close the summary") { states.value.importPreview == null }
            settle("$name: Enter on Cancel")
            assertEquals("$name: Enter reached the screen behind the summary", before, background())

            // Control: without the summary the same keys reach the screen's own controls and work them.
            await("$name: the summary window did not go") { dialogWindow() == null }
            tabTo(text(R.string.nav_overview), "$name: the control behind")
            press(KeyEvent.KEYCODE_ENTER)
            await("$name: Enter does not work the control") { states.value.selectedTab == NavDestination.OVERVIEW }
        }
    }

    /** Presses Tab until the focused node reads [wanted]. */
    private fun tabTo(wanted: String, what: String) {
        val seen = ArrayList<String>()
        repeat(80) {
            if (focused().any { label(it.second) == wanted }) return
            press(KeyEvent.KEYCODE_TAB)
            seen.addAll(focused().map { label(it.second) })
        }
        throw AssertionError("$what was not reached with Tab; focus visited $seen")
    }

    private fun windows(): List<AccessibilityWindowInfo> {
        automation.clearCache()
        return automation.windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
    }

    private fun tree(root: AccessibilityNodeInfo?): List<AccessibilityNodeInfo> = buildList {
        fun visit(node: AccessibilityNodeInfo) {
            add(node)
            for (i in 0 until node.childCount) node.getChild(i)?.let(::visit)
        }
        root?.let(::visit)
    }

    private fun dialogWindow(): AccessibilityWindowInfo? {
        val title = text(R.string.dialog_import_title)
        return windows().firstOrNull { window -> tree(window.root).any { it.text?.toString() == title } }
    }

    private fun node(label: String): AccessibilityNodeInfo? =
        windows().flatMap { tree(it.root) }.firstOrNull { it.text?.toString() == label && it.isVisibleToUser }

    /** Every node that holds keyboard focus, with the window it is in. The window's own root view is not a control. */
    private fun focused(): List<Pair<AccessibilityWindowInfo, AccessibilityNodeInfo>> = windows().flatMap { window ->
        tree(window.root)
            .filter { it.isFocused && (it.isClickable || it.isEditable || it.rangeInfo != null) }
            .map { window to it }
    }

    private fun label(node: AccessibilityNodeInfo): String =
        tree(node).mapNotNull { (it.text ?: it.contentDescription)?.toString() }.firstOrNull().orEmpty()

    private fun textBounds(window: AccessibilityWindowInfo): List<Rect> =
        tree(window.root).filter { !it.text.isNullOrEmpty() }.map(::bounds)

    private fun bounds(node: AccessibilityNodeInfo) = Rect().apply(node::getBoundsInScreen)

    private fun tap(x: Int, y: Int) {
        val start = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x.toFloat(), y.toFloat(), 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try {
                check(automation.injectInputEvent(event, true))
            } finally {
                event.recycle()
            }
        }
        idle()
    }

    private fun press(code: Int, meta: Int = 0) {
        val start = SystemClock.uptimeMillis()
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            val event = KeyEvent(
                start, SystemClock.uptimeMillis(), action, code, 0, meta,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD,
            )
            check(automation.injectInputEvent(event, true))
        }
        idle()
    }

    private fun screenshot(name: String) {
        val bitmap = requireNotNull(automation.takeScreenshot()) { "No screenshot of $name" }
        File(frames, "$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
    }

    private fun idle() {
        runner.waitForIdleSync()
        automation.waitForIdle(100, 5_000)
    }

    private fun await(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (!condition()) {
            if (SystemClock.uptimeMillis() > deadline) throw AssertionError(message)
            SystemClock.sleep(50)
        }
    }

    /**
     * Returns once everything the main thread had queued before this call has run, and the windows are idle. A touch or
     * a key that the summary did not take has reached the screen behind it by then, so the screen is judged on what it
     * actually did. The wait is observable (a marker posted to the main thread must run) and bounded by [await].
     */
    private fun settle(what: String) {
        val ran = AtomicBoolean(false)
        Handler(Looper.getMainLooper()).post { ran.set(true) }
        await("$what: the main thread did not run its queue") { ran.get() }
        idle()
    }
}

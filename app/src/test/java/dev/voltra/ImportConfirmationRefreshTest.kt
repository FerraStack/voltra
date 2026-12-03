package dev.voltra

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.BatteryManager
import androidx.test.core.app.ApplicationProvider
import dev.voltra.ui.VoltraViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The refresh the app makes after an import, driven through the real confirmation caller
 * ([VoltraViewModel.confirmImport]): a file is picked, the summary is shown at 23:55, the import is confirmed at 00:01
 * and the history it reads back must be the one the summary promised. The clock of the flow is fixed and the recorder
 * reads the same clock (so a reading it takes is stamped with the fixture's time, never the host's), the battery
 * reading the recorder would take is a sticky broadcast (so a refresh that records is visible as a stored row), and
 * the test seam of [BatteryRepository.onSnapshot] shows which snapshots the ViewModel asked for.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ImportConfirmationRefreshTest {
    private lateinit var context: Application
    private lateinit var backupFile: File
    private val dbName = "import-confirmation-refresh-unit-test.db"
    private val now = 1_800_000_000_000L
    private val day = HistoryStore.DAY_MS
    private val midnight = (now / day + 1) * day
    private val lastLocal = midnight - 10 * 60_000L // 23:50
    private val shownAt = midnight - 5 * 60_000L // 23:55
    private val confirmedAt = midnight + 60_000L // 00:01, before the collector has written anything
    private var previousZone: TimeZone? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(dbName)
        backupFile = File(context.cacheDir, "import-confirmation-refresh-backup.csv")
        previousZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        backupFile.delete()
        context.deleteDatabase(dbName)
        previousZone?.let { TimeZone.setDefault(it) }
    }

    private fun obs(time: Long, level: Int) =
        Observation(time = time, level = level, plugged = false, charging = false, counter = null, temperature = null)

    private fun HistoryStore.seed(vararg rows: Pair<Long, Int>) {
        rows.forEach { (time, level) ->
            writableDatabase.execSQL(
                "INSERT INTO samples(time,level,plugged,charging) VALUES (?, ?, 0, 0)",
                arrayOf<Any>(time, level),
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun stickyBattery(level: Int) {
        context.sendStickyBroadcast(
            Intent(Intent.ACTION_BATTERY_CHANGED)
                .putExtra(BatteryManager.EXTRA_LEVEL, level)
                .putExtra(BatteryManager.EXTRA_SCALE, 100),
        )
    }

    /** Completion of work on the IO dispatcher is awaited by condition, never by a fixed delay. */
    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 20_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Timed out waiting for: $what" }
            Thread.sleep(5)
        }
    }

    private class Confirmed(
        val store: HistoryStore,
        val viewModel: VoltraViewModel,
        val snapshotCalls: List<Boolean>,
        val shown: ImportOutcome,
        val rowsBeforeConfirm: List<Observation>,
    )

    /**
     * Picks a backup, shows its summary at 23:55 and confirms a Merge at 00:01. With [failFirstSnapshot] the first
     * snapshot the ViewModel asks for after the commit throws once. [verify] runs once everything has settled.
     */
    private fun confirmedMerge(failFirstSnapshot: Boolean, expectedSnapshots: Int, verify: (Confirmed) -> Unit) {
        val calls = CopyOnWriteArrayList<Boolean>()
        var clockMs = shownAt
        val store = HistoryStore(context, dbName)
        // The recorder reads the same fixture clock as the import flow, so a reading an ordinary refresh takes is
        // stamped 23:55 or 00:01 like everything else here, never with the host's time.
        val repository = BatteryRepository(context, store, ownsStore = true, clock = { clockMs })
        try {
            stickyBattery(70) // what a recording refresh would read right now
            val viewModel = VoltraViewModel(context, repository) { clockMs }
            waitUntil("the first refresh") { viewModel.uiState.value.snapshot != null }
            // The app's own first refresh recorded this reading (at 23:55 of the fixture clock); start from a known history.
            store.clear()
            store.seed(midnight - 3 * day to 50, lastLocal to 45)
            backupFile.bufferedWriter().use { writer ->
                HistoryBackup.write(
                    writer,
                    BackupContents(1, HistoryStore.SCHEMA_VERSION, null, now, 30, listOf(obs(midnight - 2 * day, 55))),
                )
            }

            viewModel.onImportFilePicked(Uri.fromFile(backupFile))
            waitUntil("the summary") { viewModel.uiState.value.importPreview != null }
            val shown = viewModel.uiState.value.importPreview!!.merge
            assertEquals(TimeRange(midnight - 3 * day, lastLocal), shown.resultRange)
            val rowsBeforeConfirm = store.observations()

            calls.clear()
            repository.onSnapshot = { record ->
                calls.add(record)
                if (failFirstSnapshot && calls.size == 1) throw IllegalStateException("the first snapshot fails once")
            }
            clockMs = confirmedAt
            viewModel.confirmImport()
            waitUntil("the import and the refresh after it") {
                val state = viewModel.uiState.value
                !state.importBusy &&
                    calls.size >= expectedSnapshots &&
                    state.snapshot?.observations == store.observations() &&
                    store.observations().size == rowsBeforeConfirm.size + 1
            }
            verify(Confirmed(store, viewModel, calls.toList(), shown, rowsBeforeConfirm))
        } finally {
            repository.onSnapshot = null
            repository.close()
        }
    }

    private fun assertPromisedHistory(c: Confirmed) {
        val promised = ImportPlanner.rangeOf(c.store.observations())
        assertEquals("the history covers exactly the dates the summary promised", c.shown.resultRange, promised)
        assertEquals(
            "the history the user sees is the stored one",
            c.store.observations(),
            c.viewModel.uiState.value.snapshot?.observations,
        )
        assertTrue("no reading was recorded at 00:01", c.store.observations().none { it.level == 70 })
        assertEquals(listOf(50, 55, 45), c.store.observations().map { it.level })
    }

    @Test
    fun theRefreshAfterAConfirmedMergeReadsWithoutRecording() {
        confirmedMerge(failFirstSnapshot = false, expectedSnapshots = 1) { c ->
            assertEquals("one read-only snapshot, nothing else", listOf(false), c.snapshotCalls)
            assertPromisedHistory(c)
        }
    }

    @Test
    fun whenTheFirstSnapshotAfterTheCommitFailsTheRecoveryIsStillReadOnly() {
        confirmedMerge(failFirstSnapshot = true, expectedSnapshots = 2) { c ->
            assertEquals("the failed read and its retry are both read-only", listOf(false, false), c.snapshotCalls)
            assertPromisedHistory(c)
            assertNotNull(c.viewModel.uiState.value.snapshot)
        }
    }

    @Test
    fun anOrdinaryRefreshDoesRecordTheCurrentReadingAtTheFixtureClock() {
        // The control for the two tests above: the same flow with an ordinary refresh does store the sticky reading,
        // stamped 00:01 by the fixture clock (the recorder is on it), and that is exactly what moves the history to
        // the next day, which the refresh after an import must not do.
        confirmedMerge(failFirstSnapshot = false, expectedSnapshots = 1) { c ->
            val before = c.store.observations()
            assertEquals(listOf(50, 55, 45), before.map { it.level })
            c.viewModel.refresh()
            waitUntil("an ordinary refresh to record") { c.store.observations().size == before.size + 1 }
            val rows = c.store.observations()
            assertEquals("the earlier rows are untouched", before, rows.take(before.size))
            assertEquals(70, rows.last().level)
            assertEquals("the reading is stamped by the fixture clock, 00:01", confirmedAt, rows.last().time)
            assertTrue(
                "an ordinary refresh moves the history to another day than the summary promised",
                !sameDays(c.shown.resultRange, ImportPlanner.rangeOf(rows), TimeZone.getDefault()),
            )
        }
    }
}

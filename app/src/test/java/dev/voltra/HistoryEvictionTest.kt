package dev.voltra

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * What the recorder does with the table after an import: which rows go first at the cap (merge), and whether a
 * Replace can report success and then lose every row it restored (retention boundary). Temporary databases only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HistoryEvictionTest {
    private lateinit var context: Application
    private val dbName = "history-eviction-unit-test.db"
    private val now = 1_800_000_000_000L
    private val day = HistoryStore.DAY_MS
    private val minute = 60_000L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(dbName)
    }

    @After
    fun tearDown() {
        context.deleteDatabase(dbName)
    }

    private fun obs(time: Long, level: Int) =
        Observation(time = time, level = level, plugged = false, charging = false, counter = null, temperature = null)

    private fun reading(time: Long, level: Int) = Reading(
        level = level,
        charging = false,
        full = false,
        plugged = false,
        screenOn = true,
        temperature = null,
        voltage = null,
        current = null,
        averageCurrent = null,
        energyNwh = null,
        counter = null,
        status = BatteryHealthStatus.UNKNOWN,
        source = PowerSource.BATTERY,
        chargeMinutes = null,
        cycles = null,
        time = time,
    )

    private fun HistoryStore.seed(vararg rows: Pair<Long, Int>) {
        rows.forEach { (time, level) ->
            writableDatabase.execSQL(
                "INSERT INTO samples(time,level,plugged,charging) VALUES (?, ?, 0, 0)",
                arrayOf<Any>(time, level),
            )
        }
    }

    // --- finding: a merge must not make ordinary collection evict local history early -------------------------------

    @Test
    fun collectionAtTheCapEvictsMergedRowsBeforeAnyLocalRowSurvivingWithoutTheMerge() {
        for (backupRetention in listOf<Int?>(30, null)) {
            context.deleteDatabase(dbName)
            HistoryStore(context, dbName).use { store ->
                store.seed(now - 20 * day to 11) // survives 30-day retention without any import
                val local = store.observations().single()
                val incoming = (0 until ImportPlanner.CAPACITY - 1).map { obs(now - 19 * day + it * minute, 22) }
                val result = store.importSamples(incoming, ImportMode.MERGE, backupRetention, now)
                assertEquals("retention=$backupRetention", ImportPlanner.CAPACITY, result.totalAfter)
                // Several live saves, each at least five minutes after the last: the first fills the table, the next
                // ones are over the cap and evict.
                for (i in 0 until 4) {
                    store.record(reading(now + i * 10 * minute, 40 + i))
                    val rows = store.observations()
                    assertTrue("save $i, retention=$backupRetention", rows.size <= HistoryStore.MAX_SAMPLES)
                    assertEquals("save $i, retention=$backupRetention: the local row is still there", local, rows.first())
                }
                val after = store.observations()
                assertEquals(HistoryStore.MAX_SAMPLES, after.size)
                // What went instead: the three oldest merged rows (saves 1..3 each evicted one; save 0 only filled up).
                assertEquals(listOf(40, 41, 42, 43), after.takeLast(4).map { it.level })
                assertEquals(incoming[3], after[1])
            }
        }
    }

    @Test
    fun rowsAnEarlierMergeAddedStayFirstInLineAfterALaterMerge() {
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 20 * day to 11)
            val first = (0 until 10_000).map { obs(now - 19 * day + it * minute, 22) }
            store.importSamples(first, ImportMode.MERGE, 30, now)
            val second = (0 until 9_000).map { obs(now - 9 * day + it * minute, 33) }
            store.importSamples(second, ImportMode.MERGE, 30, now)
            val local = store.observations().first { it.level == 11 }
            // Fill the table with the device's own readings and overflow it by several rows.
            for (i in 0 until 1_005) {
                store.record(reading(now + i * 10 * minute, if (i % 2 == 0) 50 else 51))
            }
            val rows = store.observations()
            assertEquals(HistoryStore.MAX_SAMPLES, rows.size)
            assertTrue("the local row outlives every merged row it was pushed against", local in rows)
            // Exactly the six oldest rows of the first merge went (20,006 rows were offered to a 20,000-row table).
            assertEquals(0, rows.count { it.level == 22 && it.time <= now - 19 * day + 5 * minute })
            assertEquals(1, rows.count { it.level == 22 && it.time == now - 19 * day + 6 * minute })
        }
    }

    @Test
    fun withNothingImportedTheRecorderStillEvictsTheOldestRowFirst() {
        HistoryStore(context, dbName).use { store ->
            store.writableDatabase.beginTransaction()
            try {
                val statement = store.writableDatabase.compileStatement(
                    "INSERT INTO samples(time,level,plugged,charging) VALUES (?, 5, 0, 0)",
                )
                for (i in 0 until HistoryStore.MAX_SAMPLES) {
                    statement.clearBindings()
                    statement.bindLong(1, now - (HistoryStore.MAX_SAMPLES - i) * minute)
                    statement.executeInsert()
                }
                statement.close()
                store.writableDatabase.setTransactionSuccessful()
            } finally {
                store.writableDatabase.endTransaction()
            }
            val before = store.observations()
            store.record(reading(now, 60))
            val after = store.observations()
            assertEquals(HistoryStore.MAX_SAMPLES, after.size)
            assertEquals(before[1], after.first())
            assertEquals(60, after.last().level)
        }
    }

    @Test
    fun aVersionSixDatabaseUpgradesKeepingItsRowsAsNotImported() {
        val path = context.getDatabasePath(dbName)
        path.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(path, null).use { db ->
            db.execSQL(
                "CREATE TABLE samples (id INTEGER PRIMARY KEY AUTOINCREMENT, time INTEGER NOT NULL, level INTEGER NOT NULL, " +
                    "plugged INTEGER NOT NULL, charging INTEGER NOT NULL, counter INTEGER, temperature REAL, screen_on INTEGER, " +
                    "plug_type INTEGER, current_ua INTEGER, voltage_mv INTEGER)",
            )
            db.execSQL("CREATE INDEX samples_time ON samples(time)")
            db.execSQL("CREATE TABLE history_settings (key TEXT PRIMARY KEY, value INTEGER NOT NULL)")
            db.execSQL("INSERT INTO samples(time,level,plugged,charging) VALUES (${now - day},42,0,0)")
            db.version = 6
        }
        HistoryStore(context, dbName).use { store ->
            assertEquals(listOf(42), store.observations().map { it.level })
            assertEquals(HistoryStore.DB_VERSION, store.readableDatabase.version)
            store.readableDatabase.rawQuery("SELECT imported FROM samples", null).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(0, c.getInt(0))
            }
            // And the upgraded store merges and records like a new one.
            store.importSamples(listOf(obs(now - 2 * day, 7)), ImportMode.MERGE, 30, now)
            store.record(reading(now, 60))
            assertEquals(listOf(7, 42, 60), store.observations().map { it.level })
        }
    }

    // --- finding: Replace must not succeed and then lose everything it restored ---------------------------------------

    @Test
    fun replaceWhoseOnlyRowSitsOnTheRetentionBoundaryIsRefusedAndDeletesNothing() {
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 3 * day to 50, now - day to 60)
            val before = store.observations()
            val boundary = obs(now - 7 * day, 70) // exactly at the edge of a 7-day window at the moment of the import
            val e = assertThrows(ImportException::class.java) {
                store.importSamples(listOf(boundary), ImportMode.REPLACE, 7, now)
            }
            assertEquals(ImportRefusal.NOTHING_TO_RESTORE, e.reason)
            assertEquals(before, store.observations())
            assertEquals(30, store.retentionDays())
        }
    }

    @Test
    fun theSameBoundaryRowIsNotCountedAsKeptByThePreview() {
        val contents = BackupContents(1, HistoryStore.SCHEMA_VERSION, null, now, 7, listOf(obs(now - 7 * day, 70)))
        val preview = HistoryBackup.preview(contents, listOf(obs(now - day, 60)), 30, now)
        assertEquals(0, preview.replace!!.stored)
        assertEquals(1, preview.replace!!.outsideRetention)
        // A merge keeps the larger of the two windows (30 days), so the same row is fine there.
        assertEquals(1, preview.merge.stored)
    }

    @Test
    fun aReplacedRowThatClearsTheSurvivalMarginIsStillThereAfterTheFollowUpSave() {
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 3 * day to 50)
            val keep = obs(now - 7 * day + ImportPlanner.SURVIVAL_MARGIN_MS, 70)
            val result = store.importSamples(listOf(keep), ImportMode.REPLACE, 7, now)
            assertEquals(1, result.stored)
            // The save the app makes right after an import, one millisecond later.
            store.record(reading(now + 1, 55))
            assertEquals(listOf(70, 55), store.observations().map { it.level })
        }
    }

    @Test
    fun replaceWithSeveralBoundaryRowsKeepsOnlyRowsThatSurviveTheFollowUpSave() {
        HistoryStore(context, dbName).use { store ->
            store.seed(now - day to 60)
            val rows = listOf(
                obs(now - 7 * day, 1), // on the edge: would be pruned by the follow-up save
                obs(now - 7 * day + ImportPlanner.SURVIVAL_MARGIN_MS - 1, 2), // just inside the margin
                obs(now - 7 * day + ImportPlanner.SURVIVAL_MARGIN_MS, 3),
                obs(now - 6 * day, 4),
            )
            val result = store.importSamples(rows, ImportMode.REPLACE, 7, now)
            assertEquals(2, result.stored)
            assertEquals(2, result.outsideRetention)
            store.record(reading(now + 1, 55))
            assertEquals(listOf(3, 4, 55), store.observations().map { it.level })
        }
    }

    // --- finding: a collector queued behind an import that is rolled back after it wrote ----------------------------

    private fun await(latch: CountDownLatch, what: String) =
        assertTrue("timed out waiting for $what", latch.await(20, TimeUnit.SECONDS))

    /**
     * Runs [runImport] on its own thread and parks it inside the transaction after its rows were written
     * ([HistoryStore.afterWritesInTransaction]) so it holds the write lock. A collector thread then starts a save; the
     * store reports when that save asks for the lock, so the test knows a writer is really contending. Returns what
     * each thread did and the order of the events.
     */
    private class Contention(
        val importFailure: Throwable?,
        val collectorFailure: Throwable?,
        val collectorFinishedBeforeRelease: Boolean,
        val events: List<String>,
    )

    private fun importWithCollectorContending(store: HistoryStore, failAfterWrites: Boolean, runImport: () -> Unit): Contention {
        val events = java.util.Collections.synchronizedList(ArrayList<String>())
        val parked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val collectorAsked = CountDownLatch(1)
        val collectorDone = CountDownLatch(1)
        val importFailure = AtomicReference<Throwable?>(null)
        val collectorFailure = AtomicReference<Throwable?>(null)
        store.afterWritesInTransaction = {
            events.add("import-wrote")
            parked.countDown()
            check(release.await(20, TimeUnit.SECONDS)) { "test barrier was never released" }
            if (failAfterWrites) throw IllegalStateException("injected failure after writes")
        }
        store.onRecordAttempt = {
            events.add("collector-asked-for-lock")
            collectorAsked.countDown()
        }
        val importer = Thread {
            try {
                runImport()
            } catch (t: Throwable) {
                importFailure.set(t)
            }
        }.apply { isDaemon = true }
        val collector = Thread {
            try {
                store.record(reading(now, 58))
            } catch (t: Throwable) {
                collectorFailure.set(t)
            } finally {
                events.add("collector-done")
                collectorDone.countDown()
            }
        }.apply { isDaemon = true }
        var finishedEarly = false
        try {
            importer.start()
            await(parked, "the import to write its rows")
            collector.start()
            await(collectorAsked, "the collector to ask for the write lock")
            // A collector that was not blocked finishes in microseconds; this one must still be waiting, and the rows
            // the parked import wrote must not be visible to it or to anyone else yet.
            finishedEarly = collectorDone.await(500, TimeUnit.MILLISECONDS)
            assertEquals(
                "an uncommitted import is invisible to readers",
                0,
                store.readableDatabase.rawQuery("SELECT COUNT(*) FROM samples WHERE time = ?", arrayOf(now.toString())).use {
                    it.moveToFirst()
                    it.getInt(0)
                },
            )
            events.add("released")
        } finally {
            release.countDown()
            importer.join(20_000)
            collector.join(20_000)
            store.afterWritesInTransaction = null
            store.onRecordAttempt = null
        }
        assertFalse("importer finished", importer.isAlive)
        assertFalse("collector finished", collector.isAlive)
        return Contention(importFailure.get(), collectorFailure.get(), finishedEarly, events.toList())
    }

    @Test
    fun aCollectorQueuedBehindAnImportThatFailsAfterWritingStillSavesExactlyOnce() {
        for (mode in ImportMode.values()) {
            context.deleteDatabase(dbName)
            HistoryStore(context, dbName).use { store ->
                store.seed(now - 3 * day to 50, now - 2 * day to 60)
                val local = store.observations()
                val outcome = importWithCollectorContending(store, failAfterWrites = true) {
                    store.importSamples(listOf(obs(now - day, 65), obs(now - 2 * day - minute, 55)), mode, 7, now)
                }
                assertTrue(mode.name, outcome.importFailure is IllegalStateException)
                assertEquals(mode.name, "injected failure after writes", outcome.importFailure?.message)
                assertEquals(mode.name, null, outcome.collectorFailure)
                assertFalse(mode.name + ": the collector was waiting for the lock", outcome.collectorFinishedBeforeRelease)
                assertEquals(
                    mode.name,
                    listOf("import-wrote", "collector-asked-for-lock", "released", "collector-done"),
                    outcome.events,
                )
                val after = store.observations()
                // The rolled-back import left nothing: its rows and its retention change are gone.
                assertEquals(mode.name, local, after.take(local.size))
                assertEquals(mode.name, local.size + 1, after.size)
                assertEquals(mode.name, 1, after.count { it.time == now })
                assertEquals(mode.name, 0, after.count { it.level == 65 || it.level == 55 })
                assertEquals(mode.name, 30, store.retentionDays())
            }
        }
    }

    @Test
    fun aCollectorQueuedBehindACommittingMergeSavesExactlyOnceAndKeepsEveryLocalRow() {
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 3 * day to 50, now - 2 * day to 60)
            val local = store.observations()
            val incoming = listOf(obs(now - 2 * day - 1_000L, 55), obs(now - day, 65))
            val outcome = importWithCollectorContending(store, failAfterWrites = false) {
                store.importSamples(incoming, ImportMode.MERGE, 30, now)
            }
            assertEquals(null, outcome.importFailure)
            assertEquals(null, outcome.collectorFailure)
            assertFalse(outcome.collectorFinishedBeforeRelease)
            assertEquals(listOf("import-wrote", "collector-asked-for-lock", "released", "collector-done"), outcome.events)
            val after = store.observations()
            assertEquals(local, after.filter { it in local })
            assertEquals(1, after.count { it.time == now })
            assertEquals(local.size + incoming.size + 1, after.size)
        }
    }
}

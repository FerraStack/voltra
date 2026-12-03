package dev.voltra

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseLockedException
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
    fun rowsAnEarlierMergeAddedRankAheadOfTheRowsALaterMergeAdds() {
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
            // Rows already stored before the second merge all stay; the six oldest rows of the second merge went
            // (20,006 rows were offered to a 20,000-row table).
            assertEquals(10_000, rows.count { it.level == 22 })
            assertEquals(0, rows.count { it.level == 33 && it.time <= now - 9 * day + 5 * minute })
            assertEquals(1, rows.count { it.level == 33 && it.time == now - 9 * day + 6 * minute })
            assertEquals(9_000 - 6, rows.count { it.level == 33 })
        }
    }

    /**
     * The reviewer's scenario: one local row, one row an earlier Merge restored, a second Merge of 19,997 newer rows,
     * then two qualifying saves. [secondMerge] switches the second Merge off for the control run.
     */
    private fun runSecondMergeScenario(secondMerge: Boolean): List<Observation> {
        context.deleteDatabase(dbName)
        return HistoryStore(context, dbName).use { store ->
            store.seed(now - 28 * day to 11)
            store.importSamples(listOf(obs(now - 27 * day, 22)), ImportMode.MERGE, 30, now)
            if (secondMerge) {
                val newer = (0 until ImportPlanner.CAPACITY - 2).map { obs(now - 25 * day + it * minute, 33) }
                assertEquals(19_997, newer.size)
                assertEquals(19_997, store.importSamples(newer, ImportMode.MERGE, 30, now).stored)
            }
            store.record(reading(now + 10 * minute, 50))
            store.record(reading(now + 20 * minute, 51))
            store.observations()
        }
    }

    @Test
    fun aSecondMergeNeverEvictsARowThatWasAlreadyStoredAndSurvivesWithoutIt() {
        val control = runSecondMergeScenario(secondMerge = false)
        val withMerge = runSecondMergeScenario(secondMerge = true)
        assertEquals(4, control.size) // nothing is evicted without the second merge
        val preExisting = control.filter { it.level in listOf(11, 22) }
        assertEquals(2, preExisting.size)
        assertEquals(HistoryStore.MAX_SAMPLES, withMerge.size)
        preExisting.forEach { assertTrue("pre-existing row $it survives the second merge", it in withMerge) }
        // The second save did evict, and it took a row the second merge added (its oldest one), not an older row.
        assertTrue(withMerge.none { it.level == 33 && it.time == now - 25 * day })
        assertEquals(listOf(50, 51), withMerge.takeLast(2).map { it.level })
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
            assertTrue("the eviction index exists after the upgrade", indexNames(store).contains("samples_evict"))
            // And the upgraded store merges and records like a new one.
            store.importSamples(listOf(obs(now - 2 * day, 7)), ImportMode.MERGE, 30, now)
            store.record(reading(now, 60))
            assertEquals(listOf(7, 42, 60), store.observations().map { it.level })
        }
    }

    private fun indexNames(store: HistoryStore): List<String> =
        store.readableDatabase.rawQuery("SELECT name FROM sqlite_master WHERE type = 'index'", null).use { c ->
            generateSequence { if (c.moveToNext()) c.getString(0) else null }.toList()
        }

    @Test
    fun aVersionSevenDatabaseKeepsItsRowsAndImportMarksAndGainsTheIndex() {
        val path = context.getDatabasePath(dbName)
        path.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(path, null).use { db ->
            db.execSQL(
                "CREATE TABLE samples (id INTEGER PRIMARY KEY AUTOINCREMENT, time INTEGER NOT NULL, level INTEGER NOT NULL, " +
                    "plugged INTEGER NOT NULL, charging INTEGER NOT NULL, counter INTEGER, temperature REAL, screen_on INTEGER, " +
                    "plug_type INTEGER, current_ua INTEGER, voltage_mv INTEGER, imported INTEGER NOT NULL DEFAULT 0)",
            )
            db.execSQL("CREATE INDEX samples_time ON samples(time)")
            db.execSQL("CREATE TABLE history_settings (key TEXT PRIMARY KEY, value INTEGER NOT NULL)")
            db.execSQL("INSERT INTO history_settings(key, value) VALUES ('retention_days', 90), ('last_recorded_ms', ${now - day})")
            db.execSQL("INSERT INTO samples(time,level,plugged,charging,imported) VALUES (${now - 3 * day},41,0,0,0)")
            db.execSQL("INSERT INTO samples(time,level,plugged,charging,imported) VALUES (${now - 2 * day},42,0,0,1)")
            db.execSQL("INSERT INTO samples(time,level,plugged,charging,imported) VALUES (${now - day},43,0,0,0)")
            db.version = 7
        }
        HistoryStore(context, dbName).use { store ->
            assertEquals(HistoryStore.DB_VERSION, store.readableDatabase.version)
            assertEquals(listOf(41, 42, 43), store.observations().map { it.level })
            assertEquals(90, store.retentionDays())
            val marks = store.readableDatabase.rawQuery("SELECT imported FROM samples ORDER BY id", null).use { c ->
                generateSequence { if (c.moveToNext()) c.getInt(0) else null }.toList()
            }
            assertEquals(listOf(0, 1, 0), marks)
            assertEquals("only the row a merge marked as imported is not local", listOf(1, 0, 1), localFlags(store))
            assertTrue(indexNames(store).contains("samples_evict"))
            assertTrue(indexNames(store).contains("samples_local"))
            val leftover = store.readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM history_settings WHERE key = 'last_recorded_ms'",
                null,
            ).use { it.moveToFirst(); it.getInt(0) }
            assertEquals("the version-7 recorder marker is gone", 0, leftover)
            // A later merge numbers its rows after the generation already in the file.
            store.importSamples(listOf(obs(now - day - 12 * 60 * minute, 44)), ImportMode.MERGE, 90, now)
            val after = store.readableDatabase.rawQuery("SELECT level, imported FROM samples ORDER BY id", null).use { c ->
                generateSequence { if (c.moveToNext()) c.getInt(0) to c.getInt(1) else null }.toList()
            }
            assertEquals(listOf(41 to 0, 42 to 1, 44 to 2, 43 to 0), after)
        }
    }

    @Test
    fun theRecorderLookupsAreServedByTheIndexNotAScanAndSort() {
        HistoryStore(context, dbName).use { store ->
            store.seed(now - day to 5)
            fun plan(sql: String): String =
                store.readableDatabase.rawQuery("EXPLAIN QUERY PLAN $sql", null).use { c ->
                    generateSequence { if (c.moveToNext()) c.getString(c.getColumnIndexOrThrow("detail")) else null }
                        .joinToString(" | ")
                }
            val eviction = plan("SELECT id FROM samples ORDER BY imported DESC, id ASC LIMIT 3")
            assertTrue(eviction, eviction.contains("samples_evict"))
            assertTrue(eviction, !eviction.contains("TEMP B-TREE"))
            val latestLocal = plan("SELECT time FROM samples WHERE local = 1 ORDER BY id DESC LIMIT 1")
            assertTrue(latestLocal, latestLocal.contains("samples_local"))
            assertTrue(latestLocal, !latestLocal.contains("TEMP B-TREE"))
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
    fun aReplacedRowThatClearsTheRestoreGraceIsStillThereAfterTheFollowUpSave() {
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 3 * day to 50)
            val keep = obs(now - 7 * day + ImportPlanner.RESTORE_GRACE_MS, 70)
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
                obs(now - 7 * day + ImportPlanner.RESTORE_GRACE_MS - 1, 2), // one millisecond short of the grace
                obs(now - 7 * day + ImportPlanner.RESTORE_GRACE_MS, 3),
                obs(now - 6 * day, 4),
            )
            val result = store.importSamples(rows, ImportMode.REPLACE, 7, now)
            assertEquals(2, result.stored)
            assertEquals(2, result.outsideRetention)
            store.record(reading(now + 1, 55))
            assertEquals(listOf(3, 4, 55), store.observations().map { it.level })
        }
    }

    @Test
    fun aRestoredRowSurvivesEveryCollectorSaveInsideTheGraceAndAgesOutLikeAnyOtherAfterIt() {
        // The row is dated exactly at the edge the plan keeps (retention edge plus the restore grace). However many
        // readings the collector saves in the next 40 minutes, and however many minutes after the import the first one
        // comes, the plain retention rule leaves it in place: nothing depends on "the first save".
        for (stepMs in listOf(0L, 1L, minute, 3 * minute, 40 * minute)) {
            context.deleteDatabase(dbName)
            HistoryStore(context, dbName).use { store ->
                store.seed(now - 3 * day to 50)
                val restored = obs(now - 7 * day + ImportPlanner.RESTORE_GRACE_MS, 70)
                val result = store.importSamples(listOf(restored), ImportMode.REPLACE, 7, now)
                assertEquals("step=$stepMs", 1, result.stored)
                val firstSave = now + 5_000L + stepMs
                store.record(reading(firstSave, 55))
                store.record(reading(firstSave + 15_000L, 54))
                store.record(reading(firstSave + 10 * minute, 53))
                assertTrue("step=$stepMs: the row the import said it restored is still there", restored in store.observations())
                // Past the grace it ages out by the same rule as every other row.
                store.record(reading(now + ImportPlanner.RESTORE_GRACE_MS + 10 * minute, 52))
                assertTrue("step=$stepMs: later it is pruned like any row", restored !in store.observations())
            }
        }
    }

    @Test
    fun aReplaceNearTheRetentionEdgeKeepsExactlyWhatThePreviewPromisedThroughReopenAndTwoSaves() {
        // Seven-day retention. Row "edge" is two minutes inside the window at the import: the old plan counted it as
        // restored, and the second save after reopening pruned it. Now the preview refuses it, before anything is
        // deleted, and every row it promises is still there after the reopen and both saves.
        val edge = obs(now - 7 * day + 2 * minute, 71)
        val kept = obs(now - 7 * day + ImportPlanner.RESTORE_GRACE_MS + 2 * minute, 72)
        val fresh = obs(now - day, 73)
        val contents = BackupContents(1, HistoryStore.SCHEMA_VERSION, null, now, 7, listOf(edge, kept, fresh))
        var store = HistoryStore(context, dbName)
        try {
            store.seed(now - 3 * day to 50)
            val before = store.observations()
            val shown = HistoryBackup.preview(contents, before, store.retentionDays(), now).replace!!
            assertEquals("the refused row is counted in the preview", 1, shown.outsideRetention)
            assertEquals(2, shown.stored)
            assertEquals(1, shown.existingLost)
            assertEquals("showing the preview deletes nothing", before, store.observations())

            val result = store.importSamples(contents.samples, ImportMode.REPLACE, 7, now, expected = shown)
            assertEquals(shown, result)
            assertEquals(listOf(72, 73), store.observations().map { it.level })

            // The app is reopened three minutes later; the collector saves two different levels 15 seconds apart.
            store.close()
            store = HistoryStore(context, dbName)
            store.record(reading(now + 3 * minute, 55))
            store.record(reading(now + 3 * minute + 15_000L, 54))
            assertEquals(
                "the outcome is what the preview promised: its rows and the two saves, nothing lost",
                listOf(72, 73, 55, 54),
                store.observations().map { it.level },
            )
        } finally {
            store.close()
        }
    }

    @Test
    fun aReplaceWhoseOnlyRowIsInsideTheGraceEdgeIsRefusedBeforeAnythingIsDeleted() {
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 3 * day to 50, now - day to 60)
            val before = store.observations()
            val edge = obs(now - 7 * day + 2 * minute, 70)
            val e = assertThrows(ImportException::class.java) {
                store.importSamples(listOf(edge), ImportMode.REPLACE, 7, now)
            }
            assertEquals(ImportRefusal.NOTHING_TO_RESTORE, e.reason)
            assertEquals(before, store.observations())
            assertEquals(30, store.retentionDays())
        }
    }

    @Test
    fun aMergeKeepsWhatItAddedThroughAnyNumberOfSavesInsideTheGrace() {
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 3 * day to 50)
            val edge = obs(now - 30 * day + ImportPlanner.RESTORE_GRACE_MS, 70)
            assertEquals(1, store.importSamples(listOf(edge), ImportMode.MERGE, 30, now).stored)
            store.record(reading(now + 10 * minute, 55))
            store.record(reading(now + 10 * minute + 15_000L, 54))
            assertTrue(edge in store.observations())
        }
    }

    private fun localFlags(store: HistoryStore): List<Int> =
        store.readableDatabase.rawQuery("SELECT local FROM samples ORDER BY id", null).use { c ->
            generateSequence { if (c.moveToNext()) c.getInt(0) else null }.toList()
        }

    /** (eviction generation, local flag) of every stored row, in storage order. */
    private fun origins(store: HistoryStore): List<Pair<Int, Int>> =
        store.readableDatabase.rawQuery("SELECT imported, local FROM samples ORDER BY id", null).use { c ->
            generateSequence { if (c.moveToNext()) c.getInt(0) to c.getInt(1) else null }.toList()
        }

    @Test
    fun aVersionEightDatabaseGainsTheLocalColumnAndItsIndexAndKeepsItsRows() {
        val path = context.getDatabasePath(dbName)
        path.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(path, null).use { db ->
            db.execSQL(
                "CREATE TABLE samples (id INTEGER PRIMARY KEY AUTOINCREMENT, time INTEGER NOT NULL, level INTEGER NOT NULL, " +
                    "plugged INTEGER NOT NULL, charging INTEGER NOT NULL, counter INTEGER, temperature REAL, screen_on INTEGER, " +
                    "plug_type INTEGER, current_ua INTEGER, voltage_mv INTEGER, imported INTEGER NOT NULL DEFAULT 0)",
            )
            db.execSQL("CREATE INDEX samples_time ON samples(time)")
            db.execSQL("CREATE INDEX samples_evict ON samples(imported DESC, id ASC)")
            db.execSQL("CREATE TABLE history_settings (key TEXT PRIMARY KEY, value INTEGER NOT NULL)")
            db.execSQL("INSERT INTO history_settings(key, value) VALUES ('retention_days', 90)")
            db.execSQL("INSERT INTO samples(time,level,plugged,charging,imported) VALUES (${now - 4 * day},41,0,0,0)")
            db.execSQL("INSERT INTO samples(time,level,plugged,charging,imported) VALUES (${now - 3 * day},42,0,0,1)")
            db.execSQL("INSERT INTO samples(time,level,plugged,charging,imported) VALUES (${now - 2 * day},43,0,0,0)")
            db.execSQL("INSERT INTO samples(time,level,plugged,charging,imported) VALUES (${now - day},44,0,0,2)")
            db.version = 8
        }
        HistoryStore(context, dbName).use { store ->
            assertEquals(HistoryStore.DB_VERSION, store.readableDatabase.version)
            assertEquals(listOf(41, 42, 43, 44), store.observations().map { it.level })
            assertEquals(90, store.retentionDays())
            assertEquals(listOf(0 to 1, 1 to 0, 0 to 1, 2 to 0), origins(store))
            assertTrue(indexNames(store).containsAll(listOf("samples_evict", "samples_local", "samples_time")))
            assertEquals(listOf(41, 43), store.storedRows().localObservations.map { it.level })
            // The upgraded store records like a new one, and the new row is local.
            store.record(reading(now, 60))
            assertEquals(listOf(0 to 1, 1 to 0, 0 to 1, 2 to 0, 0 to 1), origins(store))
        }
    }

    // --- two imports minutes apart: both restored rows are subject to the plain retention rule only ---------------

    @Test
    fun rowsOfTwoImportsMinutesApartBothSurviveTheSavesThatFollowAndAgeOutLikeAnyRow() {
        // Seven-day retention. The first import restores a row on the edge the plan keeps; three minutes later a second
        // import adds another. The collector's saves after that (with the database closed and reopened in between, in
        // every combination) prune by the plain rule, which leaves both rows in place inside the grace.
        val laterNow = now + 3 * minute
        val firstRow = obs(now - 7 * day + ImportPlanner.RESTORE_GRACE_MS, 61)
        val secondRow = obs(laterNow - 7 * day + ImportPlanner.RESTORE_GRACE_MS, 62)
        for (first in ImportMode.values()) {
            for ((reopenBetween, reopenBeforeSave) in listOf(false to false, true to false, false to true, true to true)) {
                val label = "first=$first reopenBetween=$reopenBetween reopenBeforeSave=$reopenBeforeSave"
                context.deleteDatabase(dbName)
                var store = HistoryStore(context, dbName)
                try {
                    store.setRetentionDays(7, now)
                    store.seed(now - 3 * day to 50)
                    assertEquals(label, 1, store.importSamples(listOf(firstRow), first, 7, now).stored)
                    if (reopenBetween) {
                        store.close()
                        store = HistoryStore(context, dbName)
                    }
                    assertEquals(label, 1, store.importSamples(listOf(secondRow), ImportMode.MERGE, 7, laterNow).stored)
                    if (reopenBeforeSave) {
                        store.close()
                        store = HistoryStore(context, dbName)
                    }
                    store.record(reading(laterNow + minute, 55))
                    store.record(reading(laterNow + minute + 15_000L, 54))
                    assertTrue("$label: the first import's row survives two saves", firstRow in store.observations())
                    assertTrue("$label: the second import's row survives them too", secondRow in store.observations())
                    // Past the grace the first row ages out by its own clock.
                    store.record(reading(now + ImportPlanner.RESTORE_GRACE_MS + 10 * minute, 53))
                    assertTrue("$label: later saves prune by their own clock", firstRow !in store.observations())
                } finally {
                    store.close()
                }
            }
        }
    }

    // --- finding: a Replace must not let the old phone's last row stand in for the new phone's own recorder state ---

    private fun lookingLikeTheNextReading(time: Long) =
        Observation(time = time, level = 79, plugged = false, charging = false, counter = null, temperature = null, screenOn = true, plugType = 0)

    @Test
    fun theNewPhonesFirstReadingIsSavedAfterAReplaceWhoseLastRowLooksJustLikeIt() {
        // The old phone's last sample: 79 % three minutes ago with every compared field equal to what the new phone
        // reports now. Compared against it, the reading would be "unchanged, under five minutes" and skipped.
        for (thenMerge in listOf(false, true)) {
            context.deleteDatabase(dbName)
            HistoryStore(context, dbName).use { store ->
                val oldPhone = lookingLikeTheNextReading(now - 3 * minute)
                assertEquals(1, store.importSamples(listOf(oldPhone), ImportMode.REPLACE, 30, now).stored)
                if (thenMerge) assertEquals(1, store.importSamples(listOf(obs(now - 2 * day, 70)), ImportMode.MERGE, 30, now).stored)
                store.record(reading(now, 79))
                val saved = store.observations()
                assertEquals("thenMerge=$thenMerge", if (thenMerge) listOf(70, 79, 79) else listOf(79, 79), saved.map { it.level })
                assertEquals("thenMerge=$thenMerge: the new phone's own reading was recorded", now, saved.last().time)
                assertEquals(
                    "thenMerge=$thenMerge: the restored rows are not local, the new reading is",
                    if (thenMerge) listOf(0, 0, 1) else listOf(0, 1),
                    localFlags(store),
                )
            }
        }
    }

    @Test
    fun originAndEvictionGenerationAreSeparateColumns() {
        HistoryStore(context, dbName).use { store ->
            store.importSamples(listOf(obs(now - 5 * day, 61)), ImportMode.REPLACE, 30, now)
            assertEquals("a replaced row ranks with the device's own rows for eviction but is not local", listOf(0 to 0), origins(store))
            store.record(reading(now, 60))
            store.importSamples(listOf(obs(now - 3 * day, 62)), ImportMode.MERGE, 30, now)
            assertEquals(listOf(0 to 0, 1 to 0, 0 to 1), origins(store))
            // A second merge numbers its rows after the first and leaves every stored row's origin as it was.
            store.importSamples(listOf(obs(now - 4 * day, 63)), ImportMode.MERGE, 30, now)
            assertEquals(listOf(0 to 0, 2 to 0, 1 to 0, 0 to 1), origins(store))
            assertEquals(listOf(60), store.storedRows().localObservations.map { it.level })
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
        val events: List<String>,
    )

    /** A second connection to the same file that does not wait for a lock: it is refused while a writer holds it. */
    private fun assertWriteLockIsHeld() {
        SQLiteDatabase.openDatabase(context.getDatabasePath(dbName).path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.rawQuery("PRAGMA busy_timeout = 0", null).use { it.moveToFirst() }
            assertThrows(SQLiteDatabaseLockedException::class.java) {
                db.beginTransactionNonExclusive()
                try {
                    db.execSQL("INSERT INTO samples(time,level,plugged,charging) VALUES (1, 1, 0, 0)")
                } finally {
                    db.endTransaction()
                }
            }
        }
    }

    private fun countRows(store: HistoryStore, time: Long, level: Int): Int =
        store.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM samples WHERE time = ? AND level = ?",
            arrayOf(time.toString(), level.toString()),
        ).use {
            it.moveToFirst()
            it.getInt(0)
        }

    private fun importWithCollectorContending(
        store: HistoryStore,
        importedRows: List<Observation>,
        failAfterWrites: Boolean,
        runImport: () -> Unit,
    ): Contention {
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
        try {
            importer.start()
            await(parked, "the import to write its rows")
            collector.start()
            await(collectorAsked, "the collector to ask for the write lock")
            // Phase barrier: the import is parked inside its transaction and the collector has asked for the lock. What
            // follows does not depend on how fast either thread runs.
            // 1. The import really holds the write lock: a second connection that will not wait for it is refused at
            //    once. Without the lock there would be nothing for the collector to queue behind.
            assertWriteLockIsHeld()
            // 2. The rows the parked import wrote are not visible to a reader, checked by their own identity (time and
            //    level), and neither is the collector's row.
            for (row in importedRows) {
                assertEquals(
                    "uncommitted import row ${row.time}/${row.level} is invisible to readers",
                    0,
                    countRows(store, row.time, row.level),
                )
            }
            assertEquals("the queued collector has not saved", 0, countRows(store, now, 58))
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
        return Contention(importFailure.get(), collectorFailure.get(), events.toList())
    }

    @Test
    fun aCollectorQueuedBehindAnImportThatFailsAfterWritingStillSavesExactlyOnce() {
        for (mode in ImportMode.values()) {
            context.deleteDatabase(dbName)
            HistoryStore(context, dbName).use { store ->
                store.seed(now - 3 * day to 50, now - 2 * day to 60)
                val local = store.observations()
                val incoming = listOf(obs(now - day, 65), obs(now - 2 * day - minute, 55))
                val outcome = importWithCollectorContending(store, incoming, failAfterWrites = true) {
                    store.importSamples(incoming, mode, 7, now)
                }
                assertTrue(mode.name, outcome.importFailure is IllegalStateException)
                assertEquals(mode.name, "injected failure after writes", outcome.importFailure?.message)
                assertEquals(mode.name, null, outcome.collectorFailure)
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
            val outcome = importWithCollectorContending(store, incoming, failAfterWrites = false) {
                store.importSamples(incoming, ImportMode.MERGE, 30, now)
            }
            assertEquals(null, outcome.importFailure)
            assertEquals(null, outcome.collectorFailure)
            assertEquals(listOf("import-wrote", "collector-asked-for-lock", "released", "collector-done"), outcome.events)
            val after = store.observations()
            assertEquals(local, after.filter { it in local })
            assertEquals(1, after.count { it.time == now })
            assertEquals(local.size + incoming.size + 1, after.size)
        }
    }
}

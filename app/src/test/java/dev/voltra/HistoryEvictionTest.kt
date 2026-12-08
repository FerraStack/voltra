package dev.voltra

import android.app.Application
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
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
import java.io.StringReader
import java.io.StringWriter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * What the recorder does with the table after a merge import: which rows go first at the cap, and that a row the merge
 * keeps by the retention boundary stays until the recorder's own saves age it out. Temporary databases only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HistoryEvictionTest {
    private lateinit var context: Application
    private val dbName = "history-eviction-unit-test.db"
    private val otherDbName = "history-eviction-unit-test-other.db"
    private val now = 1_800_000_000_000L
    private val day = HistoryStore.DAY_MS
    private val minute = 60_000L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(dbName)
        context.deleteDatabase(otherDbName)
    }

    @After
    fun tearDown() {
        context.deleteDatabase(dbName)
        context.deleteDatabase(otherDbName)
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
                val result = store.importSamples(incoming, backupRetention, now)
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
            store.importSamples(first, 30, now)
            val second = (0 until 9_000).map { obs(now - 9 * day + it * minute, 33) }
            store.importSamples(second, 30, now)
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
            store.importSamples(listOf(obs(now - 27 * day, 22)), 30, now)
            if (secondMerge) {
                val newer = (0 until ImportPlanner.CAPACITY - 2).map { obs(now - 25 * day + it * minute, 33) }
                assertEquals(19_997, newer.size)
                assertEquals(19_997, store.importSamples(newer, 30, now).stored)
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

    private fun HistoryStore.seedLocalRows(count: Int, firstTime: Long) {
        writableDatabase.beginTransaction()
        try {
            writableDatabase.compileStatement("INSERT INTO samples(time,level,plugged,charging) VALUES (?, 5, 0, 0)").use { statement ->
                for (i in 0 until count) {
                    statement.clearBindings()
                    statement.bindLong(1, firstTime + i * minute)
                    statement.executeInsert()
                }
            }
            writableDatabase.setTransactionSuccessful()
        } finally {
            writableDatabase.endTransaction()
        }
    }

    /**
     * The near-cap case of the review: 19,997 stored rows, one older row from source A and one newer row from source
     * B merged in, then two saves (the first fills the table, the second evicts one row).
     */
    @Test
    fun withinOneMergeTheOldestRowGoesFirstWhateverItsSourceAndStoredRowsAndSourcesStayApart() {
        HistoryStore(context, dbName).use { store ->
            store.seedLocalRows(19_997, now - 20 * day)
            val storedBefore = store.observations()
            assertEquals(19_997, storedBefore.size)
            val olderFromA = obs(now - 5 * day, 71)
            val newerFromB = obs(now - 4 * day, 72)
            val result = store.importSamples(listOf(olderFromA, newerFromB), 30, now, sources = listOf(0, 1))
            assertEquals(2, result.stored)
            assertEquals(ImportPlanner.CAPACITY, result.totalAfter)
            // One merge is one eviction generation; the two sources are told apart by their origin, not by generation.
            assertEquals(
                listOf(1 to 0, 1 to -1),
                origins(store).takeLast(2),
            )
            val merged = store.storedRows()
            val sourceOfA = merged.sources[merged.observations.indexOf(olderFromA)]
            val sourceOfB = merged.sources[merged.observations.indexOf(newerFromB)]
            assertTrue("the rows of two sources of one merge are two sources", sourceOfA != sourceOfB)
            assertTrue("a merged row is never a local row", sourceOfA != StoredRows.LOCAL_SOURCE && sourceOfB != StoredRows.LOCAL_SOURCE)

            store.record(reading(now, 50))
            assertEquals("the first save fills the table", HistoryStore.MAX_SAMPLES, store.observations().size)
            assertTrue(olderFromA in store.observations())
            store.record(reading(now + 10 * minute, 51))

            val after = store.observations()
            assertEquals(HistoryStore.MAX_SAMPLES, after.size)
            assertTrue("the oldest merged row went first, although its source was numbered before the other's", olderFromA !in after)
            assertTrue("the newer merged row is still there", newerFromB in after)
            assertEquals("every row stored before the merge is protected", storedBefore, after.filter { it.level == 5 })
            assertEquals(listOf(50, 51), after.takeLast(2).map { it.level })
            val sourcesAfter = store.storedRows().sources
            assertEquals(StoredRows.LOCAL_SOURCE, sourcesAfter[after.indexOf(storedBefore.first())])
            assertTrue(sourcesAfter[after.indexOf(newerFromB)] != StoredRows.LOCAL_SOURCE)
        }
    }

    /**
     * The file may list a newer sample before an older one (a clock rollback on the old phone, or a hand-edited file).
     * Near the cap the older sample still goes first, in both file orders; the rows are stored in the file's order all
     * the same, and the rows already on the device (recorded here or restored earlier, however old) outlast both.
     */
    @Test
    fun nearTheCapTheOlderMergedSampleGoesFirstInBothFileOrders() {
        val older = obs(now - 5 * day, 71)
        val newer = obs(now - 4 * day, 72)
        for (file in listOf(listOf(newer, older), listOf(older, newer))) {
            for (sources in listOf(null, listOf(0, 1))) {
                val label = "file=${file.map { it.level }} sources=$sources"
                context.deleteDatabase(dbName)
                HistoryStore(context, dbName).use { store ->
                    store.seedLocalRows(19_996, now - 20 * day)
                    val earlierMerge = obs(now - 25 * day, 22) // older than everything, restored by an earlier merge
                    store.importSamples(listOf(earlierMerge), 30, now)
                    val result = store.importSamples(file, 30, now, sources = sources)
                    assertEquals(label, 2, result.stored)
                    assertEquals(label, ImportPlanner.CAPACITY, result.totalAfter)
                    assertEquals("$label: stored in the file's order", file, store.observations().takeLast(2))
                }
                // The ranking is in the database: a new process evicts the same way.
                HistoryStore(context, dbName).use { store ->
                    val local = store.observations().filter { it.level == 5 }
                    assertEquals(label, 19_996, local.size)
                    store.record(reading(now, 50)) // fills the table
                    store.record(reading(now + 10 * minute, 51)) // evicts one row
                    assertTrue("$label: the older sample went", older !in store.observations())
                    assertTrue("$label: the newer sample stayed", newer in store.observations())
                    store.record(reading(now + 20 * minute, 50))
                    assertTrue("$label: then the newer one", newer !in store.observations())
                    assertEquals("$label: the earlier merge's row is still there", 1, store.observations().count { it.level == 22 })
                    assertEquals("$label: no local row went", local, store.observations().filter { it.level == 5 })
                    store.record(reading(now + 30 * minute, 51))
                    assertEquals("$label: only now the earlier merge's row", 0, store.observations().count { it.level == 22 })
                    assertEquals(label, local, store.observations().filter { it.level == 5 })
                    assertEquals(label, HistoryStore.MAX_SAMPLES, store.observations().size)
                }
            }
        }
    }

    /** Several evictions from a file in no particular order; on equal times the earlier position goes first. */
    @Test
    fun aScrambledFileIsEvictedStrictlyBySampleTime() {
        HistoryStore(context, dbName).use { store ->
            store.seedLocalRows(19_994, now - 20 * day)
            val file = listOf(
                obs(now - 2 * day, 83),
                obs(now - 5 * day, 81),
                obs(now - day, 85),
                obs(now - 3 * day, 82), // same time as the next row, listed first, so it goes first
                obs(now - 3 * day, 92),
            )
            assertEquals(5, store.importSamples(file, 30, now).stored)
            assertEquals(file, store.observations().takeLast(5))
            store.record(reading(now, 50)) // the table is now full
            assertEquals(HistoryStore.MAX_SAMPLES, store.observations().size)
            val evictionOrder = listOf(81, 82, 92, 83, 85)
            evictionOrder.indices.forEach { save ->
                store.record(reading(now + (save + 1) * 10 * minute, 50 + (save + 1) % 2))
                assertEquals(
                    "save $save",
                    evictionOrder.drop(save + 1).sorted(),
                    store.observations().map { it.level }.filter { it > 80 }.sorted(),
                )
            }
            assertEquals(19_994, store.observations().count { it.level == 5 })
        }
    }

    @Test
    fun sourcesOfDifferentMergesStayApartEvenWhenTheFileCalledThemTheSame() {
        HistoryStore(context, dbName).use { store ->
            val first = listOf(obs(now - 5 * day, 61), obs(now - 5 * day + minute, 62))
            val second = listOf(obs(now - 4 * day, 63), obs(now - 4 * day + minute, 64))
            store.importSamples(first, 30, now, sources = listOf(0, 1))
            store.importSamples(second, 30, now, sources = listOf(0, 1))
            val stored = store.storedRows()
            assertEquals(listOf(61, 62, 63, 64), stored.observations.map { it.level })
            assertEquals("four sources: two per merge", 4, stored.sources.toSet().size)
            assertEquals(listOf(1 to 0, 1 to -1, 2 to 0, 2 to -1), origins(store))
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
            assertTrue("the eviction index exists after the upgrade", indexNames(store).contains("samples_evict"))
            // And the upgraded store merges and records like a new one.
            store.importSamples(listOf(obs(now - 2 * day, 7)), 30, now)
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
            store.importSamples(listOf(obs(now - day - 12 * 60 * minute, 44)), 90, now)
            val after = store.readableDatabase.rawQuery("SELECT level, imported FROM samples ORDER BY id", null).use { c ->
                generateSequence { if (c.moveToNext()) c.getInt(0) to mergeAt(c, 1) else null }.toList()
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

    // --- retention: a merge judges the file's rows by exactly the boundary the recorder prunes by ----------------------

    @Test
    fun aRowThirtyMinutesInsideTheWindowIsKeptThroughTheSavesThatFollowAndOneJustOutsideIsRefused() {
        HistoryStore(context, dbName).use { store ->
            store.setRetentionDays(7, now)
            store.seed(now - 3 * day to 50)
            val inside = obs(now - 7 * day + 30 * minute, 70)
            val justOutside = obs(now - 7 * day - 1, 71)
            val result = store.importSamples(listOf(justOutside, inside), 7, now)
            assertEquals("the row 30 minutes inside is kept", 1, result.stored)
            assertEquals("the row one millisecond outside is refused and counted", 1, result.outsideRetention)
            assertEquals(listOf(70, 50), store.observations().map { it.level })
            // The recorder's saves in the next half hour prune by the same boundary and leave the kept row alone...
            store.record(reading(now + minute, 55))
            store.record(reading(now + 15 * minute, 54))
            assertTrue("the kept row survives the saves inside its 30 minutes", inside in store.observations())
            assertTrue("the refused row never was stored", justOutside !in store.observations())
            // ...and after them it ages out like any other row.
            store.record(reading(now + 31 * minute, 53))
            assertTrue("a later save prunes it by the plain rule", inside !in store.observations())
        }
    }

    @Test
    fun theRowOnTheBoundaryItselfIsInsideAndAMinuteBeforeItIsOutsideInThePreviewAndTheCommit() {
        val inside = obs(now - 30 * day, 70)
        val outside = obs(now - 30 * day - minute, 71)
        val contents = BackupContents(1, HistoryStore.SCHEMA_VERSION, null, now, 30, listOf(outside, inside))
        HistoryStore(context, dbName).use { store ->
            store.seed(now - day to 50)
            val shown = HistoryBackup.preview(contents, store.observations(), store.retentionDays(), now).merge
            assertEquals(1, shown.stored)
            assertEquals(1, shown.outsideRetention)
            val result = store.importSamples(contents.samples, 30, now, expected = shown)
            assertEquals(shown, result)
            assertEquals(listOf(70, 50), store.observations().map { it.level })
        }
    }

    private fun localFlags(store: HistoryStore): List<Int> =
        store.readableDatabase.rawQuery("SELECT local FROM samples ORDER BY id", null).use { c ->
            generateSequence { if (c.moveToNext()) c.getInt(0) else null }.toList()
        }

    private fun mergeAt(cursor: Cursor, column: Int): Int = HistoryStore.mergeNumber(cursor.getLong(column)).toInt()

    /** (merge number, local tag) of every stored row, in storage order. */
    private fun origins(store: HistoryStore): List<Pair<Int, Int>> =
        store.readableDatabase.rawQuery("SELECT imported, local FROM samples ORDER BY id", null).use { c ->
            generateSequence { if (c.moveToNext()) mergeAt(c, 0) to c.getInt(1) else null }.toList()
        }

    /** Every column of every row of [sql]'s result, as text. */
    private fun dump(db: SQLiteDatabase, sql: String): List<List<String?>> =
        db.rawQuery(sql, null).use { c ->
            generateSequence { if (c.moveToNext()) List(c.columnCount) { c.getString(it) } else null }.toList()
        }

    // --- version 10: the schema of version 9, which a version-9 build must not open --------------------------------

    /** One row of a version-9 file: [imported] is a bare number (0: recorded here), [local] the origin tag. */
    private class V9Row(val time: Long, val level: Int, val imported: Long, val local: Int = if (imported == 0L) 1 else 0)

    /** Rows of two merges, between two rows the device recorded. */
    private fun twoMergeRows() = listOf(
        V9Row(now - 6 * day, 41, 0),
        V9Row(now - 5 * day, 42, 1),
        V9Row(now - 4 * day, 43, 1, local = -1),
        V9Row(now - 3 * day, 44, 2),
        V9Row(now - 2 * day, 45, 0),
    )

    /** [count] rows the device recorded itself (level 5), one a minute from twenty days ago. */
    private fun v9LocalRows(count: Int) = List(count) { V9Row(now - 20 * day + it * minute, 5, 0) }

    /** A file as a version-9 development build left it, holding [rows] in this insertion order. */
    private fun writeVersionNineDatabase(rows: List<V9Row> = twoMergeRows()) {
        val path = context.getDatabasePath(dbName)
        path.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(path, null).use { db ->
            db.execSQL(
                "CREATE TABLE samples (id INTEGER PRIMARY KEY AUTOINCREMENT, time INTEGER NOT NULL, level INTEGER NOT NULL, " +
                    "plugged INTEGER NOT NULL, charging INTEGER NOT NULL, counter INTEGER, temperature REAL, screen_on INTEGER, " +
                    "plug_type INTEGER, current_ua INTEGER, voltage_mv INTEGER, imported INTEGER NOT NULL DEFAULT 0, " +
                    "local INTEGER NOT NULL DEFAULT 1)",
            )
            db.execSQL("CREATE INDEX samples_time ON samples(time)")
            db.execSQL("CREATE INDEX samples_evict ON samples(imported DESC, id ASC)")
            db.execSQL("CREATE INDEX samples_local ON samples(local, id)")
            db.execSQL("CREATE TABLE history_settings (key TEXT PRIMARY KEY, value INTEGER NOT NULL)")
            db.execSQL("INSERT INTO history_settings(key, value) VALUES ('retention_days', 90)")
            db.beginTransaction()
            try {
                db.compileStatement("INSERT INTO samples(time,level,plugged,charging,imported,local) VALUES (?,?,0,0,?,?)")
                    .use { statement ->
                        for (row in rows) {
                            statement.bindLong(1, row.time)
                            statement.bindLong(2, row.level.toLong())
                            statement.bindLong(3, row.imported)
                            statement.bindLong(4, row.local.toLong())
                            statement.executeInsert()
                        }
                    }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            db.version = 9
        }
    }

    @Test
    fun aVersionNineDatabaseUpgradesToTenWithoutAnySchemaOrRowChange() {
        writeVersionNineDatabase()
        val schemaSql = "SELECT type, name, sql FROM sqlite_master ORDER BY name"
        val rowsSql = "SELECT * FROM samples ORDER BY id"
        val path = context.getDatabasePath(dbName).path
        val before = SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            // PRAGMA schema_version counts every schema change, a dropped and recreated index included.
            Triple(dump(db, schemaSql), dump(db, rowsSql), dump(db, "PRAGMA schema_version"))
        }
        HistoryStore(context, dbName).use { store ->
            val db = store.writableDatabase
            assertEquals(10, db.version)
            assertEquals(before, Triple(dump(db, schemaSql), dump(db, rowsSql), dump(db, "PRAGMA schema_version")))
            assertEquals(90, store.retentionDays())
            val stored = store.storedRows()
            assertEquals(listOf(41, 45), stored.localObservations.map { it.level })
            assertEquals("the three merged sources stay apart", 3, stored.sources.slice(1..3).toSet().size)
            // A later merge is numbered after the bare numbers already in the file, and ranks behind their rows.
            store.importSamples(listOf(obs(now - 12 * 60 * minute, 46)), 90, now)
            assertEquals(listOf(0 to 1, 1 to 0, 1 to -1, 2 to 0, 0 to 1, 3 to 0), origins(store))
            assertEquals(
                listOf(46, 44),
                dump(db, "SELECT level FROM samples ORDER BY imported DESC, id ASC LIMIT 2").map { it.single()!!.toInt() },
            )
        }
    }

    @Test
    fun aVersionNineBuildRefusesToOpenTheUpgradedDatabaseAndChangesNothing() {
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 2 * day to 50)
            store.importSamples(listOf(obs(now - day, 60)), 30, now, sources = listOf(0))
        }
        val rows = HistoryStore(context, dbName).use { dump(it.readableDatabase, "SELECT * FROM samples ORDER BY id") }
        // What a version-9 build does on open: it asks for version 9 and has no downgrade hook of its own.
        val older = object : SQLiteOpenHelper(context, dbName, null, 9) {
            override fun onCreate(db: SQLiteDatabase) = Unit
            override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
        }
        try {
            assertThrows(SQLiteException::class.java) { older.writableDatabase }
            assertThrows(SQLiteException::class.java) { older.readableDatabase }
        } finally {
            older.close()
        }
        HistoryStore(context, dbName).use { store ->
            assertEquals(10, store.readableDatabase.version)
            assertEquals(rows, dump(store.readableDatabase, "SELECT * FROM samples ORDER BY id"))
        }
    }

    // --- bare numbers of 100,000 and more are numbers of their own, not ranked values ------------------------------

    /**
     * A version-9 build that numbered every source could pass 100,000: here two sources hold 100001 and 100002, both
     * with origin 0, next to each other. They stay two sources in the sessions, in the backup written from the upgraded
     * database, and on the phone that merges that backup.
     */
    @Test
    fun largeBareNumbersOfAVersionNineDatabaseStayTwoSourcesInSessionsAndTheExport() {
        val t0 = now - 4 * 60 * minute
        writeVersionNineDatabase(
            listOf(
                V9Row(t0, 85, 0),
                V9Row(t0 + 10 * minute, 80, 100_001),
                V9Row(t0 + 20 * minute, 79, 100_001),
                V9Row(t0 + 30 * minute, 78, 100_002),
                V9Row(t0 + 40 * minute, 77, 100_002),
                V9Row(t0 + 50 * minute, 76, 0),
            ),
        )
        val store = HistoryStore(context, dbName)
        val repository = BatteryRepository(context, store, ownsStore = true)
        val backup = try {
            assertEquals(HistoryStore.DB_VERSION, store.readableDatabase.version)
            val stored = store.storedRows()
            assertEquals("by time alone it is all one session", 1, Sessions.group(stored.observations).size)
            assertEquals(listOf(1, 2, 2, 1), stored.sessions().map { it.sampleCount })
            assertEquals(stored.sources[1], stored.sources[2])
            assertEquals(stored.sources[3], stored.sources[4])
            assertTrue("100001 and 100002 are two sources", stored.sources[2] != stored.sources[3])
            assertEquals(listOf(85, 76), stored.localObservations.map { it.level })
            val sessionsCsv = StringWriter().also { CsvExport.writeSessions(it, repository.sessions()) }.toString()
            assertEquals("a header and one line per session", 5, sessionsCsv.trimEnd().lines().size)
            StringWriter().also { HistoryBackup.write(it, repository.backupContents("test", now)) }.toString()
        } finally {
            repository.close()
        }

        assertTrue(backup, backup.contains("#source_runs=0:1,1:2,2:2,0:1\n"))
        val parsed = HistoryBackup.read(StringReader(backup))
        assertEquals(listOf(0, 1, 1, 2, 2, 0), parsed.sources)
        HistoryStore(context, otherDbName).use { newPhone ->
            assertEquals(6, newPhone.importSamples(parsed.samples, parsed.retentionDays, now, sources = parsed.sources).stored)
            assertEquals(listOf(1, 2, 2, 1), newPhone.storedRows().sessions().map { it.sampleCount })
        }
    }

    /**
     * At the cap after the upgrade: a new merge goes first (its oldest sample first), although its samples are newer
     * than the stored ones; then the large bare numbers, highest first; the rows the device recorded go last.
     */
    @Test
    fun aMergeAfterLargeBareNumbersIsEvictedAheadOfThemAndTheyAheadOfLocalRows() {
        writeVersionNineDatabase(
            v9LocalRows(19_995) + listOf(
                V9Row(now - 4 * day, 61, 100_001),
                V9Row(now - 3 * day, 62, 100_002),
            ),
        )
        val older = obs(now - 2 * day, 71)
        val newer = obs(now - day, 72)
        HistoryStore(context, dbName).use { store ->
            // The file lists the newer sample first.
            assertEquals(2, store.importSamples(listOf(newer, older), 90, now, sources = listOf(0, 1)).stored)
            val first = HistoryStore.MERGE_BASE + 100_003 * HistoryStore.MERGE_STRIDE
            assertEquals(
                "the next merge number, ranked above the base; the bare numbers are untouched",
                listOf(100_001L, 100_002L, first + 1, first + 2),
                dump(store.readableDatabase, "SELECT imported FROM samples WHERE imported > 0 ORDER BY id")
                    .map { it.single()!!.toLong() },
            )
            val sources = store.storedRows().sources
            assertEquals("four rows of four sources", 4, sources.takeLast(4).toSet().size)
        }
        // The order is in the database: a new process evicts the same way.
        HistoryStore(context, dbName).use { store ->
            val local = store.observations().filter { it.level == 5 }
            assertEquals(19_995, local.size)
            fun importedLevels() = store.observations().map { it.level }.filter { it > 60 }.sorted()
            store.record(reading(now, 50)) // fills the table
            assertEquals(listOf(61, 62, 71, 72), importedLevels())
            listOf(listOf(61, 62, 72), listOf(61, 62), listOf(61), emptyList()).forEachIndexed { save, remaining ->
                store.record(reading(now + (save + 1) * 10 * minute, 50 + (save + 1) % 2))
                assertEquals("save $save", remaining, importedLevels())
                assertEquals("save $save: no local row went", local, store.observations().filter { it.level == 5 })
            }
            // Only with every merged row gone does the oldest local row go.
            store.record(reading(now + 50 * minute, 51))
            assertEquals(local.drop(1), store.observations().filter { it.level == 5 })
            assertEquals(HistoryStore.MAX_SAMPLES, store.observations().size)
        }
    }

    /**
     * Bare numbers go highest first and insertion order breaks ties within one number: rows stored 1st, 2nd, 3rd with
     * numbers 1, 2, 2 go 2nd, 3rd, 1st, whatever their sample times say.
     */
    @Test
    fun bareNumbersGoHighestFirstAndInsertionOrderBreaksTiesWithinOne() {
        writeVersionNineDatabase(
            listOf(
                V9Row(now - 5 * day, 41, 1),
                V9Row(now - 3 * day, 42, 2), // newer than the next row, stored before it, so it goes first
                V9Row(now - 4 * day, 43, 2),
            ) + v9LocalRows(19_997),
        )
        HistoryStore(context, dbName).use { store ->
            listOf(listOf(41, 43), listOf(41), emptyList<Int>()).forEachIndexed { save, remaining ->
                store.record(reading(now + save * 10 * minute, 50 + save % 2))
                assertEquals("save $save", remaining, store.observations().map { it.level }.filter { it in 41..43 })
            }
            assertEquals(19_997, store.observations().count { it.level == 5 })
        }
    }

    /** The largest number a version-9 build could store (it counted in an `Int`) is still below every ranked value. */
    @Test
    fun aMergeAfterTheLargestBareNumberStaysAboveItAndReadsBack() {
        val largest = Int.MAX_VALUE.toLong()
        writeVersionNineDatabase(listOf(V9Row(now - 3 * day, 61, largest)))
        HistoryStore(context, dbName).use { store ->
            // One discharge by time and level; only the source keeps the two rows apart.
            assertEquals(1, store.importSamples(listOf(obs(now - 3 * day + minute, 60)), 90, now).stored)
            val ranked = HistoryStore.MERGE_BASE + (largest + 1) * HistoryStore.MERGE_STRIDE + 1
            val values = dump(store.readableDatabase, "SELECT imported FROM samples ORDER BY imported DESC, id ASC")
                .map { it.single()!!.toLong() }
            assertEquals("no overflow, and the new row is evicted first", listOf(ranked, largest), values)
            assertEquals(largest + 1, HistoryStore.mergeNumber(ranked))
            assertEquals(largest, HistoryStore.mergeNumber(largest))
            assertEquals(listOf(1, 1), store.storedRows().sessions().map { it.sampleCount })
        }
    }

    @Test
    fun everyBareValueIsItsOwnMergeNumberAndARankedValueNamesItsMerge() {
        for (bare in listOf(0L, 1L, 99_999L, 100_000L, 100_001L, 100_002L, Int.MAX_VALUE.toLong(), HistoryStore.MERGE_BASE - 1)) {
            assertEquals("bare $bare", bare, HistoryStore.mergeNumber(bare))
        }
        for (merge in listOf(1L, 2L, 100_003L)) {
            for (rank in listOf(1L, ImportPlanner.CAPACITY.toLong(), HistoryStore.MERGE_STRIDE - 1)) {
                val value = HistoryStore.MERGE_BASE + merge * HistoryStore.MERGE_STRIDE + rank
                assertEquals("merge $merge rank $rank", merge, HistoryStore.mergeNumber(value))
            }
        }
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

    // --- two imports minutes apart: both merged rows are subject to the plain retention rule only -------------------

    @Test
    fun rowsOfTwoMergesMinutesApartBothSurviveTheSavesThatFollowAndAgeOutLikeAnyRow() {
        // Seven-day retention. The first merge adds a row 30 minutes inside the window; three minutes later a second
        // merge adds another. The collector's saves after that (with the database closed and reopened in between, in
        // every combination) prune by the plain rule, which leaves both rows in place until their own 30 minutes pass.
        val laterNow = now + 3 * minute
        val firstRow = obs(now - 7 * day + 30 * minute, 61)
        val secondRow = obs(laterNow - 7 * day + 30 * minute, 62)
        for ((reopenBetween, reopenBeforeSave) in listOf(false to false, true to false, false to true, true to true)) {
            val label = "reopenBetween=$reopenBetween reopenBeforeSave=$reopenBeforeSave"
            context.deleteDatabase(dbName)
            var store = HistoryStore(context, dbName)
            try {
                store.setRetentionDays(7, now)
                store.seed(now - 3 * day to 50)
                assertEquals(label, 1, store.importSamples(listOf(firstRow), 7, now).stored)
                if (reopenBetween) {
                    store.close()
                    store = HistoryStore(context, dbName)
                }
                assertEquals(label, 1, store.importSamples(listOf(secondRow), 7, laterNow).stored)
                if (reopenBeforeSave) {
                    store.close()
                    store = HistoryStore(context, dbName)
                }
                store.record(reading(laterNow + minute, 55))
                store.record(reading(laterNow + minute + 15_000L, 54))
                assertTrue("$label: the first merge's row survives two saves", firstRow in store.observations())
                assertTrue("$label: the second merge's row survives them too", secondRow in store.observations())
                // Thirty-one minutes after the first import its row has left the window; the second one's has not yet.
                store.record(reading(now + 31 * minute + 10_000L, 53))
                assertTrue("$label: later saves prune by their own clock", firstRow !in store.observations())
                assertTrue("$label: the later row is still inside", secondRow in store.observations())
            } finally {
                store.close()
            }
        }
    }

    // --- the new phone's own recorder state is not the old phone's last row -------------------------------------------

    private fun lookingLikeTheNextReading(time: Long) =
        Observation(time = time, level = 79, plugged = false, charging = false, counter = null, temperature = null, screenOn = true, plugType = 0)

    @Test
    fun theNewPhonesFirstReadingIsSavedAfterAMergeWhoseLastRowLooksJustLikeIt() {
        // The old phone's last sample: 79 % three minutes ago with every compared field equal to what the new phone
        // reports now. Compared against it, the reading would be "unchanged, under five minutes" and skipped.
        for (thenMerge in listOf(false, true)) {
            context.deleteDatabase(dbName)
            HistoryStore(context, dbName).use { store ->
                val oldPhone = lookingLikeTheNextReading(now - 3 * minute)
                assertEquals(1, store.importSamples(listOf(oldPhone), 30, now).stored)
                if (thenMerge) assertEquals(1, store.importSamples(listOf(obs(now - 2 * day, 70)), 30, now).stored)
                store.record(reading(now, 79))
                val saved = store.observations()
                assertEquals("thenMerge=$thenMerge", if (thenMerge) listOf(70, 79, 79) else listOf(79, 79), saved.map { it.level })
                assertEquals("thenMerge=$thenMerge: the new phone's own reading was recorded", now, saved.last().time)
                assertEquals(
                    "thenMerge=$thenMerge: the merged rows are not local, the new reading is",
                    if (thenMerge) listOf(0, 0, 1) else listOf(0, 1),
                    localFlags(store),
                )
            }
        }
    }

    @Test
    fun originAndEvictionGenerationAreSeparateColumns() {
        HistoryStore(context, dbName).use { store ->
            store.importSamples(listOf(obs(now - 5 * day, 61)), 30, now)
            assertEquals("a merged row is generation 1 and not local", listOf(1 to 0), origins(store))
            store.record(reading(now, 60))
            store.importSamples(listOf(obs(now - 3 * day, 62)), 30, now)
            assertEquals(listOf(1 to 0, 2 to 0, 0 to 1), origins(store))
            // A second merge numbers its rows after the first and leaves every stored row's origin as it was.
            store.importSamples(listOf(obs(now - 4 * day, 63)), 30, now)
            assertEquals(listOf(1 to 0, 3 to 0, 2 to 0, 0 to 1), origins(store))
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
    fun aCollectorQueuedBehindAMergeThatFailsAfterWritingStillSavesExactlyOnce() {
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 3 * day to 50, now - 2 * day to 60)
            val local = store.observations()
            val incoming = listOf(obs(now - day, 65), obs(now - 2 * day - minute, 55))
            val outcome = importWithCollectorContending(store, incoming, failAfterWrites = true) {
                store.importSamples(incoming, 90, now)
            }
            assertTrue(outcome.importFailure is IllegalStateException)
            assertEquals("injected failure after writes", outcome.importFailure?.message)
            assertEquals(null, outcome.collectorFailure)
            assertEquals(listOf("import-wrote", "collector-asked-for-lock", "released", "collector-done"), outcome.events)
            val after = store.observations()
            // The rolled-back merge left nothing: its rows and its retention change are gone.
            assertEquals(local, after.take(local.size))
            assertEquals(local.size + 1, after.size)
            assertEquals(1, after.count { it.time == now })
            assertEquals(0, after.count { it.level == 65 || it.level == 55 })
            assertEquals(30, store.retentionDays())
        }
    }

    @Test
    fun aCollectorQueuedBehindACommittingMergeSavesExactlyOnceAndKeepsEveryLocalRow() {
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 3 * day to 50, now - 2 * day to 60)
            val local = store.observations()
            val incoming = listOf(obs(now - 2 * day - 1_000L, 55), obs(now - day, 65))
            val outcome = importWithCollectorContending(store, incoming, failAfterWrites = false) {
                store.importSamples(incoming, 30, now)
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

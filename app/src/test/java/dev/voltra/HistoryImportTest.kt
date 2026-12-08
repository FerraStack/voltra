package dev.voltra

import android.app.Application
import android.content.Intent
import android.database.sqlite.SQLiteException
import android.os.BatteryManager
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.io.Reader
import java.io.StringReader
import java.io.StringWriter
import java.util.TimeZone

/** Every test uses a temporary database name and never touches the user's `history.db`. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HistoryImportTest {
    private lateinit var context: Application
    private val dbName = "history-import-unit-test.db"
    private val otherDbName = "history-import-unit-test-other.db"
    private val now = 1_800_000_000_000L
    private val day = HistoryStore.DAY_MS

    private var previousZone: TimeZone? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(dbName)
        context.deleteDatabase(otherDbName)
        // The summary promises dates to the day, in the device's zone: fix it so day boundaries are deterministic.
        previousZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
    }

    @After
    fun tearDown() {
        context.deleteDatabase(dbName)
        context.deleteDatabase(otherDbName)
        previousZone?.let { TimeZone.setDefault(it) }
    }

    /** A full sample; with [plain] only the columns [seed] writes, so it equals a seeded row. */
    private fun obs(
        time: Long,
        level: Int,
        temperature: Float? = null,
        counter: Int? = null,
        plain: Boolean = false,
    ) = if (plain) {
        Observation(time = time, level = level, plugged = false, charging = false, counter = null, temperature = null)
    } else {
        Observation(
            time = time,
            level = level,
            plugged = false,
            charging = false,
            counter = counter,
            temperature = temperature,
            screenOn = true,
            plugType = 0,
            currentMicroamps = -300_000,
            voltageMv = 3900,
        )
    }

    private fun HistoryStore.seed(vararg rows: Pair<Long, Int>) {
        rows.forEach { (time, level) ->
            writableDatabase.execSQL(
                "INSERT INTO samples(time,level,plugged,charging) VALUES (?, ?, 0, 0)",
                arrayOf<Any>(time, level),
            )
        }
    }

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

    private fun assertRefusal(expected: ImportRefusal, block: () -> Unit) {
        val e = assertThrows(ImportException::class.java) { block() }
        assertEquals(expected, e.reason)
    }

    private fun HistoryStore.assertUnchanged(rows: List<Observation>, retention: Int) {
        assertEquals(rows, observations())
        assertEquals(retention, retentionDays())
    }

    // --- consent --------------------------------------------------------------------------------------------

    @Test
    fun commitRefusesWhenTheShownSummaryNoLongerMatches() {
        val contents = BackupContents(1, HistoryStore.SCHEMA_VERSION, null, now, 30, listOf(obs(now - 2 * day, 55)))
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 3 * day to 50, now - 20 * 60_000L to 45)
            val shown = HistoryBackup.preview(contents, store.observations(), store.retentionDays(), now)
            // A collector sample arriving while the dialog is open does not invalidate it when the dates the summary
            // promised (to the day) read the same.
            store.record(reading(now - 5 * 60_000L, 40))
            val result = store.importSamples(contents.samples, 30, now, expected = shown.merge)
            assertEquals(1, result.stored)
            assertEquals(listOf(50, 55, 45, 40), store.observations().map { it.level })
        }
        HistoryStore(context, otherDbName).use { store ->
            store.seed(now - 3 * day to 50)
            val shown = HistoryBackup.preview(contents, store.observations(), store.retentionDays(), now)
            // Retention changed meanwhile: the merge would now adopt a different window.
            store.setRetentionDays(90, now)
            val untouched = store.observations()
            assertRefusal(ImportRefusal.PLAN_CHANGED) {
                store.importSamples(contents.samples, 30, now, expected = shown.merge)
            }
            store.assertUnchanged(untouched, 90)
            // Time moved on until the sample falls outside the window.
            store.setRetentionDays(30, now)
            assertRefusal(ImportRefusal.PLAN_CHANGED) {
                store.importSamples(contents.samples, 30, now + 40 * day, expected = shown.merge)
            }
            store.assertUnchanged(untouched, 30)
        }
    }

    @Test
    fun aMergeSummaryOpenAcrossMidnightIsRefusedWhenOnlyTheDatesItPromisedChange() {
        val midnight = (now / day + 1) * day
        val shownAt = midnight - 5 * 60_000L
        val contents = BackupContents(1, HistoryStore.SCHEMA_VERSION, null, now, 30, listOf(obs(midnight - 2 * day, 55)))
        HistoryStore(context, dbName).use { store ->
            store.seed(midnight - 3 * day to 50, shownAt - 10 * 60_000L to 45)
            val shown = HistoryBackup.preview(contents, store.observations(), store.retentionDays(), shownAt)
            assertEquals(TimeRange(midnight - 3 * day, shownAt - 10 * 60_000L), shown.merge.resultRange)
            // The collector saves a sample on the new day while the summary is still open.
            store.record(reading(midnight + 60_000L, 40))
            val before = store.observations()
            val commitAt = midnight + 120_000L
            // Nothing the summary counted has changed: the same row would be added, nothing is skipped...
            val now2 = ImportPlanner.plan(contents.samples, before, 30, 30, commitAt).outcome
            assertTrue(now2.copy(resultRange = shown.merge.resultRange).agreesWith(shown.merge))
            // ...only "your history will then cover ..." now ends on another day, so the promise cannot be accepted.
            assertTrue(!now2.agreesWith(shown.merge))
            assertRefusal(ImportRefusal.PLAN_CHANGED) {
                store.importSamples(contents.samples, 30, commitAt, expected = shown.merge)
            }
            store.assertUnchanged(before, 30)
            // Shown again with the new range, the same merge is accepted.
            val reshown = HistoryBackup.preview(contents, store.observations(), store.retentionDays(), commitAt)
            val result = store.importSamples(contents.samples, 30, commitAt, expected = reshown.merge)
            assertEquals(1, result.stored)
        }
    }

    @Test
    fun theDatesAreComparedInTheDevicesZoneNotInUtc() {
        // 23:30 and 00:30 UTC are the same calendar day in a zone one hour behind and two days in UTC.
        val a = TimeRange(0L, day + 23 * 3_600_000L + 30 * 60_000L)
        val b = TimeRange(0L, 2 * day + 30 * 60_000L)
        assertTrue(!sameDays(a, b, TimeZone.getTimeZone("UTC")))
        assertTrue(sameDays(a, b, TimeZone.getTimeZone("GMT-01:00")))
        assertTrue(sameDays(null, null, TimeZone.getTimeZone("UTC")))
        assertTrue(!sameDays(a, null, TimeZone.getTimeZone("UTC")))
    }

    // --- merge -----------------------------------------------------------------------------------------------

    @Test
    fun mergeAddsOnlyNewSamplesKeepsExistingOnesAndWeavesByTime() {
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 3 * day to 50, now - 1 * day to 60, now - 1 * HistoryStore.DAY_MS / 24 to 70)
            val incoming = listOf(
                obs(now - 2 * day, 55),
                obs(now - 3 * day, 50, plain = true), // identical to a stored sample: skipped
                obs(now - 1 * day, 99), // same millisecond as a stored sample but a different reading: kept
                obs(now - 30 * 60_000L, 75),
            )
            val result = store.importSamples(incoming, backupRetentionDays = 30, now = now)
            assertEquals(3, result.stored)
            assertEquals(1, result.duplicates)
            assertEquals(6, result.totalAfter)
            assertEquals(listOf(50, 55, 60, 99, 70, 75), store.observations().map { it.level })
        }
    }

    @Test
    fun distinctSamplesRecordedInTheSameMillisecondSurviveExportAndMerge() {
        val sameMs = now - 10 * 60_000L
        val text = HistoryStore(context, dbName).use { oldPhone ->
            oldPhone.record(reading(sameMs, 80))
            oldPhone.record(reading(sameMs, 79)) // the recorder stores a state change at the same timestamp
            assertEquals(listOf(80, 79), oldPhone.observations().map { it.level })
            StringWriter().also {
                HistoryBackup.write(
                    it,
                    BackupContents(1, HistoryStore.SCHEMA_VERSION, "test", now, oldPhone.retentionDays(), oldPhone.observations()),
                )
            }.toString()
        }
        val parsed = HistoryBackup.read(StringReader(text))
        HistoryStore(context, otherDbName).use { empty ->
            val preview = HistoryBackup.preview(parsed, empty.observations(), empty.retentionDays(), now)
            val result = empty.importSamples(parsed.samples, parsed.retentionDays, now, expected = preview.merge)
            assertEquals(preview.merge, result)
            assertEquals(listOf(80, 79), empty.observations().map { it.level })
            // Importing it again stays idempotent without losing either row.
            assertEquals(0, empty.importSamples(parsed.samples, parsed.retentionDays, now).stored)
            assertEquals(listOf(80, 79), empty.observations().map { it.level })
        }
        context.deleteDatabase(otherDbName)
        HistoryStore(context, otherDbName).use { busy ->
            busy.seed(sameMs to 11) // an unrelated sample in the same millisecond
            val result = busy.importSamples(parsed.samples, parsed.retentionDays, now)
            assertEquals(2, result.stored)
            assertEquals(setOf(11, 80, 79), busy.observations().map { it.level }.toSet())
            assertEquals(3, busy.observations().size)
        }
    }

    @Test
    fun importingTheSameBackupTwiceAddsNothingTheSecondTime() {
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 3 * day to 50)
            val incoming = listOf(obs(now - 2 * day, 55), obs(now - 1 * day, 60))
            store.importSamples(incoming, 30, now)
            val before = store.observations()
            val again = store.importSamples(incoming, 30, now)
            assertEquals(0, again.stored)
            assertEquals(2, again.duplicates)
            assertEquals(before, store.observations())
        }
    }

    @Test
    fun mergeIntoEmptyDatabaseBehavesLikeAnImport() {
        HistoryStore(context, dbName).use { store ->
            val incoming = listOf(obs(now - 2 * day, 55, temperature = 28.5f), obs(now - 1 * day, 60))
            val result = store.importSamples(incoming, 30, now)
            assertEquals(2, result.stored)
            assertEquals(incoming, store.observations())
        }
    }

    @Test
    fun mergeNeverShortensRetentionAndRaisesItWhenTheBackupIsLonger() {
        HistoryStore(context, dbName).use { store ->
            store.setRetentionDays(30, now)
            store.importSamples(listOf(obs(now - day, 50)), backupRetentionDays = 7, now = now)
            assertEquals(30, store.retentionDays())
            val kept = store.importSamples(listOf(obs(now - 60 * day, 40)), backupRetentionDays = 90, now = now)
            assertEquals(90, kept.retentionDays)
            assertEquals(90, store.retentionDays())
            assertEquals(listOf(40, 50), store.observations().map { it.level })
        }
    }

    @Test
    fun mergeAppliesRetentionAfterJoiningSoOldImportedSamplesAreDropped() {
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 1 * day to 60)
            val incoming = listOf(obs(now - 45 * day, 30), obs(now - 2 * day, 55))
            val result = store.importSamples(incoming, backupRetentionDays = 30, now = now)
            assertEquals(1, result.stored)
            assertEquals(1, result.outsideRetention)
            assertEquals(listOf(55, 60), store.observations().map { it.level })
        }
    }

    @Test
    fun mergeThatAddsNothingLeavesHistoryAndRetentionAlone() {
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 1 * day to 60)
            val before = store.observations()
            val result = store.importSamples(listOf(obs(now - 45 * day, 30)), backupRetentionDays = 30, now = now)
            assertEquals(0, result.stored)
            store.assertUnchanged(before, 30)
        }
    }

    @Test
    fun mergeRespectsTheSampleCapByDroppingTheOldestSamples() {
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 1_000L to 11, now - 500L to 12, now to 13)
            val incoming = (0 until HistoryStore.MAX_SAMPLES).map {
                obs(now - 10 * 60_000L - (HistoryStore.MAX_SAMPLES - 1 - it) * 1_000L, 50)
            }
            val result = store.importSamples(incoming, backupRetentionDays = 30, now = now)
            // One slot stays free for the recorder's next save.
            assertEquals(ImportPlanner.CAPACITY - 3, result.stored)
            assertEquals(4, result.overCap)
            assertEquals(ImportPlanner.CAPACITY, result.totalAfter)
            val points = store.observations()
            assertEquals(ImportPlanner.CAPACITY, points.size)
            assertEquals(listOf(11, 12, 13), points.takeLast(3).map { it.level })
            assertEquals(points.map { it.time }.sorted(), points.map { it.time })
        }
    }

    @Test
    fun mergeKeepsTheStoredOrderSoRolledBackClockSessionsStaySplit() {
        HistoryStore(context, dbName).use { store ->
            val t = now - 2 * day
            store.record(reading(t, 80))
            store.record(reading(t - 5 * 60_000L, 79))
            assertEquals(2, Sessions.group(store.observations()).size)
            store.importSamples(listOf(obs(t + 5 * 60_000L, 78)), 30, now)
            val points = store.observations()
            assertEquals(listOf(80, 79, 78), points.map { it.level })
            val sessions = Sessions.group(points)
            assertEquals(2, sessions.size)
            assertEquals(80, sessions[0].end.level)
        }
    }

    // --- a merge never deletes stored rows ----------------------------------------------------------------------

    /** Fills the table to [count] rows spaced [stepMs] apart, the newest [endAgoMs] before [now]. */
    private fun HistoryStore.fill(count: Int, endAgoMs: Long, stepMs: Long, level: Int) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val statement = db.compileStatement("INSERT INTO samples(time,level,plugged,charging) VALUES (?, ?, 0, 0)")
            for (i in 0 until count) {
                statement.clearBindings()
                statement.bindLong(1, now - endAgoMs - (count - 1 - i) * stepMs)
                statement.bindLong(2, level.toLong())
                statement.executeInsert()
            }
            statement.close()
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Test
    fun mergeIntoAFullHistoryKeepsEveryStoredRowFromAVerifiedBackupAndFromAnUnverifiedCsv() {
        val newer = obs(now - 3 * 60_000L, 99)
        for (backupRetention in listOf<Int?>(30, null)) {
            context.deleteDatabase(dbName)
            HistoryStore(context, dbName).use { store ->
                store.fill(HistoryStore.MAX_SAMPLES, 10 * 60_000L, 30_000L, 11)
                val before = store.observations()
                assertEquals(HistoryStore.MAX_SAMPLES, before.size)
                val result = store.importSamples(listOf(newer), backupRetention, now)
                assertEquals("retention=$backupRetention", 0, result.stored)
                assertEquals(1, result.overCap)
                assertEquals(before, store.observations())
            }
        }
    }

    @Test
    fun legacyCsvCutExactlyAfterARowMergesWithoutEvictingAnything() {
        val cut = CsvExport.HEADER + "\n" + CsvExport.formatRow(obs(now - 3 * 60_000L, 99)) + "\n"
        val parsed = HistoryBackup.read(StringReader(cut))
        assertNull(parsed.retentionDays)
        HistoryStore(context, dbName).use { store ->
            store.fill(HistoryStore.MAX_SAMPLES, 10 * 60_000L, 30_000L, 11)
            val before = store.observations()
            val result = store.importSamples(parsed.samples, parsed.retentionDays, now)
            assertEquals(before, store.observations())
        }
    }

    @Test
    fun aClockRollbackInTheFileCannotEvictNewerLocalRowsAtTheCap() {
        HistoryStore(context, dbName).use { store ->
            store.fill(15_000, 10 * 60_000L, 30_000L, 11)
            val local = store.observations()
            val first = obs(now - 5 * 60_000L, 90)
            val older = (0 until HistoryStore.MAX_SAMPLES - 1).map { obs(now - 20 * day + it * 1_000L, 22) }
            val result = store.importSamples(listOf(first) + older, 30, now)
            assertEquals(4_999, result.stored)
            val after = store.observations()
            assertEquals(ImportPlanner.CAPACITY, after.size)
            assertEquals(local, after.filter { it.level == 11 })
            assertEquals(older.takeLast(4_998), after.filter { it.level == 22 })
            assertTrue(first in after)
        }
    }

    // --- consent goes stale --------------------------------------------------------------------------------------

    @Test
    fun mergePreviewedWithOneFreeSlotIsRefusedWhenTheCollectorTakesIt() {
        val contents = BackupContents(1, HistoryStore.SCHEMA_VERSION, null, now, 30, listOf(obs(now - 3 * 60_000L, 99)))
        HistoryStore(context, dbName).use { store ->
            store.fill(ImportPlanner.CAPACITY - 1, 10 * 60_000L, 30_000L, 11)
            val shown = HistoryBackup.preview(contents, store.observations(), store.retentionDays(), now).merge
            assertEquals(1, shown.stored)
            store.record(reading(now - 5 * 60_000L, 40)) // takes the last slot an import may use
            val full = store.observations()
            assertEquals(ImportPlanner.CAPACITY, full.size)
            assertRefusal(ImportRefusal.PLAN_CHANGED) {
                store.importSamples(contents.samples, 30, now, expected = shown)
            }
            store.assertUnchanged(full, 30)
        }
    }

    // --- stored-equivalent values ---------------------------------------------------------------------------------

    @Test
    fun aNegativeZeroTemperatureImportsOnceNoMatterHowOftenTheFileIsMerged() {
        val csv = CsvExport.HEADER + "\n" + "${now - day},80,false,false,,-0.0,true,0,,3900\n"
        HistoryStore(context, dbName).use { store ->
            val parsed = HistoryBackup.read(StringReader(csv))
            repeat(3) { store.importSamples(parsed.samples, parsed.retentionDays, now) }
            assertEquals(1, store.observations().size)
            // The same holds for a negative zero that reaches the store without passing through the parser.
            val raw = obs(now - 2 * day, 70).copy(temperature = -0.0f)
            repeat(2) { store.importSamples(listOf(raw), 30, now) }
            assertEquals(2, store.observations().size)
            assertTrue(store.observations().none { it.temperature?.toRawBits() == Int.MIN_VALUE })
        }
    }

    @Test
    fun exportingAnEmptyHistoryIsRefusedAtWriteTimeEvenIfItWasNotEmptyWhenThePickerOpened() {
        val store = HistoryStore(context, dbName)
        val repository = BatteryRepository(context, store, ownsStore = true)
        try {
            store.seed(now - day to 50)
            assertEquals(1, repository.backupContents("test", now).samples.size) // what the cached check saw
            store.clear()
            val out = StringWriter()
            val e = assertThrows(BackupException::class.java) {
                HistoryBackup.write(out, repository.backupContents("test", now))
            }
            assertEquals(BackupError.EMPTY, e.error)
            assertEquals("", out.toString())
        } finally {
            repository.close()
        }
    }

    // --- clock-skewed input ------------------------------------------------------------------------------------

    @Test
    fun futureDatedRowsAreSkippedAndTheNextLiveSampleIsKept() {
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 30 * 60_000L to 70)
            val incoming = listOf(obs(now + 90_000L, 1), obs(now - 5 * 60_000L, 2))
            val result = store.importSamples(incoming, 30, now)
            assertEquals(1, result.futureDated)
            assertEquals(1, result.stored)
            // A collector reading taken while the import was running (its timestamp is before the import's clock)
            // still lands after the newest stored sample, so it is neither dropped nor displaced.
            store.record(reading(now - 60_000L, 40))
            store.record(reading(now, 39))
            assertEquals(listOf(70, 2, 40, 39), store.observations().map { it.level })
        }
    }

    @Test
    fun manyFutureRowsCannotEvictLiveHistory() {
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 30 * 60_000L to 70, now - 20 * 60_000L to 71, now - 10 * 60_000L to 72)
            val before = store.observations()
            val future = (0 until HistoryStore.MAX_SAMPLES).map { obs(now + 1_000L + it, 7) }
            val result = store.importSamples(future, 90, now)
            assertEquals(HistoryStore.MAX_SAMPLES, result.futureDated)
            assertEquals(0, result.stored)
            store.assertUnchanged(before, 30)
        }
    }

    // --- transaction / rollback -----------------------------------------------------------------------------

    private fun failOnLevel77(store: HistoryStore) {
        store.writableDatabase.execSQL(
            "CREATE TRIGGER fail_on_77 BEFORE INSERT ON samples WHEN NEW.level = 77 BEGIN SELECT RAISE(ABORT, 'boom'); END",
        )
    }

    /** Fails while the old rows are being deleted, which happens after a new retention value was already written. */
    private fun failOnDeletingLevel60(store: HistoryStore) {
        store.writableDatabase.execSQL(
            "CREATE TRIGGER fail_delete_60 BEFORE DELETE ON samples WHEN OLD.level = 60 BEGIN SELECT RAISE(ABORT, 'boom'); END",
        )
    }

    @Test
    fun failedMergeRollsBackAndLeavesHistoryAndRetentionUntouched() {
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 3 * day to 50, now - 1 * day to 60)
            val before = store.observations()
            failOnLevel77(store)
            val incoming = listOf(obs(now - 2 * day, 55), obs(now - 10 * 60_000L, 77))
            assertThrows(SQLiteException::class.java) {
                store.importSamples(incoming, backupRetentionDays = 90, now = now)
            }
            store.assertUnchanged(before, 30)
        }
    }

    @Test
    fun failureAfterTheRetentionWriteRollsBackTheRetentionAndTheRowsAfterReopening() {
        val rows = listOf(50, 60, 61).mapIndexed { i, level -> now - (3 - i) * day to level }
        HistoryStore(context, dbName).use { store ->
            store.seed(*rows.toTypedArray())
            assertEquals(30, store.retentionDays())
            failOnDeletingLevel60(store)
            // Retention goes 30 -> 90 before the stored rows are rewritten; deleting level 60 then fails.
            assertThrows(SQLiteException::class.java) {
                store.importSamples(listOf(obs(now - 40 * day, 40), obs(now - 4 * day, 41)), 90, now)
            }
        }
        HistoryStore(context, dbName).use { store ->
            assertEquals(listOf(50, 60, 61), store.observations().map { it.level })
            assertEquals(30, store.retentionDays())
        }
    }

    @Test
    fun storeStillWorksAfterAFailedImport() {
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 3 * day to 50)
            failOnLevel77(store)
            assertThrows(SQLiteException::class.java) {
                store.importSamples(listOf(obs(now - 10 * 60_000L, 77)), 30, now)
            }
            store.record(reading(now, 40))
            assertEquals(listOf(50, 40), store.observations().map { it.level })
        }
    }

    @Test
    fun invalidArgumentsAreRejectedBeforeTheDatabaseIsTouched() {
        HistoryStore(context, dbName).use { store ->
            store.seed(now - day to 50)
            assertThrows(IllegalArgumentException::class.java) {
                store.importSamples(listOf(obs(now - day, 1)), backupRetentionDays = 14, now = now)
            }
            val tooMany = (0..HistoryStore.MAX_SAMPLES).map { obs(now - it * 1_000L, 1) }
            assertThrows(IllegalArgumentException::class.java) {
                store.importSamples(tooMany, 30, now)
            }
            // One source per sample is needed.
            assertThrows(IllegalArgumentException::class.java) {
                store.importSamples(listOf(obs(now - day, 1)), 30, now, sources = listOf(0, 1))
            }
            assertEquals(listOf(50), store.observations().map { it.level })
        }
    }

    @Test
    fun unreadableFileLeavesTheHistoryAlone() {
        HistoryStore(context, dbName).use { store ->
            store.seed(now - day to 50)
            val before = store.observations()
            val broken = object : Reader() {
                override fun read(cbuf: CharArray, off: Int, len: Int): Int = throw IOException("provider failed")
                override fun close() = throw IOException("close failed")
            }
            // The file is read and validated first; a read or close failure never reaches the database.
            val e = assertThrows(BackupException::class.java) { HistoryBackup.readAndClose(broken) }
            assertEquals(BackupError.UNREADABLE, e.error)
            store.assertUnchanged(before, 30)
        }
    }

    // --- collection and retention keep working ---------------------------------------------------------------

    @Test
    fun backgroundRecordingAfterImportAddsOneSampleAndNoDuplicates() {
        HistoryStore(context, dbName).use { ui ->
            HistoryStore(context, dbName).use { worker ->
                val incoming = listOf(obs(now - 2 * day, 55), obs(now - 1 * day, 60))
                ui.importSamples(incoming, 30, now)
                worker.record(reading(now, 58))
                // A late reader that finished out of order is ignored, exactly as before the import.
                worker.record(reading(now - 60_000L, 57))
                assertEquals(listOf(55, 60, 58), ui.observations().map { it.level })
                // Re-importing the same backup later does not duplicate anything or drop the new sample.
                val again = ui.importSamples(incoming, 30, now + 1_000L)
                assertEquals(0, again.stored)
                assertEquals(listOf(55, 60, 58), worker.observations().map { it.level })
                assertEquals(3, ui.observations().map { it.time }.toSet().size)
            }
        }
    }

    @Test
    fun retentionIsStillAppliedByRecordingAfterAMerge() {
        HistoryStore(context, dbName).use { store ->
            store.importSamples(listOf(obs(now - 20 * day, 70), obs(now - 1 * day, 60)), 30, now)
            assertEquals(2, store.observations().size)
            store.setRetentionDays(7, now)
            store.record(reading(now, 58))
            assertEquals(listOf(60, 58), store.observations().map { it.level })
        }
    }

    // --- writer/reader contract and end to end -----------------------------------------------------------------

    @Test
    fun everyValueTheRecorderCanStoreSurvivesExportAndImport() {
        fun full(time: Long, level: Int, voltage: Int?, temperature: Float?, current: Int?, counter: Int?, plugType: Int) = Reading(
            level = level,
            charging = level % 2 == 0,
            full = false,
            plugged = plugType != 0,
            screenOn = level % 3 == 0,
            temperature = temperature,
            voltage = voltage,
            current = current,
            averageCurrent = null,
            energyNwh = null,
            counter = counter,
            status = BatteryHealthStatus.UNKNOWN,
            source = PowerSource.BATTERY,
            chargeMinutes = null,
            cycles = null,
            plugType = plugType,
            time = time,
        )
        val text = HistoryStore(context, dbName).use { store ->
            // The collector persists any positive voltage, a temperature of any raw tenth-degree int, etc.
            store.record(full(now - 50 * 60_000L, 80, 20_001, Int.MAX_VALUE / 10f, Int.MAX_VALUE, Int.MAX_VALUE, 4096))
            store.record(full(now - 40 * 60_000L, 79, Int.MAX_VALUE, Int.MIN_VALUE / 10f, Int.MIN_VALUE + 1, 1, 7))
            store.record(full(now - 30 * 60_000L, 78, 1, 0f, null, null, 0))
            store.record(full(now - 20 * 60_000L, 77, null, null, null, null, 2))
            assertEquals(4, store.observations().size)
            StringWriter().also {
                HistoryBackup.write(
                    it,
                    BackupContents(1, HistoryStore.SCHEMA_VERSION, "test", now, store.retentionDays(), store.observations()),
                )
            }.toString()
        }
        val original = HistoryStore(context, dbName).use { it.observations() }
        val parsed = HistoryBackup.read(StringReader(text))
        assertEquals(original, parsed.samples)
        HistoryStore(context, otherDbName).use { restored ->
            restored.importSamples(parsed.samples, parsed.retentionDays, now)
            assertEquals(original, restored.observations())
        }
    }

    @Test
    fun exportedBackupRestoresIdenticalHistoryOnAnotherDatabase() {
        val text = HistoryStore(context, dbName).use { oldPhone ->
            oldPhone.setRetentionDays(90, now)
            oldPhone.importSamples(
                listOf(
                    obs(now - 3 * day, 70, temperature = 30.1f, counter = 2_100_000),
                    obs(now - 2 * day, 60),
                    obs(now - 1 * day, 50, temperature = 41.7f),
                ),
                90,
                now,
            )
            val out = StringWriter()
            HistoryBackup.write(
                out,
                BackupContents(
                    HistoryBackup.FORMAT_VERSION,
                    HistoryStore.SCHEMA_VERSION,
                    "1.0.0",
                    now,
                    oldPhone.retentionDays(),
                    oldPhone.observations(),
                ),
            )
            out.toString()
        }

        val parsed = HistoryBackup.read(StringReader(text))
        HistoryStore(context, otherDbName).use { newPhone ->
            newPhone.seed(now - 60_000L to 33) // the new phone already recorded something
            val preview = HistoryBackup.preview(parsed, newPhone.observations(), newPhone.retentionDays(), now)
            assertEquals(3, preview.merge.stored)
            newPhone.importSamples(parsed.samples, parsed.retentionDays, now, expected = preview.merge)
            assertEquals(listOf(70, 60, 50, 33), newPhone.observations().map { it.level })
            assertEquals(90, newPhone.retentionDays())
            assertEquals(30.1f, newPhone.observations().first().temperature)
            assertEquals(2_100_000, newPhone.observations().first().counter)
        }
    }

    @Test
    fun repositoryImportKeepsTheStoreUsableAndExportsRetention() {
        val store = HistoryStore(context, dbName)
        val repository = BatteryRepository(context, store, ownsStore = true)
        try {
            val contents = BackupContents(
                formatVersion = HistoryBackup.FORMAT_VERSION,
                schemaVersion = HistoryStore.SCHEMA_VERSION,
                appVersion = "test",
                createdMs = now,
                retentionDays = 90,
                samples = listOf(obs(now - day, 60), obs(now - 2 * day, 70)),
            )
            val preview = repository.previewImport(contents, now)
            assertEquals(2, preview.merge.stored)
            val result = repository.importHistory(contents, preview.merge, now)
            assertEquals(2, result.totalAfter)
            val exported = repository.backupContents("test", now)
            assertEquals("a merge takes the longer retention of the backup", 90, exported.retentionDays)
            assertEquals(contents.samples, exported.samples)
            assertTrue(repository.observations().isNotEmpty())

            // A legacy CSV (format 0) merges the same way; these rows are already stored, so it adds nothing.
            val legacy = contents.copy(formatVersion = 0, retentionDays = null)
            val again = repository.importHistory(legacy, now = now)
            assertEquals(0, again.stored)
            assertEquals(2, again.duplicates)
            assertEquals(contents.samples, repository.observations())
        } finally {
            repository.close()
        }
    }

    // --- estimates about this phone come from this phone's own rows ------------------------------------------------

    /** A charge session of four samples ten minutes apart: [gain] percentage points and [microAmpHours] over 30 minutes. */
    private fun chargeSession(start: Long, firstLevel: Int, gain: Int, firstCounter: Int, microAmpHours: Int): List<Observation> =
        (0..3).map { i ->
            Observation(
                time = start + i * 10 * 60_000L,
                level = firstLevel + gain * i / 3,
                plugged = true,
                charging = true,
                counter = firstCounter + microAmpHours * i / 3,
                temperature = null,
                screenOn = false,
                plugType = 1,
                currentMicroamps = null,
                voltageMv = 4100,
            )
        }

    private fun HistoryStore.insertLocal(rows: List<Observation>) {
        rows.forEach { r ->
            writableDatabase.execSQL(
                "INSERT INTO samples(time,level,plugged,charging,counter,screen_on,plug_type) VALUES (?, ?, 1, 1, ?, 0, 1)",
                arrayOf<Any>(r.time, r.level, r.counter ?: 0),
            )
        }
    }

    @Test
    fun anImportedChargeSessionIsHistoryButNeverTheEstimateOfThisPhonesBattery() {
        val store = HistoryStore(context, dbName)
        val repository = BatteryRepository(context, store, ownsStore = true)
        try {
            // The new phone is configured for 5,000 mAh. The old phone's session gained 20 points and 600,000 uAh,
            // which on its own reads as a 3,000 mAh battery and 60 % health.
            repository.setDesign(5_000)
            val oldPhone = chargeSession(now - 2 * day, firstLevel = 40, gain = 20, firstCounter = 1_000_000, microAmpHours = 600_000)
            val contents = BackupContents(1, HistoryStore.SCHEMA_VERSION, "test", now, 30, oldPhone)
            val preview = repository.previewImport(contents, now)
            val outcome = repository.importHistory(contents, preview.merge, now)
            assertEquals(oldPhone.size, outcome.stored)

            val snapshot = repository.snapshot(record = false)
            assertEquals("the imported rows are in the history", oldPhone, snapshot.observations)
            assertTrue(
                "the imported session is still a session of the history",
                snapshot.sessions.any { it.charging && it.end.level - it.start.level == 20 && it.capacity == 3_000 },
            )
            assertNull("no capacity from another phone", snapshot.estimates.capacityMah)
            assertNull("no health from another phone", snapshot.estimates.healthPercent)
            assertNull("nor in the widget", repository.cachedHealthPercent())

            // A session this phone recorded itself is what the estimate uses, whatever was imported alongside it.
            store.insertLocal(chargeSession(now - day, firstLevel = 40, gain = 20, firstCounter = 1_000_000, microAmpHours = 1_000_000))
            repository.invalidateCapacityCache()
            val own = repository.snapshot(record = false)
            assertEquals(5_000, own.estimates.capacityMah)
            assertEquals(100, own.estimates.healthPercent)
            assertEquals(100, repository.cachedHealthPercent())
        } finally {
            repository.close()
        }
    }

    // --- the refresh after an import must not change what the summary promised ----------------------------------------

    private fun stickyBattery(level: Int) {
        @Suppress("DEPRECATION")
        context.sendStickyBroadcast(
            Intent(Intent.ACTION_BATTERY_CHANGED)
                .putExtra(BatteryManager.EXTRA_LEVEL, level)
                .putExtra(BatteryManager.EXTRA_SCALE, 100),
        )
    }

    @Test
    fun theRefreshAfterAMergeConfirmedJustAfterMidnightShowsTheDatesTheSummaryPromised() {
        val midnight = (now / day + 1) * day
        val lastLocal = midnight - 10 * 60_000L // 23:50
        val shownAt = midnight - 5 * 60_000L // 23:55
        val confirmedAt = midnight + 60_000L // 00:01, before the collector has written anything
        val contents = BackupContents(1, HistoryStore.SCHEMA_VERSION, null, now, 30, listOf(obs(midnight - 2 * day, 55)))
        val store = HistoryStore(context, dbName)
        val repository = BatteryRepository(context, store, ownsStore = true)
        try {
            store.seed(midnight - 3 * day to 50, lastLocal to 45)
            stickyBattery(70) // what a recording refresh would read right now
            val shown = repository.previewImport(contents, shownAt)
            assertEquals(TimeRange(midnight - 3 * day, lastLocal), shown.merge.resultRange)
            val result = repository.importHistory(contents, shown.merge, confirmedAt)
            assertEquals(shown.merge.resultRange, result.resultRange)

            val before = store.observations()
            val refreshed = repository.snapshot(record = false)
            assertEquals("the refresh recorded nothing", before, store.observations())
            assertEquals(before, refreshed.observations)
            assertEquals(
                "the history the user sees covers exactly the range the transaction reported",
                result.resultRange,
                ImportPlanner.rangeOf(refreshed.observations),
            )
            assertTrue(sameDays(shown.merge.resultRange, ImportPlanner.rangeOf(refreshed.observations), TimeZone.getDefault()))
        } finally {
            repository.close()
        }
    }

    @Test
    fun aRecordingSnapshotStillSavesTheCurrentReading() {
        val store = HistoryStore(context, dbName)
        val repository = BatteryRepository(context, store, ownsStore = true)
        try {
            stickyBattery(70)
            assertTrue(store.observations().isEmpty())
            repository.snapshot(record = false)
            assertTrue("a read-only snapshot saves nothing", store.observations().isEmpty())
            repository.snapshot()
            assertEquals("the normal refresh saves the reading", listOf(70), store.observations().map { it.level })
        } finally {
            repository.close()
        }
    }

    // --- the import's own follow-up write, and the recorder's guards -------------------------------------------------

    @Test
    fun theRecordersNextSaveAfterAMergeDoesNotEvictAStoredRow() {
        // A verified backup (retention in the file) and a legacy CSV (none): both followed by the next live sample.
        for (backupRetention in listOf<Int?>(30, null)) {
            context.deleteDatabase(dbName)
            HistoryStore(context, dbName).use { store ->
                store.seed(now - 20 * day to 11)
                val local = store.observations()
                val incoming = (0 until HistoryStore.MAX_SAMPLES - 1).map { obs(now - 19 * day + it * 60_000L, 22) }
                val result = store.importSamples(incoming, backupRetention, now)
                assertEquals("retention=$backupRetention", ImportPlanner.CAPACITY, result.totalAfter)
                store.record(reading(now, 58)) // the refresh that follows a successful import in the app
                val after = store.observations()
                assertEquals(HistoryStore.MAX_SAMPLES, after.size)
                assertEquals("retention=$backupRetention", local, after.take(1))
                assertEquals(58, after.last().level)
            }
        }
    }

    @Test
    fun aClockJumpIsStillSeenByTheRecorderAfterAMerge() {
        // Without legacy marker (rows from before this version) and with it (rows the recorder saved).
        for (recorded in listOf(false, true)) {
            context.deleteDatabase(dbName)
            HistoryStore(context, dbName).use { store ->
                val old = now - 400 * day
                if (recorded) store.record(reading(old, 80)) else store.seed(old to 80)
                // A backup row from just before the (jumped) clock: an eligible, retained sample.
                store.importSamples(listOf(obs(now - 10 * 60_000L, 70)), 30, now)
                store.record(reading(now, 60))
                // Same as without the import: the first save after the jump does not prune anything.
                assertEquals("recorded=$recorded", listOf(80, 70, 60), store.observations().map { it.level })
                // The next save follows normally and applies retention.
                store.record(reading(now + 10 * 60_000L, 55))
                assertEquals("recorded=$recorded", listOf(70, 60, 55), store.observations().map { it.level })
            }
        }
    }

    @Test
    fun anImportedSampleDoesNotHideALocalBatteryTransitionFromTheRecorder() {
        for (withMerge in listOf(false, true)) {
            context.deleteDatabase(dbName)
            HistoryStore(context, dbName).use { store ->
                store.record(reading(now - 10 * 60_000L, 80))
                if (withMerge) {
                    // The old phone's sample: 79 % three minutes ago, every other compared field equal to the next reading.
                    assertEquals(1, store.importSamples(listOf(obs(now - 3 * 60_000L, 79)), 30, now).stored)
                }
                store.record(reading(now, 79))
                val saved = store.observations()
                assertEquals("withMerge=$withMerge", if (withMerge) listOf(80, 79, 79) else listOf(80, 79), saved.map { it.level })
                assertEquals("withMerge=$withMerge: the local transition was recorded", now, saved.last().time)
            }
        }
    }

    @Test
    fun consentIsRefusedWhenTheKeptAndSkippedRowsSwapWhileTheCountsStayTheSame() {
        // Seven-day window judged at the moment of the import. Row a is 20 minutes inside it now and outside it 40
        // minutes later; row b is dated ten minutes ahead (future-dated, skipped) now and valid 40 minutes later.
        val a = obs(now - 7 * day + 20 * 60_000L, 41)
        val b = obs(now + 10 * 60_000L, 42)
        val contents = BackupContents(1, HistoryStore.SCHEMA_VERSION, null, now, 7, listOf(a, b))
        HistoryStore(context, dbName).use { store ->
            store.setRetentionDays(7, now)
            store.seed(now - day to 50)
            val before = store.observations()
            val shown = HistoryBackup.preview(contents, before, 7, now).merge
            assertEquals(1, shown.stored)
            assertEquals(1, shown.futureDated)
            // Forty minutes later the first row is outside the window and the second is eligible; the counts are the same.
            assertRefusal(ImportRefusal.PLAN_CHANGED) {
                store.importSamples(contents.samples, 7, now + 40 * 60_000L, expected = shown)
            }
            store.assertUnchanged(before, 7)
        }
    }

    // --- a backup exported a minute ago restores in full ---------------------------------------------------------------

    @Test
    fun aBackupExportedInTheSameMinuteIsMergedInFullAndTheFirstDestinationReadingIsKept() {
        val exportedAt = now - 20_000L
        val contents = BackupContents(
            1,
            HistoryStore.SCHEMA_VERSION,
            null,
            exportedAt,
            30,
            listOf(obs(now - 10 * 60_000L, 80), obs(exportedAt, 79)),
        )
        HistoryStore(context, dbName).use { store ->
            // The destination's own first reading, taken a few seconds before the file is picked.
            store.record(reading(now - 30_000L, 90))
            val shown = HistoryBackup.preview(contents, store.observations(), store.retentionDays(), now).merge
            assertEquals("both rows are offered", 2, shown.stored)
            assertEquals("nothing is refused", 0, shown.notKept)

            val result = store.importSamples(contents.samples, 30, now, expected = shown)
            assertEquals(2, result.stored)
            val rows = store.observations()
            assertTrue("the same-minute row is stored", rows.any { it.time == exportedAt && it.level == 79 })
            assertEquals("the first destination reading is kept", listOf(90), store.storedRows().localObservations.map { it.level })

            // A reading the collector took while the import ran, older than the newest imported row, is still saved:
            // the recorder compares with the last row this device recorded, never with an imported one.
            store.record(reading(now - 25_000L, 91))
            assertTrue("the collector's reading is not dropped", store.observations().any { it.level == 91 })
        }
    }

    // --- readings of two phones never form one session ------------------------------------------------------------------

    @Test
    fun anOldPhonesReadingBetweenTwoLocalOnesNeverJoinsThemIntoOneSessionOrRate() {
        val hour = 60 * 60_000L
        val t0 = now - 4 * hour
        val oldPhone = obs(t0 + 45 * 60_000L, 79) // halfway between the two local readings
        val store = HistoryStore(context, dbName)
        val repository = BatteryRepository(context, store, ownsStore = true)
        try {
            store.seed(t0 to 80, t0 + 90 * 60_000L to 78)
            // Two compatible discharge readings 90 minutes apart are two sessions (the gap is over 75 minutes).
            assertEquals(2, Sessions.group(store.observations()).size)
            store.importSamples(listOf(oldPhone), 30, now)

            val stored = store.storedRows()
            assertEquals(listOf(80, 79, 78), stored.observations.map { it.level })
            // The reviewer's repro: grouped by time alone, the three readings are one 90-minute discharge...
            assertEquals(1, Sessions.group(stored.observations).size)
            // ...grouped with their sources they are three sessions of one reading each, so no rate comes out of them.
            val sessions = stored.sessions()
            assertEquals(listOf(1, 1, 1), sessions.map { it.sampleCount })
            assertTrue(sessions.all { it.rate == null })
            assertNull(Sessions.averageSpeed(sessions, false))

            // The History screen (the snapshot) and the sessions CSV are both built from that grouping.
            stickyBattery(70)
            val snapshot = repository.snapshot(record = false)
            assertEquals(3, snapshot.sessions.size)
            assertEquals(listOf(80, 79, 78), snapshot.observations.map { it.level })
            assertNull(snapshot.estimates.dischargeSpeed)
            val csv = StringWriter().also { CsvExport.writeSessions(it, repository.sessions()) }.toString()
            assertEquals("a header and one line per session", 4, csv.trimEnd().lines().size)
        } finally {
            repository.close()
        }
    }

    @Test
    fun aRestoredHistoryAndThisPhonesOwnReadingsAreNeverOneSession() {
        val hour = 60 * 60_000L
        HistoryStore(context, dbName).use { store ->
            store.importSamples(
                listOf(obs(now - 3 * hour, 80), obs(now - 3 * hour + 30 * 60_000L, 79)),
                30,
                now,
            )
            store.record(reading(now - 2 * hour, 78))
            val stored = store.storedRows()
            assertEquals(listOf(80, 79, 78), stored.observations.map { it.level })
            assertEquals(1, Sessions.group(stored.observations).size)
            assertEquals(listOf(2, 1), stored.sessions().map { it.sampleCount })
        }
    }

    @Test
    fun sourceBoundariesAlsoKeepScreenIntervalsFromJoiningTwoPhones() {
        val minute = 60_000L
        fun row(offsetMin: Long, level: Int) = obs(now - 3 * 60 * minute + offsetMin * minute, level)
        // Screen-on readings every 20 minutes, falling 1, 3 and 1 percent.
        val rows = listOf(row(0, 80), row(20, 79), row(40, 76), row(60, 75))
        val oneSource = listOf(0, 0, 0, 0)
        val twoSources = listOf(0, 0, 1, 1) // the interval from the second to the third reading spans two phones
        assertEquals(50 * 60 / 5, Sessions.screenRemaining(rows, 50, false, true, oneSource))
        assertEquals("the pair across the boundary is not an interval", 50 * 40 / 2, Sessions.screenRemaining(rows, 50, false, true, twoSources))
        assertEquals(60, Sessions.observedScreenMinutes(rows, now, true, oneSource))
        assertEquals(40, Sessions.observedScreenMinutes(rows, now, true, twoSources))
    }

    // --- export and merge again: the phones stay apart on a third phone ---------------------------------------------

    /** Opens the history [name] with a repository on it; the repository closes the store. */
    private fun <T> withRepository(name: String, block: (HistoryStore, BatteryRepository) -> T): T {
        val store = HistoryStore(context, name)
        val repository = BatteryRepository(context, store, ownsStore = true)
        try {
            return block(store, repository)
        } finally {
            repository.close()
        }
    }

    @Test
    fun aHistoryOfTwoPhonesExportedAndMergedOnAThirdPhoneKeepsTheReadingsAndTheSessionsApart() {
        val minute = 60_000L
        val t0 = now - 4 * 60 * minute
        // Phone B recorded 80 % and, 90 minutes later, 78 %. Phone A's backup, merged on B, holds 79 % in between.
        // The three readings are one 90-minute discharge by time alone, and three sessions once the phones are apart.
        val backup = withRepository(dbName) { phoneB, repositoryB ->
            phoneB.seed(t0 to 80, t0 + 90 * minute to 78)
            assertEquals(1, phoneB.importSamples(listOf(obs(t0 + 45 * minute, 79, plain = true)), 30, now).stored)
            assertEquals("phone B shows three sessions", listOf(1, 1, 1), phoneB.storedRows().sessions().map { it.sampleCount })
            StringWriter().also { HistoryBackup.write(it, repositoryB.backupContents("test", now)) }.toString()
        }

        // What the file says: the readings in storage order, and where one phone's readings give way to another's.
        val parsed = HistoryBackup.read(StringReader(backup))
        assertEquals(listOf(80, 79, 78), parsed.samples.map { it.level })
        assertEquals(listOf(0, 1, 0), parsed.sources)
        assertTrue("the file names its sources", backup.contains("#source_runs=0:1,1:1,0:1\n"))

        // Phone C starts empty and merges the file the way the app does (preview, then the commit the user confirmed).
        withRepository(otherDbName) { phoneC, repositoryC ->
            val preview = repositoryC.previewImport(parsed, now)
            assertEquals(3, preview.merge.stored)
            repositoryC.importHistory(parsed, preview.merge, now)

            val stored = phoneC.storedRows()
            assertEquals("every reading is kept, in order", listOf(80, 79, 78), stored.observations.map { it.level })
            assertEquals("by time alone they would be one session", 1, Sessions.group(stored.observations).size)
            assertEquals("the phones stay apart", listOf(1, 1, 1), stored.sessions().map { it.sampleCount })
            assertTrue(stored.sessions().all { it.rate == null })
            assertTrue("nothing here was recorded by phone C", stored.localObservations.isEmpty())

            // The History screen (the snapshot) and the sessions CSV are built from the same grouping.
            stickyBattery(70)
            val snapshot = repositoryC.snapshot(record = false)
            assertEquals(listOf(80, 79, 78), snapshot.observations.map { it.level })
            assertEquals(3, snapshot.sessions.size)
            assertNull(snapshot.estimates.dischargeSpeed)
            val csv = StringWriter().also { CsvExport.writeSessions(it, repositoryC.sessions()) }.toString()
            assertEquals("a header and one line per session", 4, csv.trimEnd().lines().size)
            val history = StringWriter().also { CsvExport.write(it, repositoryC.observations()) }.toString()
            assertEquals("a header and one line per reading", 4, history.trimEnd().lines().size)

            // The same file again adds nothing and leaves the sessions as they are.
            assertEquals(0, repositoryC.importHistory(parsed, now = now).stored)
            assertEquals(listOf(1, 1, 1), phoneC.storedRows().sessions().map { it.sampleCount })
        }
    }

    @Test
    fun aFileThatNamesNoSourcesIsReadAsOnePhonesReadings() {
        val minute = 60_000L
        val t0 = now - 4 * 60 * minute
        val rows = listOf(obs(t0, 80, plain = true), obs(t0 + 45 * minute, 79, plain = true), obs(t0 + 90 * minute, 78, plain = true))
        val text = StringWriter().also {
            HistoryBackup.write(it, BackupContents(1, HistoryStore.SCHEMA_VERSION, "test", now, 30, rows))
        }.toString()
        assertTrue("a writer without sources writes no source line", !text.contains(HistoryBackup.SOURCE_RUNS_KEY))
        val parsed = HistoryBackup.read(StringReader(text))
        assertNull(parsed.sources)
        HistoryStore(context, dbName).use { store ->
            assertEquals(3, store.importSamples(parsed.samples, parsed.retentionDays, now, sources = parsed.sources).stored)
            // Without anything that says otherwise it is one phone's discharge, as a 1.0.0 sample CSV is.
            assertEquals(listOf(3), store.storedRows().sessions().map { it.sampleCount })
        }
    }

    @Test
    fun theSourcesOfAFileSurviveTheLimitsThatDropRowsAndDuplicates() {
        val minute = 60_000L
        val t = now - 3 * 60 * minute
        // Five readings of two sources, twenty minutes apart: the first is outside the 30-day window, the third is
        // already stored (this phone recorded it).
        val rows = listOf(
            obs(now - 40 * day, 90, plain = true),
            obs(t, 80, plain = true),
            obs(t + 20 * minute, 70, plain = true),
            obs(t + 40 * minute, 60, plain = true),
            obs(t + 60 * minute, 50, plain = true),
        )
        HistoryStore(context, dbName).use { store ->
            store.seed(t + 20 * minute to 70)
            val result = store.importSamples(rows, 30, now, sources = listOf(0, 0, 1, 1, 0))
            assertEquals(3, result.stored)
            assertEquals(1, result.duplicates)
            assertEquals(1, result.outsideRetention)
            val stored = store.storedRows()
            assertEquals(listOf(80, 70, 60, 50), stored.observations.map { it.level })
            // 80 and 50 are source 0 of the file, 60 is its source 1 and 70 is this phone's own row: four sessions,
            // although the four readings are one hour of falling charge by time alone.
            assertEquals(1, Sessions.group(stored.observations).size)
            assertEquals(listOf(1, 1, 1, 1), stored.sessions().map { it.sampleCount })
            assertEquals(listOf(70), stored.localObservations.map { it.level })
        }
    }

    @Test
    fun aMergeTagsEachSourceOfItsFileAndNumbersTheMergeAfterTheGenerationsAlreadyStored() {
        HistoryStore(context, dbName).use { store ->
            val first = listOf(obs(now - 5 * day, 61, plain = true), obs(now - 4 * day, 62, plain = true))
            store.importSamples(first, 30, now, sources = listOf(3, 8))
            val second = listOf(obs(now - 3 * day, 63, plain = true), obs(now - 2 * day, 64, plain = true), obs(now - day, 65, plain = true))
            store.importSamples(second, 30, now, sources = listOf(5, 5, 9))
            val origins = store.readableDatabase.rawQuery("SELECT level, imported, local FROM samples ORDER BY id", null).use { c ->
                generateSequence {
                    if (c.moveToNext()) Triple(c.getInt(0), HistoryStore.mergeNumber(c.getLong(1)).toInt(), c.getInt(2)) else null
                }.toList()
            }
            assertEquals(
                // One merge number per merge (the recorder's eviction priority); the source of the file is the origin tag.
                listOf(Triple(61, 1, 0), Triple(62, 1, -1), Triple(63, 2, 0), Triple(64, 2, 0), Triple(65, 2, -1)),
                origins,
            )
        }
    }

    // The collector-queued-behind-an-import cases (committed and rolled back after the writes) live in
    // HistoryEvictionTest, which reports when the collector is really contending for the lock.
}

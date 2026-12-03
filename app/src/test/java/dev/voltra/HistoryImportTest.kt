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

    // --- replace ---------------------------------------------------------------------------------------------

    @Test
    fun replaceStoresBackupExactlyInFileOrderAndAdoptsRetention() {
        val incoming = listOf(
            obs(now - 3 * day, 70, temperature = 30.1f, counter = 2_000_000),
            obs(now - 2 * day, 60),
            obs(now - 2 * day, 59), // same timestamp, different reading: replace keeps the file as written
            obs(now - 1 * day, 50),
        )
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 5 * day to 90, now - 4 * day to 85)
            val result = store.importSamples(incoming, ImportMode.REPLACE, backupRetentionDays = 90, now = now)
            assertEquals(
                ImportOutcome(
                    mode = ImportMode.REPLACE,
                    retentionDays = 90,
                    received = 4,
                    futureDated = 0,
                    duplicates = 0,
                    stored = 4,
                    outsideRetention = 0,
                    overCap = 0,
                    existingLost = 2,
                    totalAfter = 4,
                ),
                result.copy(existingFingerprint = "", keptFingerprint = "", resultRange = null),
            )
            assertEquals(incoming, store.observations())
            assertEquals(90, store.retentionDays())
        }
        HistoryStore(context, dbName).use { assertEquals(90, it.retentionDays()) }
    }

    @Test
    fun replaceWithoutABackupRetentionIsRefusedAndChangesNothing() {
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 2 * day to 60)
            store.setRetentionDays(7, now)
            val before = store.observations()
            assertRefusal(ImportRefusal.REPLACE_NOT_ALLOWED) {
                store.importSamples(listOf(obs(now - day, 50)), ImportMode.REPLACE, backupRetentionDays = null, now = now)
            }
            store.assertUnchanged(before, 7)
        }
    }

    @Test
    fun replaceAppliesTheBackupsRetentionWindowBeforeCommit() {
        HistoryStore(context, dbName).use { store ->
            val incoming = listOf(obs(now - 20 * day, 70), obs(now - 1 * day, 60))
            val result = store.importSamples(incoming, ImportMode.REPLACE, backupRetentionDays = 7, now = now)
            assertEquals(1, result.outsideRetention)
            assertEquals(1, result.stored)
            assertEquals(1, result.totalAfter)
            assertEquals(listOf(60), store.observations().map { it.level })
        }
    }

    @Test
    fun replaceThatWouldStoreNothingIsRefusedAndKeepsHistoryAndRetention() {
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 10 * 60_000L to 90)
            val before = store.observations()
            // One valid row, but it is 40 days old and the backup's window is 30 days: it would leave an empty history.
            assertRefusal(ImportRefusal.NOTHING_TO_RESTORE) {
                store.importSamples(listOf(obs(now - 40 * day, 50)), ImportMode.REPLACE, backupRetentionDays = 30, now = now)
            }
            // Same when the backup's shorter window would also have changed the retention setting.
            assertRefusal(ImportRefusal.NOTHING_TO_RESTORE) {
                store.importSamples(listOf(obs(now - 10 * day, 50)), ImportMode.REPLACE, backupRetentionDays = 7, now = now)
            }
            // And when everything in the file is dated in the future.
            assertRefusal(ImportRefusal.NOTHING_TO_RESTORE) {
                store.importSamples(listOf(obs(now + 90_000L, 50)), ImportMode.REPLACE, backupRetentionDays = 90, now = now)
            }
            store.assertUnchanged(before, 30)
        }
        HistoryStore(context, dbName).use { it.assertUnchanged(listOf(obs(now - 10 * 60_000L, 90, plain = true)), 30) }
    }

    @Test
    fun replaceWithAnOldArchiveIsRefusedAndCollectionNeverEatsAnythingAfterwards() {
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 20 * 60_000L to 90, now - 10 * 60_000L to 91)
            store.setRetentionDays(30, now)
            val before = store.observations()
            // A valid file whose only sample is 366 days old: the old planner exempted it from age pruning, replaced
            // recent history with it, and the recorder deleted it on its second save.
            assertRefusal(ImportRefusal.NOTHING_TO_RESTORE) {
                store.importSamples(listOf(obs(now - 366 * day, 50)), ImportMode.REPLACE, backupRetentionDays = 30, now = now)
            }
            store.assertUnchanged(before, 30)
            store.record(reading(now - 5 * 60_000L, 40))
            store.record(reading(now, 39))
            assertEquals(listOf(90, 91, 40, 39), store.observations().map { it.level })
        }
    }

    @Test
    fun replacedHistorySurvivesRealCollectorSaves() {
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 20 * 60_000L to 90)
            val incoming = listOf(obs(now - 3 * day, 70), obs(now - 2 * day, 60), obs(now - 1 * day, 50))
            store.importSamples(incoming, ImportMode.REPLACE, backupRetentionDays = 7, now = now)
            store.record(reading(now - 5 * 60_000L, 40))
            store.record(reading(now, 39))
            store.record(reading(now + 6 * 60_000L, 38))
            assertEquals(incoming, store.observations().take(3))
            assertEquals(listOf(70, 60, 50, 40, 39, 38), store.observations().map { it.level })
        }
    }

    @Test
    fun commitRefusesWhenTheShownSummaryNoLongerMatches() {
        val contents = BackupContents(1, HistoryStore.SCHEMA_VERSION, null, now, 30, listOf(obs(now - 2 * day, 55)))
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 3 * day to 50, now - 20 * 60_000L to 45)
            val shown = HistoryBackup.preview(contents, store.observations(), store.retentionDays(), now)
            // A collector sample arriving while the dialog is open does not invalidate it when the dates the summary
            // promised (to the day) read the same.
            store.record(reading(now - 5 * 60_000L, 40))
            val result = store.importSamples(contents.samples, ImportMode.MERGE, 30, now, expected = shown.merge)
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
                store.importSamples(contents.samples, ImportMode.MERGE, 30, now, expected = shown.merge)
            }
            store.assertUnchanged(untouched, 90)
            // Time moved on until the sample falls outside the window.
            store.setRetentionDays(30, now)
            assertRefusal(ImportRefusal.PLAN_CHANGED) {
                store.importSamples(contents.samples, ImportMode.MERGE, 30, now + 40 * day, expected = shown.merge)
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
            val now2 = ImportPlanner.plan(contents.samples, before, ImportMode.MERGE, 30, 30, commitAt).outcome
            assertTrue(now2.copy(resultRange = shown.merge.resultRange).agreesWith(shown.merge))
            // ...only "your history will then cover ..." now ends on another day, so the promise cannot be accepted.
            assertTrue(!now2.agreesWith(shown.merge))
            assertRefusal(ImportRefusal.PLAN_CHANGED) {
                store.importSamples(contents.samples, ImportMode.MERGE, 30, commitAt, expected = shown.merge)
            }
            store.assertUnchanged(before, 30)
            // Shown again with the new range, the same merge is accepted.
            val reshown = HistoryBackup.preview(contents, store.observations(), store.retentionDays(), commitAt)
            val result = store.importSamples(contents.samples, ImportMode.MERGE, 30, commitAt, expected = reshown.merge)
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
            val result = store.importSamples(incoming, ImportMode.MERGE, backupRetentionDays = 30, now = now)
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
            val result = empty.importSamples(parsed.samples, ImportMode.MERGE, parsed.retentionDays, now, expected = preview.merge)
            assertEquals(preview.merge, result)
            assertEquals(listOf(80, 79), empty.observations().map { it.level })
            // Importing it again stays idempotent without losing either row.
            assertEquals(0, empty.importSamples(parsed.samples, ImportMode.MERGE, parsed.retentionDays, now).stored)
            assertEquals(listOf(80, 79), empty.observations().map { it.level })
        }
        context.deleteDatabase(otherDbName)
        HistoryStore(context, otherDbName).use { busy ->
            busy.seed(sameMs to 11) // an unrelated sample in the same millisecond
            val result = busy.importSamples(parsed.samples, ImportMode.MERGE, parsed.retentionDays, now)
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
            store.importSamples(incoming, ImportMode.MERGE, 30, now)
            val before = store.observations()
            val again = store.importSamples(incoming, ImportMode.MERGE, 30, now)
            assertEquals(0, again.stored)
            assertEquals(2, again.duplicates)
            assertEquals(before, store.observations())
        }
    }

    @Test
    fun mergeIntoEmptyDatabaseBehavesLikeAnImport() {
        HistoryStore(context, dbName).use { store ->
            val incoming = listOf(obs(now - 2 * day, 55, temperature = 28.5f), obs(now - 1 * day, 60))
            val result = store.importSamples(incoming, ImportMode.MERGE, 30, now)
            assertEquals(2, result.stored)
            assertEquals(incoming, store.observations())
        }
    }

    @Test
    fun mergeNeverShortensRetentionAndRaisesItWhenTheBackupIsLonger() {
        HistoryStore(context, dbName).use { store ->
            store.setRetentionDays(30, now)
            store.importSamples(listOf(obs(now - day, 50)), ImportMode.MERGE, backupRetentionDays = 7, now = now)
            assertEquals(30, store.retentionDays())
            val kept = store.importSamples(listOf(obs(now - 60 * day, 40)), ImportMode.MERGE, backupRetentionDays = 90, now = now)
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
            val result = store.importSamples(incoming, ImportMode.MERGE, backupRetentionDays = 30, now = now)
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
            val result = store.importSamples(listOf(obs(now - 45 * day, 30)), ImportMode.MERGE, backupRetentionDays = 30, now = now)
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
            val result = store.importSamples(incoming, ImportMode.MERGE, backupRetentionDays = 30, now = now)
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
            store.importSamples(listOf(obs(t + 5 * 60_000L, 78)), ImportMode.MERGE, 30, now)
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
                val result = store.importSamples(listOf(newer), ImportMode.MERGE, backupRetention, now)
                assertEquals("retention=$backupRetention", 0, result.stored)
                assertEquals(1, result.overCap)
                assertEquals(0, result.existingLost)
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
            val result = store.importSamples(parsed.samples, ImportMode.MERGE, parsed.retentionDays, now)
            assertEquals(0, result.existingLost)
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
            val result = store.importSamples(listOf(first) + older, ImportMode.MERGE, 30, now)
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
    fun replaceConfirmedForOneRowIsRefusedWhenTheCollectorRecordedAnotherMeanwhile() {
        val contents = BackupContents(1, HistoryStore.SCHEMA_VERSION, null, now, 30, listOf(obs(now - 2 * day, 55)))
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 3 * day to 50)
            val shown = HistoryBackup.preview(contents, store.observations(), store.retentionDays(), now).replace!!
            assertEquals(1, shown.existingLost)
            store.record(reading(now - 5 * 60_000L, 40)) // a second row appears while the dialog is open
            val two = store.observations()
            assertEquals(2, two.size)
            assertRefusal(ImportRefusal.PLAN_CHANGED) {
                store.importSamples(contents.samples, ImportMode.REPLACE, 30, now, expected = shown)
            }
            store.assertUnchanged(two, 30)
            // With a fresh preview the user agrees to deleting both, and that commit goes through.
            val fresh = HistoryBackup.preview(contents, store.observations(), store.retentionDays(), now).replace!!
            assertEquals(2, fresh.existingLost)
            store.importSamples(contents.samples, ImportMode.REPLACE, 30, now, expected = fresh)
            assertEquals(listOf(55), store.observations().map { it.level })
        }
    }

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
                store.importSamples(contents.samples, ImportMode.MERGE, 30, now, expected = shown)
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
            repeat(3) { store.importSamples(parsed.samples, ImportMode.MERGE, parsed.retentionDays, now) }
            assertEquals(1, store.observations().size)
            // The same holds for a negative zero that reaches the store without passing through the parser.
            val raw = obs(now - 2 * day, 70).copy(temperature = -0.0f)
            repeat(2) { store.importSamples(listOf(raw), ImportMode.MERGE, 30, now) }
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
            val result = store.importSamples(incoming, ImportMode.MERGE, 30, now)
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
            val result = store.importSamples(future, ImportMode.MERGE, 90, now)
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
    fun failedReplaceRollsBackAndLeavesHistoryAndRetentionUntouched() {
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 3 * day to 50, now - 2 * day to 60)
            store.setRetentionDays(30, now)
            val before = store.observations()
            failOnLevel77(store)
            val incoming = listOf(obs(now - day, 70), obs(now - 10 * 60_000L, 77), obs(now - 5 * 60_000L, 80))
            assertThrows(SQLiteException::class.java) {
                store.importSamples(incoming, ImportMode.REPLACE, backupRetentionDays = 90, now = now)
            }
            store.assertUnchanged(before, 30)
        }
        HistoryStore(context, dbName).use { store ->
            assertEquals(listOf(50, 60), store.observations().map { it.level })
            assertEquals(30, store.retentionDays())
        }
    }

    @Test
    fun failedMergeRollsBackAndLeavesHistoryAndRetentionUntouched() {
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 3 * day to 50, now - 1 * day to 60)
            val before = store.observations()
            failOnLevel77(store)
            val incoming = listOf(obs(now - 2 * day, 55), obs(now - 10 * 60_000L, 77))
            assertThrows(SQLiteException::class.java) {
                store.importSamples(incoming, ImportMode.MERGE, backupRetentionDays = 90, now = now)
            }
            store.assertUnchanged(before, 30)
        }
    }

    @Test
    fun failureAfterTheRetentionWriteRollsBackTheRetentionAndTheRowsAfterReopening() {
        for (mode in ImportMode.values()) {
            context.deleteDatabase(dbName)
            val rows = listOf(50, 60, 61).mapIndexed { i, level -> now - (3 - i) * day to level }
            HistoryStore(context, dbName).use { store ->
                store.seed(*rows.toTypedArray())
                assertEquals(30, store.retentionDays())
                failOnDeletingLevel60(store)
                // Retention goes 30 -> 90 before the old rows are deleted; deleting level 60 then fails.
                assertThrows(SQLiteException::class.java) {
                    store.importSamples(listOf(obs(now - 40 * day, 40), obs(now - 4 * day, 41)), mode, 90, now)
                }
            }
            HistoryStore(context, dbName).use { store ->
                assertEquals(mode.name, listOf(50, 60, 61), store.observations().map { it.level })
                assertEquals(mode.name, 30, store.retentionDays())
            }
        }
    }

    @Test
    fun storeStillWorksAfterAFailedImport() {
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 3 * day to 50)
            failOnLevel77(store)
            assertThrows(SQLiteException::class.java) {
                store.importSamples(listOf(obs(now - 10 * 60_000L, 77)), ImportMode.REPLACE, 30, now)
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
                store.importSamples(listOf(obs(now - day, 1)), ImportMode.REPLACE, backupRetentionDays = 14, now = now)
            }
            val tooMany = (0..HistoryStore.MAX_SAMPLES).map { obs(now - it * 1_000L, 1) }
            assertThrows(IllegalArgumentException::class.java) {
                store.importSamples(tooMany, ImportMode.MERGE, 30, now)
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
                ui.importSamples(incoming, ImportMode.MERGE, 30, now)
                worker.record(reading(now, 58))
                // A late reader that finished out of order is ignored, exactly as before the import.
                worker.record(reading(now - 60_000L, 57))
                assertEquals(listOf(55, 60, 58), ui.observations().map { it.level })
                // Re-importing the same backup later does not duplicate anything or drop the new sample.
                val again = ui.importSamples(incoming, ImportMode.MERGE, 30, now + 1_000L)
                assertEquals(0, again.stored)
                assertEquals(listOf(55, 60, 58), worker.observations().map { it.level })
                assertEquals(3, ui.observations().map { it.time }.toSet().size)
            }
        }
    }

    @Test
    fun retentionIsStillAppliedByRecordingAfterAMerge() {
        HistoryStore(context, dbName).use { store ->
            store.importSamples(listOf(obs(now - 20 * day, 70), obs(now - 1 * day, 60)), ImportMode.MERGE, 30, now)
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
            restored.importSamples(parsed.samples, ImportMode.REPLACE, parsed.retentionDays, now)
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
                ImportMode.REPLACE,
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
            assertEquals(1, preview.existingCount)
            newPhone.importSamples(parsed.samples, ImportMode.MERGE, parsed.retentionDays, now, expected = preview.merge)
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
                retentionDays = 7,
                samples = listOf(obs(now - day, 60), obs(now - 2 * day, 70)),
            )
            val preview = repository.previewImport(contents, now)
            assertEquals(2, preview.merge.stored)
            val result = repository.importHistory(contents, ImportMode.REPLACE, preview.replace, now)
            assertEquals(2, result.totalAfter)
            val exported = repository.backupContents("test", now)
            assertEquals(7, exported.retentionDays)
            assertEquals(contents.samples, exported.samples)
            assertTrue(repository.observations().isNotEmpty())

            // A legacy CSV (format 0) can only be merged, never used to replace the history.
            val legacy = contents.copy(formatVersion = 0, retentionDays = null)
            assertNull(HistoryBackup.preview(legacy, repository.observations(), 7, now).replace)
            assertRefusal(ImportRefusal.REPLACE_NOT_ALLOWED) { repository.importHistory(legacy, ImportMode.REPLACE, null, now) }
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
        for (mode in ImportMode.values()) {
            context.deleteDatabase(dbName)
            val store = HistoryStore(context, dbName)
            val repository = BatteryRepository(context, store, ownsStore = true)
            try {
                // The new phone is configured for 5,000 mAh. The old phone's session gained 20 points and 600,000 uAh,
                // which on its own reads as a 3,000 mAh battery and 60 % health.
                repository.setDesign(5_000)
                val oldPhone = chargeSession(now - 2 * day, firstLevel = 40, gain = 20, firstCounter = 1_000_000, microAmpHours = 600_000)
                val contents = BackupContents(1, HistoryStore.SCHEMA_VERSION, "test", now, 30, oldPhone)
                val preview = repository.previewImport(contents, now)
                val outcome = repository.importHistory(
                    contents,
                    mode,
                    if (mode == ImportMode.REPLACE) preview.replace else preview.merge,
                    now,
                )
                assertEquals("mode=$mode", oldPhone.size, outcome.stored)

                val snapshot = repository.snapshot(record = false)
                assertEquals("mode=$mode: the imported rows are in the history", oldPhone, snapshot.observations)
                assertTrue(
                    "mode=$mode: the imported session is still a session of the history",
                    snapshot.sessions.any { it.charging && it.end.level - it.start.level == 20 && it.capacity == 3_000 },
                )
                assertNull("mode=$mode: no capacity from another phone", snapshot.estimates.capacityMah)
                assertNull("mode=$mode: no health from another phone", snapshot.estimates.healthPercent)
                assertNull("mode=$mode: nor in the widget", repository.cachedHealthPercent())

                // A session this phone recorded itself is what the estimate uses, whatever was imported alongside it.
                store.insertLocal(chargeSession(now - day, firstLevel = 40, gain = 20, firstCounter = 1_000_000, microAmpHours = 1_000_000))
                repository.invalidateCapacityCache()
                val own = repository.snapshot(record = false)
                assertEquals("mode=$mode", 5_000, own.estimates.capacityMah)
                assertEquals("mode=$mode", 100, own.estimates.healthPercent)
                assertEquals("mode=$mode", 100, repository.cachedHealthPercent())
            } finally {
                repository.close()
            }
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
            val result = repository.importHistory(contents, ImportMode.MERGE, shown.merge, confirmedAt)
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
                val result = store.importSamples(incoming, ImportMode.MERGE, backupRetention, now)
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
                store.importSamples(listOf(obs(now - 10 * 60_000L, 70)), ImportMode.MERGE, 30, now)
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
                    assertEquals(1, store.importSamples(listOf(obs(now - 3 * 60_000L, 79)), ImportMode.MERGE, 30, now).stored)
                }
                store.record(reading(now, 79))
                val saved = store.observations()
                assertEquals("withMerge=$withMerge", if (withMerge) listOf(80, 79, 79) else listOf(80, 79), saved.map { it.level })
                assertEquals("withMerge=$withMerge: the local transition was recorded", now, saved.last().time)
            }
        }
    }

    @Test
    fun replaceStartsFreshSoTheJumpGuardDoesNotRememberTheReplacedHistory() {
        HistoryStore(context, dbName).use { store ->
            store.record(reading(now - 400 * day, 80)) // an old clock reading the recorder saved last
            store.importSamples(listOf(obs(now - 3 * day, 70)), ImportMode.REPLACE, 7, now)
            // Three days on is an ordinary gap from the replaced history (the old reading's 400 days are not remembered),
            // and every save prunes by the plain retention rule: the restored row is still inside the 7-day window.
            store.record(reading(now + 3 * day, 60))
            assertEquals(listOf(70, 60), store.observations().map { it.level })
            store.record(reading(now + 3 * day + 10 * 60_000L, 59))
            assertEquals(listOf(70, 60, 59), store.observations().map { it.level })
            store.record(reading(now + 5 * day, 55))
            assertEquals(listOf(60, 59, 55), store.observations().map { it.level })
            store.clear()
            store.record(reading(now + 4 * day, 50))
            assertEquals(listOf(50), store.observations().map { it.level })
        }
    }

    @Test
    fun replaceConsentIsRefusedWhenAHashCollidingRowReplacesTheOneThatWasShown() {
        val first = 1_791_410_065_410L
        val second = 1_800_000_000_000L
        val previewTime = first + 5 * 60_000L
        val contents = BackupContents(1, HistoryStore.SCHEMA_VERSION, null, previewTime, 90, listOf(obs(previewTime - 2 * day, 70)))
        HistoryStore(context, dbName).use { store ->
            store.setRetentionDays(90, previewTime)
            store.record(reading(first, 50))
            val shown = HistoryBackup.preview(contents, store.observations(), 90, previewTime).replace!!
            // The collector records the same payload much later; 90-day retention prunes the old row, so the count
            // stays one and both timestamps share a Long.hashCode.
            store.record(reading(second, 50))
            val current = store.observations()
            assertEquals(listOf(second), current.map { it.time })
            assertEquals(1, shown.existingLost)
            assertRefusal(ImportRefusal.PLAN_CHANGED) {
                store.importSamples(contents.samples, ImportMode.REPLACE, 90, previewTime, expected = shown)
            }
            store.assertUnchanged(current, 90)
        }
    }

    @Test
    fun consentIsRefusedWhenTheKeptAndSkippedRowsSwapWhileTheCountsStayTheSame() {
        // Row a is inside the 7-day window with the restore grace to spare now and outside it 40 minutes later; row b is
        // dated ten minutes ahead (future-dated, skipped) now and valid 40 minutes later.
        val a = obs(now - 7 * day + 90 * 60_000L, 41)
        val b = obs(now + 10 * 60_000L, 42)
        val contents = BackupContents(1, HistoryStore.SCHEMA_VERSION, null, now, 7, listOf(a, b))
        for (mode in ImportMode.values()) {
            context.deleteDatabase(dbName)
            HistoryStore(context, dbName).use { store ->
                store.setRetentionDays(7, now)
                store.seed(now - day to 50)
                val before = store.observations()
                val preview = HistoryBackup.preview(contents, before, 7, now)
                val shown = if (mode == ImportMode.REPLACE) preview.replace!! else preview.merge
                assertEquals(1, shown.stored)
                assertEquals(1, shown.futureDated)
                // Forty minutes later the first row is outside the window and the second is eligible; the destination is the same.
                assertRefusal(ImportRefusal.PLAN_CHANGED) {
                    store.importSamples(contents.samples, mode, 7, now + 40 * 60_000L, expected = shown)
                }
                store.assertUnchanged(before, 7)
            }
        }
    }

    // --- a backup exported a minute ago restores in full ---------------------------------------------------------------

    @Test
    fun aBackupExportedInTheSameMinuteIsRestoredInBothModesAndTheFirstDestinationReadingIsKept() {
        val exportedAt = now - 20_000L
        val contents = BackupContents(
            1,
            HistoryStore.SCHEMA_VERSION,
            null,
            exportedAt,
            30,
            listOf(obs(now - 10 * 60_000L, 80), obs(exportedAt, 79)),
        )
        for (mode in ImportMode.values()) {
            context.deleteDatabase(dbName)
            HistoryStore(context, dbName).use { store ->
                // The destination's own first reading, taken a few seconds before the file is picked.
                store.record(reading(now - 30_000L, 90))
                val shown = HistoryBackup.preview(contents, store.observations(), store.retentionDays(), now)
                val choice = if (mode == ImportMode.REPLACE) shown.replace!! else shown.merge
                assertEquals("mode=$mode: both rows are offered", 2, choice.stored)
                assertEquals("mode=$mode: nothing is refused", 0, choice.notKept)

                val result = store.importSamples(contents.samples, mode, 30, now, expected = choice)
                assertEquals("mode=$mode", 2, result.stored)
                val rows = store.observations()
                assertTrue("mode=$mode: the same-minute row is stored", rows.any { it.time == exportedAt && it.level == 79 })
                if (mode == ImportMode.MERGE) {
                    assertEquals("mode=$mode: the first destination reading is kept", listOf(90), store.storedRows().localObservations.map { it.level })
                }

                // A reading the collector took while the import ran, older than the newest imported row, is still saved:
                // the recorder compares with the last row this device recorded, never with an imported one.
                store.record(reading(now - 25_000L, 91))
                assertTrue("mode=$mode: the collector's reading is not dropped", store.observations().any { it.level == 91 })
            }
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
            store.importSamples(listOf(oldPhone), ImportMode.MERGE, 30, now)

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
                ImportMode.REPLACE,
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

    // The collector-queued-behind-an-import cases (committed and rolled back after the writes) live in
    // HistoryEvictionTest, which reports when the collector is really contending for the lock.
}

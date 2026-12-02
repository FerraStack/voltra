package dev.voltra

import android.app.Application
import android.database.sqlite.SQLiteException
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

/** Every test uses a temporary database name and never touches the user's `history.db`. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HistoryImportTest {
    private lateinit var context: Application
    private val dbName = "history-import-unit-test.db"
    private val otherDbName = "history-import-unit-test-other.db"
    private val now = 1_800_000_000_000L
    private val day = HistoryStore.DAY_MS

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
                    tooRecent = 0,
                    duplicates = 0,
                    stored = 4,
                    outsideRetention = 0,
                    overCap = 0,
                    existingLost = 2,
                    totalAfter = 4,
                ),
                result,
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
            // And when everything in the file is too recent to import.
            assertRefusal(ImportRefusal.NOTHING_TO_RESTORE) {
                store.importSamples(listOf(obs(now + 90_000L, 50)), ImportMode.REPLACE, backupRetentionDays = 90, now = now)
            }
            store.assertUnchanged(before, 30)
        }
        HistoryStore(context, dbName).use { it.assertUnchanged(listOf(obs(now - 10 * 60_000L, 90, plain = true)), 30) }
    }

    @Test
    fun oldBackupBeyondTheClockJumpGuardIsNotPrunedAwayAtImport() {
        HistoryStore(context, dbName).use { store ->
            val incoming = listOf(obs(now - 400 * day, 70), obs(now - 399 * day, 60))
            val result = store.importSamples(incoming, ImportMode.REPLACE, backupRetentionDays = 7, now = now)
            assertEquals(2, result.totalAfter)
            assertEquals(0, result.outsideRetention)
        }
    }

    @Test
    fun commitRefusesWhenTheShownSummaryNoLongerMatches() {
        val contents = BackupContents(1, HistoryStore.SCHEMA_VERSION, null, now, 30, listOf(obs(now - 2 * day, 55)))
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 3 * day to 50)
            val shown = HistoryBackup.preview(contents, store.observations(), store.retentionDays(), now)
            // A collector sample arriving while the dialog is open does not invalidate it.
            store.record(reading(now - 5 * 60_000L, 40))
            val result = store.importSamples(contents.samples, ImportMode.MERGE, 30, now, expected = shown.merge)
            assertEquals(1, result.stored)
            assertEquals(listOf(50, 55, 40), store.observations().map { it.level })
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
            assertEquals(HistoryStore.MAX_SAMPLES - 3, result.stored)
            assertEquals(3, result.overCap)
            assertEquals(HistoryStore.MAX_SAMPLES, result.totalAfter)
            val points = store.observations()
            assertEquals(HistoryStore.MAX_SAMPLES, points.size)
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

    // --- clock-skewed input ------------------------------------------------------------------------------------

    @Test
    fun futureDatedRowsAreSkippedAndTheNextLiveSampleIsKept() {
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 30 * 60_000L to 70)
            val incoming = listOf(obs(now + 90_000L, 1), obs(now - 5 * 60_000L, 2))
            val result = store.importSamples(incoming, ImportMode.MERGE, 30, now)
            assertEquals(1, result.tooRecent)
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
            assertEquals(HistoryStore.MAX_SAMPLES, result.tooRecent)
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
}

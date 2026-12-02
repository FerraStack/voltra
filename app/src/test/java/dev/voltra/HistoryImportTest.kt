package dev.voltra

import android.app.Application
import android.database.sqlite.SQLiteException
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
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

    private fun obs(time: Long, level: Int, temperature: Float? = null, counter: Int? = null) = Observation(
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

    // --- replace ---------------------------------------------------------------------------------------------

    @Test
    fun replaceStoresBackupExactlyInFileOrderAndAdoptsRetention() {
        val incoming = listOf(
            obs(now - 3 * day, 70, temperature = 30.1f, counter = 2_000_000),
            obs(now - 2 * day, 60),
            obs(now - 2 * day, 59), // same timestamp: replace keeps the file as written
            obs(now - 1 * day, 50),
        )
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 5 * day to 90, now - 4 * day to 85)
            val result = store.importSamples(incoming, ImportMode.REPLACE, backupRetentionDays = 90, now = now)
            assertEquals(ImportResult(imported = 4, duplicates = 0, prunedByLimits = 0, total = 4, retentionDays = 90), result)
            assertEquals(incoming, store.observations())
            assertEquals(90, store.retentionDays())
        }
        HistoryStore(context, dbName).use { assertEquals(90, it.retentionDays()) }
    }

    @Test
    fun replaceWithLegacyBackupKeepsDeviceRetention() {
        HistoryStore(context, dbName).use { store ->
            store.setRetentionDays(7, now)
            val result = store.importSamples(listOf(obs(now - day, 50)), ImportMode.REPLACE, backupRetentionDays = null, now = now)
            assertEquals(7, result.retentionDays)
            assertEquals(7, store.retentionDays())
        }
    }

    @Test
    fun replaceAppliesTheBackupsRetentionWindowBeforeCommit() {
        HistoryStore(context, dbName).use { store ->
            val incoming = listOf(obs(now - 20 * day, 70), obs(now - 1 * day, 60))
            val result = store.importSamples(incoming, ImportMode.REPLACE, backupRetentionDays = 7, now = now)
            assertEquals(1, result.prunedByLimits)
            assertEquals(1, result.total)
            assertEquals(listOf(60), store.observations().map { it.level })
        }
    }

    @Test
    fun oldBackupBeyondTheClockJumpGuardIsNotPrunedAwayAtImport() {
        HistoryStore(context, dbName).use { store ->
            val incoming = listOf(obs(now - 400 * day, 70), obs(now - 399 * day, 60))
            val result = store.importSamples(incoming, ImportMode.REPLACE, backupRetentionDays = 7, now = now)
            assertEquals(2, result.total)
            assertEquals(0, result.prunedByLimits)
        }
    }

    // --- merge -----------------------------------------------------------------------------------------------

    @Test
    fun mergeAddsOnlyNewSamplesKeepsExistingOnesAndOrdersByTime() {
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 3 * day to 50, now - 1 * day to 60, now - 1 * HistoryStore.DAY_MS / 24 to 70)
            val incoming = listOf(
                obs(now - 2 * day, 55),
                obs(now - 1 * day, 99), // same timestamp as an existing sample: existing one wins
                obs(now - 30 * 60_000L, 75),
            )
            val result = store.importSamples(incoming, ImportMode.MERGE, backupRetentionDays = 30, now = now)
            assertEquals(2, result.imported)
            assertEquals(1, result.duplicates)
            assertEquals(5, result.total)
            assertEquals(listOf(50, 55, 60, 70, 75), store.observations().map { it.level })
            assertEquals(store.observations().map { it.time }.sorted(), store.observations().map { it.time })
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
            assertEquals(0, again.imported)
            assertEquals(2, again.duplicates)
            assertEquals(before, store.observations())
        }
    }

    @Test
    fun mergeIntoEmptyDatabaseBehavesLikeAnImport() {
        HistoryStore(context, dbName).use { store ->
            val incoming = listOf(obs(now - 2 * day, 55, temperature = 28.5f), obs(now - 1 * day, 60))
            val result = store.importSamples(incoming, ImportMode.MERGE, 30, now)
            assertEquals(2, result.imported)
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
            assertEquals(2, result.imported)
            assertEquals(1, result.prunedByLimits)
            assertEquals(listOf(55, 60), store.observations().map { it.level })
        }
    }

    @Test
    fun mergeRespectsTheSampleCapByDroppingTheOldestSamples() {
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 1_000L to 11, now - 500L to 12, now to 13)
            val incoming = (0 until HistoryStore.MAX_SAMPLES).map { obs(now - 10 * 60_000L - (it * 1_000L), 50) }
            val result = store.importSamples(incoming, ImportMode.MERGE, backupRetentionDays = 30, now = now)
            assertEquals(HistoryStore.MAX_SAMPLES, result.imported)
            assertEquals(3, result.prunedByLimits)
            assertEquals(HistoryStore.MAX_SAMPLES, result.total)
            val points = store.observations()
            assertEquals(HistoryStore.MAX_SAMPLES, points.size)
            assertEquals(listOf(11, 12, 13), points.takeLast(3).map { it.level })
            assertEquals(points.map { it.time }.sorted(), points.map { it.time })
        }
    }

    // --- transaction / rollback -----------------------------------------------------------------------------

    private fun failOnLevel77(store: HistoryStore) {
        store.writableDatabase.execSQL(
            "CREATE TRIGGER fail_on_77 BEFORE INSERT ON samples WHEN NEW.level = 77 BEGIN SELECT RAISE(ABORT, 'boom'); END",
        )
    }

    @Test
    fun failedReplaceRollsBackAndLeavesHistoryAndRetentionUntouched() {
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 3 * day to 50, now - 2 * day to 60)
            store.setRetentionDays(30, now)
            val before = store.observations()
            failOnLevel77(store)
            val incoming = listOf(obs(now - day, 70), obs(now - 1_000L, 77), obs(now - 500L, 80))
            assertThrows(SQLiteException::class.java) {
                store.importSamples(incoming, ImportMode.REPLACE, backupRetentionDays = 90, now = now)
            }
            assertEquals(before, store.observations())
            assertEquals(30, store.retentionDays())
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
            val incoming = listOf(obs(now - 2 * day, 55), obs(now - 1_000L, 77))
            assertThrows(SQLiteException::class.java) {
                store.importSamples(incoming, ImportMode.MERGE, backupRetentionDays = 90, now = now)
            }
            assertEquals(before, store.observations())
            assertEquals(30, store.retentionDays())
        }
    }

    @Test
    fun storeStillWorksAfterAFailedImport() {
        HistoryStore(context, dbName).use { store ->
            store.seed(now - 3 * day to 50)
            failOnLevel77(store)
            assertThrows(SQLiteException::class.java) {
                store.importSamples(listOf(obs(now - 1_000L, 77)), ImportMode.REPLACE, 30, now)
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
                store.importSamples(listOf(obs(now, 1)), ImportMode.REPLACE, backupRetentionDays = 14, now = now)
            }
            val tooMany = (0..HistoryStore.MAX_SAMPLES).map { obs(now - it * 1_000L, 1) }
            assertThrows(IllegalArgumentException::class.java) {
                store.importSamples(tooMany, ImportMode.MERGE, 30, now)
            }
            assertEquals(listOf(50), store.observations().map { it.level })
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
                assertEquals(0, again.imported)
                assertEquals(listOf(55, 60, 58), worker.observations().map { it.level })
                assertEquals(3, ui.sampleTimes().toSet().size)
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

    // --- end to end: export file -> import into another phone -------------------------------------------------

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
            val preview = HistoryBackup.preview(parsed, newPhone.sampleTimes())
            assertEquals(3, preview.newCount)
            assertEquals(1, preview.existingCount)
            newPhone.importSamples(parsed.samples, ImportMode.MERGE, parsed.retentionDays, now)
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
            val preview = repository.previewImport(contents)
            assertEquals(2, preview.newCount)
            val result = repository.importHistory(contents, ImportMode.REPLACE, now)
            assertEquals(2, result.total)
            val exported = repository.backupContents("test", now)
            assertEquals(7, exported.retentionDays)
            assertEquals(contents.samples, exported.samples)
            assertTrue(repository.observations().isNotEmpty())
        } finally {
            repository.close()
        }
    }
}

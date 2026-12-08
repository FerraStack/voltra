package dev.voltra

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Times [HistoryStore.record] on identical full (20,000-row) histories. It touches only what exists both on the base
 * revision and here (the store's public `record` and the table's original columns), so CI copies this one file onto
 * the base checkout and runs it on both, alternately, on the same runner (job "Time the recorder at a full history").
 * It prints one `BENCH` line per scenario and repeat; it asserts the table stays at 20,000 rows and never a time, so it
 * cannot fail on a slow machine. Temporary database only.
 *
 *  - `save-at-cap`: every call stores a reading (its level changes) into a full table, so each one prunes by time and
 *    evicts one row over the cap: the worst case of the recorder's hot path;
 *  - `skip`: every call is a reading the recorder decides not to store (same level half a second later, so the whole
 *    run stays under the five-minute save threshold and the last row id never changes): the cost of the "last row"
 *    lookup alone;
 *  - `save-at-cap-after-merges` (only where the table has the `imported` column): half the rows are marked as rows
 *    merges added, as after a few imports.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RecordBenchmarkTest {
    private lateinit var context: Application
    private val dbName = "record-benchmark.db"
    private val minute = 60_000L
    private val start = 1_800_000_000_000L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(dbName)
    }

    @After
    fun tearDown() {
        context.deleteDatabase(dbName)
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

    /** A full history of [HistoryStore.MAX_SAMPLES] rows, one per minute, in the original columns only. */
    private fun fill(store: HistoryStore) {
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            val statement = db.compileStatement(
                "INSERT INTO samples(time,level,plugged,charging,screen_on,plug_type) VALUES (?, ?, 0, 0, 1, 0)",
            )
            for (i in 0 until HistoryStore.MAX_SAMPLES) {
                statement.clearBindings()
                statement.bindLong(1, start + i * minute)
                statement.bindLong(2, 30L + i % 40)
                statement.executeInsert()
            }
            statement.close()
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun hasColumn(store: HistoryStore, column: String): Boolean =
        store.readableDatabase.rawQuery("PRAGMA table_info(samples)", null).use { c ->
            var found = false
            while (c.moveToNext()) if (c.getString(c.getColumnIndexOrThrow("name")) == column) found = true
            found
        }

    private fun lastId(store: HistoryStore): Long =
        store.readableDatabase.rawQuery("SELECT MAX(id) FROM samples", null).use {
            it.moveToFirst()
            it.getLong(0)
        }

    private fun count(store: HistoryStore): Long =
        store.readableDatabase.rawQuery("SELECT COUNT(*) FROM samples", null).use {
            it.moveToFirst()
            it.getLong(0)
        }

    private fun report(scenario: String, repeat: Int, micros: List<Long>) {
        val sorted = micros.sorted()
        fun percentile(p: Double) = sorted[((sorted.size - 1) * p).toInt()]
        println(
            "BENCH scenario=$scenario repeat=$repeat saves=${sorted.size} " +
                "median_us=${percentile(0.5)} p95_us=${percentile(0.95)} mean_us=${sorted.average().toLong()} max_us=${sorted.last()}",
        )
    }

    private fun timeCalls(store: HistoryStore, readings: List<Reading>): List<Long> {
        // The first calls warm the JIT and the statement cache; they are not reported.
        readings.take(WARMUP).forEach { store.record(it) }
        return readings.drop(WARMUP).map { r ->
            val t0 = System.nanoTime()
            store.record(r)
            (System.nanoTime() - t0) / 1_000
        }
    }

    @Test
    fun recordOnAFullHistory() {
        val last = start + (HistoryStore.MAX_SAMPLES - 1) * minute
        for (repeat in 1..REPEATS) {
            // Every call stores a reading (the level changes, ten minutes apart) and evicts one row over the cap.
            context.deleteDatabase(dbName)
            HistoryStore(context, dbName).use { store ->
                fill(store)
                val saves = (1..WARMUP + CALLS).map { reading(last + it * 10 * minute, 50 + it % 2) }
                report("save-at-cap", repeat, timeCalls(store, saves))
                assertEquals(HistoryStore.MAX_SAMPLES.toLong(), count(store))
            }

            // Every call is a reading the recorder does not store: it only has to look at the last row.
            context.deleteDatabase(dbName)
            HistoryStore(context, dbName).use { store ->
                fill(store)
                store.record(reading(last + 10 * minute, 50))
                val idBefore = lastId(store)
                // Half a second apart: the whole run spans well under the recorder's five-minute save threshold, so no
                // call (warm-up or timed) may store anything.
                val skips = (1..WARMUP + CALLS).map { reading(last + 10 * minute + it * SKIP_STEP_MS, 50) }
                assertTrue("the fixture stays under the save threshold", (WARMUP + CALLS) * SKIP_STEP_MS < 5 * minute)
                report("skip", repeat, timeCalls(store, skips))
                assertEquals("no skipped reading was saved", idBefore, lastId(store))
                assertEquals(HistoryStore.MAX_SAMPLES.toLong(), count(store))
            }

            context.deleteDatabase(dbName)
            HistoryStore(context, dbName).use { store ->
                fill(store)
                if (hasColumn(store, "imported")) {
                    val origin = if (hasColumn(store, "local")) ", local = 0" else ""
                    store.writableDatabase.execSQL("UPDATE samples SET imported = 1 + (id % 3)$origin WHERE id % 2 = 0")
                    val saves = (1..WARMUP + CALLS).map { reading(last + it * 10 * minute, 50 + it % 2) }
                    report("save-at-cap-after-merges", repeat, timeCalls(store, saves))
                    assertEquals(HistoryStore.MAX_SAMPLES.toLong(), count(store))
                }
            }
        }
    }

    private companion object {
        const val REPEATS = 5
        const val WARMUP = 20
        const val CALLS = 300
        const val SKIP_STEP_MS = 500L
    }
}

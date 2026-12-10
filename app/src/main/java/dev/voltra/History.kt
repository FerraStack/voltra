package dev.voltra

import android.content.ContentValues
import android.content.Context
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlin.math.abs
import kotlin.math.roundToInt

enum class CapacityExclusionReason {
    NO_CHARGE_COUNTER,
    INSUFFICIENT_CHARGE_SPAN,
    SESSION_TOO_SHORT,
    SESSION_TOO_LONG,
    COUNTER_DID_NOT_INCREASE,
    OUT_OF_RANGE,
}

/** Samples are snapshots, not continuous observation. Long gaps end a session. */
data class Observation(
    val time: Long,
    val level: Int,
    val plugged: Boolean,
    val charging: Boolean,
    val counter: Int?,
    val temperature: Float?,
    val screenOn: Boolean? = null,
    val plugType: Int? = null,
    val currentMicroamps: Int? = null,
    val voltageMv: Int? = null,
) {
    /**
     * The value SQLite hands back for this row. A REAL column does not keep the sign of zero (a stored -0.0 reads as
     * 0.0) while data-class equality tells the two apart, so rows are compared and written in this canonical form.
     */
    fun canonical(): Observation =
        if (temperature != null && temperature == 0f && temperature.toRawBits() != 0) copy(temperature = 0f) else this
}

data class BatterySession(
    val start: Observation,
    val end: Observation,
    val charging: Boolean,
    val sampleCount: Int,
    val peakTemperature: Float? = null,
) {
    val capacity: Int?
        get() = if (charging) {
            BatteryMath.capacity(
                Sample(start.level, start.counter, start.time),
                Sample(end.level, end.counter, end.time),
            )
        } else {
            null
        }

    val capacityReason: CapacityExclusionReason?
        get() {
            if (!charging || capacity != null) return null
            return when {
                start.counter == null || end.counter == null -> CapacityExclusionReason.NO_CHARGE_COUNTER
                end.level - start.level < 10 -> CapacityExclusionReason.INSUFFICIENT_CHARGE_SPAN
                end.time - start.time < 5 * 60_000L -> CapacityExclusionReason.SESSION_TOO_SHORT
                end.time - start.time > 72 * 60 * 60_000L -> CapacityExclusionReason.SESSION_TOO_LONG
                end.counter <= start.counter -> CapacityExclusionReason.COUNTER_DID_NOT_INCREASE
                else -> CapacityExclusionReason.OUT_OF_RANGE
            }
        }

    val rate: Double?
        get() {
            if (charging || start.plugged || end.plugged) return null
            val elapsed = (end.time - start.time) / 60_000.0
            val drop = start.level - end.level
            return if (elapsed >= 10 && drop >= 2) drop / elapsed else null
        }
}

object Sessions {
    const val MAX_GAP = 75 * 60_000L

    /**
     * Groups [readings] (in storage order) into sessions. With [sources] (one per reading) a change of source ends the
     * session as well: readings from two phones, or from a file and this phone, never form one session, so no
     * duration, drop or rate is derived across them.
     */
    fun group(readings: List<Observation>, sources: List<Int>? = null): List<BatterySession> {
        if (readings.isEmpty()) return emptyList()
        require(sources == null || sources.size == readings.size)
        val result = mutableListOf<BatterySession>()
        var start = readings.first()
        var previous = start
        var count = 1
        var peakTemperature = start.temperature
        for (index in 1 until readings.size) {
            val next = readings[index]
            val gap = next.time - previous.time
            val counterDelta = if (next.counter != null && previous.counter != null) {
                next.counter.toLong() - previous.counter
            } else {
                null
            }
            val reset = (sources != null && sources[index] != sources[index - 1]) ||
                gap !in 1..MAX_GAP ||
                next.plugged != previous.plugged ||
                next.charging != previous.charging ||
                (next.plugged && next.plugType != null && previous.plugType != null && next.plugType != previous.plugType) ||
                (next.charging && next.level < previous.level - 2) ||
                (!next.plugged && next.level > previous.level + 2) ||
                (next.charging && counterDelta != null && counterDelta < -100_000) ||
                (!next.plugged && counterDelta != null && counterDelta > 100_000)
            if (reset) {
                result.add(BatterySession(start, previous, start.charging, count, peakTemperature))
                start = next
                count = 1
                peakTemperature = next.temperature
            } else {
                count++
                next.temperature?.let { peakTemperature = maxOf(peakTemperature ?: it, it) }
            }
            previous = next
        }
        result.add(BatterySession(start, previous, start.charging, count, peakTemperature))
        return result
    }

    fun chargeRemaining(sessions: List<BatterySession>, reading: Reading): Int? {
        if (!reading.charging || reading.level !in 0..99) return null
        val current = sessions.lastOrNull() ?: return null
        val elapsed = (current.end.time - current.start.time) / 60_000.0
        val gain = current.end.level - current.start.level
        if (!current.charging || reading.time - current.end.time !in 0..MAX_GAP || elapsed < 10 || gain < 2) {
            return null
        }
        return ((100 - reading.level) * elapsed / gain).roundToInt().coerceAtMost(7 * 24 * 60)
    }

    fun averageSpeed(sessions: List<BatterySession>, charging: Boolean, plugType: Int? = null): Double? {
        var minutes = 0.0
        var change = 0
        sessions.forEach { session ->
            val elapsed = (session.end.time - session.start.time) / 60_000.0
            val delta = if (charging) session.end.level - session.start.level else session.start.level - session.end.level
            if (session.charging == charging &&
                (charging || !session.start.plugged) &&
                (plugType == null || session.start.plugType == plugType) &&
                elapsed >= 10 &&
                delta >= 2
            ) {
                minutes += elapsed
                change += delta
            }
        }
        return if (minutes > 0) change * 60.0 / minutes else null
    }

    /** The charges that measure capacity: the set [capacity] is estimated from, and the count the Health screen shows. */
    fun qualifying(sessions: List<BatterySession>): List<BatterySession> = sessions.filter { it.capacity != null }

    fun capacity(sessions: List<BatterySession>): Int? {
        val values = qualifying(sessions)
            .mapNotNull { session -> session.capacity?.let { it to (session.end.level - session.start.level) } }
            .takeLast(10)
            .sortedBy { it.first }
        if (values.isEmpty()) return null
        val totalWeight = values.sumOf { it.second }
        var weight = 0
        values.forEachIndexed { index, (capacity, chargeSpan) ->
            weight += chargeSpan
            if (weight * 2 > totalWeight) return capacity
            if (weight * 2 == totalWeight && index + 1 < values.size) {
                return ((capacity + values[index + 1].first) / 2.0).roundToInt()
            }
        }
        return values.last().first
    }

    /** The pairs of neighbouring readings that come from one source (all of them without [sources]). */
    private fun neighbours(points: List<Observation>, sources: List<Int>?): List<Pair<Observation, Observation>> {
        require(sources == null || sources.size == points.size)
        return (1 until points.size)
            .filter { sources == null || sources[it] == sources[it - 1] }
            .map { points[it - 1] to points[it] }
    }

    fun observedScreenMinutes(points: List<Observation>, now: Long, screenOn: Boolean, sources: List<Int>? = null): Int {
        val since = now - 24 * 60 * 60_000L
        val duration = neighbours(points, sources).sumOf { (a, b) ->
            val gap = b.time - a.time
            if (a.time >= since && b.time <= now && a.screenOn == screenOn && b.screenOn == screenOn && gap in 1..MAX_GAP) {
                gap
            } else {
                0L
            }
        }
        return (duration / 60_000).coerceAtMost(24 * 60).toInt()
    }

    /** A rough subset of intervals whose end points report the same screen state. */
    fun screenRemaining(
        points: List<Observation>,
        level: Int,
        plugged: Boolean,
        screenOn: Boolean,
        sources: List<Int>? = null,
    ): Int? {
        if (plugged || level <= 0) return null
        var minutes = 0.0
        var drop = 0
        neighbours(points, sources).forEach { (a, b) ->
            val elapsed = b.time - a.time
            val delta = a.level - b.level
            if (!a.plugged && !b.plugged && a.screenOn == screenOn && b.screenOn == screenOn && elapsed in 1..MAX_GAP && delta in 0..10) {
                minutes += elapsed / 60_000.0
                drop += delta
            }
        }
        if (minutes < 10 || drop < 2) return null
        return (level * minutes / drop).roundToInt().coerceAtMost(7 * 24 * 60)
    }

    fun remaining(sessions: List<BatterySession>, level: Int, plugged: Boolean): Int? {
        if (plugged || level <= 0) return null
        val recent = sessions.filter { it.rate != null }.takeLast(5)
        if (recent.isEmpty()) return null
        val totalDrop = recent.sumOf { it.start.level - it.end.level }
        val totalMinutes = recent.sumOf { (it.end.time - it.start.time) / 60_000.0 }
        return (level * totalMinutes / totalDrop).roundToInt().coerceAtMost(7 * 24 * 60)
    }
}

/** The stored rows in insertion order, with whether this device recorded each itself (rather than a file adding it). */
class StoredRows(
    val observations: List<Observation>,
    private val local: List<Boolean>,
    /** Per row, a label of the source of a file that added it: equal for two rows exactly when one source of one merge added both. */
    importSources: List<Int> = List(observations.size) { 0 },
) {
    init {
        require(observations.size == local.size && observations.size == importSources.size)
    }

    /**
     * Per row, where it came from: [LOCAL_SOURCE] for a row this device recorded itself, otherwise the import
     * source of a merge it came from (see [HistoryStore.importSamples]: a merge tags each source its file names with an
     * origin of its own). Readings of two sources are two phones' readings (or two files'): they are never one
     * session and never one rate ([Sessions.group]).
     */
    val sources: List<Int> = observations.indices.map { if (local[it]) LOCAL_SOURCE else importSources[it] }

    /** Only the rows this device recorded: what estimates about the device in hand may be computed from. */
    val localObservations: List<Observation>
        get() = observations.filterIndexed { index, _ -> local[index] }

    /** The sessions of the whole history, kept apart wherever the source of the readings changes. */
    fun sessions(): List<BatterySession> = Sessions.group(observations, sources)

    companion object {
        const val LOCAL_SOURCE = -1
    }
}

class HistoryStore(
    context: Context,
    name: String = DEFAULT_DB_NAME,
) : SQLiteOpenHelper(context.applicationContext, name, null, DB_VERSION) {

    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.rawQuery("PRAGMA busy_timeout = $BUSY_TIMEOUT_MS", null).use { cursor ->
            cursor.moveToFirst()
        }
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        if (!db.isReadOnly) {
            db.beginTransaction()
            try {
                db.rawQuery("PRAGMA busy_timeout = $BUSY_TIMEOUT_MS", null).use { cursor ->
                    cursor.moveToFirst()
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE samples (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "time INTEGER NOT NULL, " +
                "level INTEGER NOT NULL, " +
                "plugged INTEGER NOT NULL, " +
                "charging INTEGER NOT NULL, " +
                "counter INTEGER, " +
                "temperature REAL, " +
                "screen_on INTEGER, " +
                "plug_type INTEGER, " +
                "current_ua INTEGER, " +
                "voltage_mv INTEGER, " +
                "imported INTEGER NOT NULL DEFAULT 0, " +
                "local INTEGER NOT NULL DEFAULT 1)",
        )
        db.execSQL("CREATE INDEX samples_time ON samples(time)")
        db.execSQL(EVICTION_INDEX_SQL)
        db.execSQL(LOCAL_INDEX_SQL)
        db.execSQL("CREATE TABLE history_settings (key TEXT PRIMARY KEY, value INTEGER NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // 10: no schema change and no row is rewritten. The values in `imported` and `local` gained meanings a
        // version-9 build would misread (it takes some tags of merged rows for local rows), so the number alone makes
        // such a build refuse to open the file (SQLiteOpenHelper's default onDowngrade) instead of reading it wrongly.
        if (oldVersion >= 9) return
        if (oldVersion < 2) db.execSQL("ALTER TABLE samples ADD COLUMN screen_on INTEGER")
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE samples RENAME TO samples_old")
            onCreate(db)
            db.execSQL(
                "INSERT INTO samples(time, level, plugged, charging, counter, temperature, screen_on) " +
                    "SELECT time, level, plugged, charging, counter, temperature, screen_on FROM samples_old ORDER BY time",
            )
            db.execSQL("DROP TABLE samples_old")
        } else {
            if (oldVersion < 4) db.execSQL("ALTER TABLE samples ADD COLUMN plug_type INTEGER")
            if (oldVersion < 5) {
                db.execSQL("ALTER TABLE samples ADD COLUMN current_ua INTEGER")
                db.execSQL("ALTER TABLE samples ADD COLUMN voltage_mv INTEGER")
            }
            if (oldVersion < 6) {
                db.execSQL("CREATE TABLE history_settings (key TEXT PRIMARY KEY, value INTEGER NOT NULL)")
            }
            if (oldVersion < 7) {
                db.execSQL("ALTER TABLE samples ADD COLUMN imported INTEGER NOT NULL DEFAULT 0")
            }
            if (oldVersion < 9) {
                // 9: where a row came from is its own column, apart from the eviction generation `imported`. Every
                // row an earlier version marked as imported (generation above 0) came from a file, so it is not local.
                db.execSQL("ALTER TABLE samples ADD COLUMN local INTEGER NOT NULL DEFAULT 1")
                db.execSQL("UPDATE samples SET local = 0 WHERE imported > 0")
            }
        }
        // 8: the eviction lookup is served by an index, and the version-7 marker of the recorder's last save is gone
        // (the recorder compares against the last locally recorded row itself, which the version-9 index serves).
        // Rows and their `imported` values are untouched: a version-7 row marked 1 is simply generation 1.
        db.execSQL("DROP INDEX IF EXISTS samples_evict")
        db.execSQL(EVICTION_INDEX_SQL)
        db.execSQL("CREATE INDEX IF NOT EXISTS samples_local ON samples(local, id)")
        db.delete("history_settings", "key = ?", arrayOf("last_recorded_ms"))
    }

    private fun retentionDays(db: SQLiteDatabase): Int =
        db.rawQuery("SELECT value FROM history_settings WHERE key = 'retention_days'", null).use { cursor ->
            if (cursor.moveToFirst()) {
                cursor.getInt(0).takeIf { it in RETENTION_OPTIONS } ?: DEFAULT_RETENTION_DAYS
            } else {
                DEFAULT_RETENTION_DAYS
            }
        }

    fun retentionDays(): Int = retentionDays(readableDatabase)

    fun setRetentionDays(days: Int, now: Long = System.currentTimeMillis()) {
        require(days in RETENTION_OPTIONS)
        val db = writableDatabase
        db.beginTransaction()
        try {
            val previous = retentionDays(db)
            val values = ContentValues().apply {
                put("key", "retention_days")
                put("value", days)
            }
            check(db.insertWithOnConflict("history_settings", null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L)
            if (days < previous) {
                db.delete("samples", "time < ?", arrayOf((now - days * DAY_MS).toString()))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun record(r: Reading) {
        if (r.level !in 0..100) return
        val db = writableDatabase
        onRecordAttempt?.invoke()
        db.beginTransaction()
        try {
            // Decisions compare against the last row this device recorded itself, never against a row an import added
            // (the old phone's history, merged in): an imported sample must not hide a real transition or a clock jump
            // from the recorder. Where a row came from is the `local` column; the eviction rank `imported` is a
            // different question.
            val latest = db.rawQuery(
                "SELECT time, level, plugged, charging, screen_on, plug_type, temperature FROM samples " +
                    "WHERE local = 1 ORDER BY id DESC LIMIT 1",
                null,
            ).use { c ->
                if (c.moveToFirst()) {
                    listOf(
                        c.getLong(0),
                        c.getInt(1).toLong(),
                        c.getInt(2).toLong(),
                        c.getInt(3).toLong(),
                        if (c.isNull(4)) -1L else c.getInt(4).toLong(),
                        if (c.isNull(5)) -1L else c.getInt(5).toLong(),
                        if (c.isNull(6)) Long.MIN_VALUE else (c.getFloat(6) * 10).roundToInt().toLong(),
                    )
                } else {
                    null
                }
            }
            // Concurrent readers can finish out of order; do not erase newer samples for a small delay.
            if (latest != null && r.time < latest[0] && latest[0] - r.time <= 120_000) {
                db.setTransactionSuccessful()
                return
            }
            val clockChanged = latest != null && r.time < latest[0]
            val suspiciousForwardJump = latest != null && r.time - latest[0] > MAX_FORWARD_JUMP_MS
            val temperatureChanged = r.temperature != null && latest != null &&
                (latest[6] == Long.MIN_VALUE || abs((r.temperature * 10).roundToInt().toLong() - latest[6]) >= 20)
            val shouldSave = latest == null ||
                clockChanged ||
                temperatureChanged ||
                r.time - latest[0] >= 5 * 60_000 ||
                r.level.toLong() != latest[1] ||
                (if (r.plugged) 1L else 0L) != latest[2] ||
                (if (r.charging) 1L else 0L) != latest[3] ||
                (if (r.screenOn) 1L else 0L) != latest[4] ||
                r.plugType.toLong() != latest[5]
            if (shouldSave) {
                val values = ContentValues().apply {
                    put("time", r.time)
                    put("level", r.level)
                    put("plugged", if (r.plugged) 1 else 0)
                    put("charging", if (r.charging) 1 else 0)
                    put("screen_on", if (r.screenOn) 1 else 0)
                    put("plug_type", r.plugType)
                    r.counter?.let { put("counter", it) }
                    r.temperature?.let { put("temperature", it) }
                    r.current?.let { put("current_ua", it) }
                    r.voltage?.let { put("voltage_mv", it) }
                }
                db.insertWithOnConflict("samples", null, values, SQLiteDatabase.CONFLICT_REPLACE)
                // Every save prunes by its own time, by the same boundary an import judges the file's rows by (see
                // [ImportPlanner.plan]): a row dated before `save time - retention` goes, one dated at it stays.
                // Guard against clock forward jumps (> 365 days) wiping historical data.
                if (!suspiciousForwardJump) {
                    db.delete("samples", "time < ?", arrayOf((r.time - retentionDays(db) * DAY_MS).toString()))
                }
                // Over the cap, the newest merge goes first (oldest sample time first within it, whatever order and
                // source the file gave its rows): rows the device recorded itself are 0 and go last, and rows an
                // earlier merge added go after the rows the current merge added. So no merge can push a row that was
                // already stored out earlier than it would have gone without that merge. `imported` is only this
                // priority, highest first (see [MERGE_STRIDE]; the bare numbers of a version-9 development build go
                // highest number first, insertion order within one number); which source of a file a row came from is
                // the separate `local` origin tag. The lookup is served by [EVICTION_INDEX_SQL]: with nothing imported
                // this is the base behaviour (lowest id first) at the cost of one index probe.
                val excess = DatabaseUtils.queryNumEntries(db, "samples") - MAX_SAMPLES
                if (excess > 0) {
                    db.execSQL(
                        "DELETE FROM samples WHERE id IN " +
                            "(SELECT id FROM samples ORDER BY imported DESC, id ASC LIMIT $excess)",
                    )
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun observations(): List<Observation> = readRows(readableDatabase).observations

    /** The stored rows and, for each, whether this device recorded it itself (see [StoredRows.localObservations]). */
    fun storedRows(): StoredRows = readRows(readableDatabase).let { StoredRows(it.observations, it.local, it.importSources) }

    /**
     * [evictionRanks]: the raw `imported` value of each row (see [record] and [MERGE_STRIDE]). [origins]: the raw
     * `local` tag of each row. [local]: whether this device recorded the row. [importSources]: for a row a file added,
     * a label that is equal for two rows exactly when they come from the same source of the same merge (labels are
     * dense and only meaningful within this read).
     */
    private class RowSet(
        val observations: List<Observation>,
        val evictionRanks: List<Long>,
        val origins: List<Int>,
        val local: List<Boolean>,
        val importSources: List<Int>,
    )

    /**
     * The stored rows in insertion order. For each: its eviction rank (0 for a row the device recorded, higher for a
     * row a merge added; see [record]'s cap eviction), whether this device recorded it itself, and which source of a
     * merge added it. The source is the merge ([mergeNumber] of the rank) together with the `local` tag:
     * [LOCAL_ORIGIN] for a row this device recorded, otherwise `-n` for the n-th source (0-based) of the file that
     * added the row. A version-9 development build could write 0 in every imported row and number each source as a
     * merge of its own; such a bare number is below [MERGE_BASE] and is read as it stands, however large it is, so
     * rows of two of those sources still differ by merge number.
     */
    private fun readRows(db: SQLiteDatabase): RowSet {
        val result = mutableListOf<Observation>()
        val evictionRanks = mutableListOf<Long>()
        val origins = mutableListOf<Int>()
        val local = mutableListOf<Boolean>()
        val importSources = mutableListOf<Int>()
        val labels = HashMap<Pair<Long, Int>, Int>()
        db.rawQuery(
            "SELECT time,level,plugged,charging,counter,temperature,screen_on,plug_type,current_ua,voltage_mv,imported,local " +
                "FROM (SELECT * FROM samples ORDER BY id DESC LIMIT $MAX_SAMPLES) ORDER BY id",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val rank = c.getLong(10)
                val origin = c.getInt(11)
                evictionRanks.add(rank)
                origins.add(origin)
                local.add(origin == LOCAL_ORIGIN)
                importSources.add(labels.getOrPut(mergeNumber(rank) to origin) { labels.size })
                result.add(
                    Observation(
                        time = c.getLong(0),
                        level = c.getInt(1),
                        plugged = c.getInt(2) != 0,
                        charging = c.getInt(3) != 0,
                        counter = if (c.isNull(4)) null else c.getInt(4),
                        temperature = if (c.isNull(5)) null else c.getFloat(5),
                        screenOn = if (c.isNull(6)) null else c.getInt(6) != 0,
                        plugType = if (c.isNull(7)) null else c.getInt(7),
                        currentMicroamps = if (c.isNull(8)) null else c.getInt(8),
                        voltageMv = if (c.isNull(9)) null else c.getInt(9),
                    ).canonical(),
                )
            }
        }
        return RowSet(result, evictionRanks, origins, local, importSources)
    }

    /**
     * Merges already-validated [samples] into the history in one transaction. The plan ([ImportPlanner]) is computed
     * inside the transaction, which holds the database write lock, from the rows and retention actually stored at that
     * moment, so a collector write, a retention change or the passage of time since the summary was shown cannot slip
     * past it: if [expected] (the outcome the user agreed to) no longer matches, [ImportRefusal.PLAN_CHANGED] is thrown
     * and nothing changes. A merge never deletes a stored row. Any exception rolls everything back: previous rows and
     * retention setting stay as they were.
     *
     * [sources] says which source of the file each sample comes from ([BackupContents.sources]; null: all one). Every
     * source a merge adds gets an origin tag of its own, so the rows of two phones never become one session, however
     * they were woven together. All rows of one merge share one merge number and are ranked within it by sample time,
     * which is what the recorder evicts by: the oldest sample the merge added goes first, whichever source it came from
     * and wherever the file listed it.
     */
    fun importSamples(
        samples: List<Observation>,
        backupRetentionDays: Int?,
        now: Long = System.currentTimeMillis(),
        expected: ImportOutcome? = null,
        sources: List<Int>? = null,
    ): ImportOutcome {
        require(samples.size <= MAX_SAMPLES) { "Too many samples: ${samples.size}" }
        require(backupRetentionDays == null || backupRetentionDays in RETENTION_OPTIONS)
        require(sources == null || sources.size == samples.size) { "One source per sample is needed" }
        val db = writableDatabase
        db.beginTransaction()
        try {
            val currentRetention = retentionDays(db)
            val stored = readRows(db)
            val existing = stored.observations
            val plan = ImportPlanner.plan(samples, existing, currentRetention, backupRetentionDays, now, sources)
            val outcome = plan.outcome
            if (expected != null && !outcome.agreesWith(expected)) throw ImportException(ImportRefusal.PLAN_CHANGED)
            if (outcome.stored == 0) {
                // Nothing new to add: leave the history and the retention setting exactly as they are.
                db.setTransactionSuccessful()
                return outcome.copy(retentionDays = currentRetention, totalAfter = existing.size)
            }
            if (outcome.retentionDays != currentRetention) {
                val values = ContentValues().apply {
                    put("key", "retention_days")
                    put("value", outcome.retentionDays)
                }
                check(db.insertWithOnConflict("history_settings", null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L)
            }
            // A merge gives every row it adds a rank under the next merge number and leaves every stored row's rank
            // and origin as they were: the recorder evicts the highest rank first, so rows already on the device
            // always rank ahead of the rows this merge adds, and within the merge the oldest sample goes first. The
            // rank comes from the sample's time, not from its position: the rows are stored in the file's order (it
            // carries the clock-rollback boundaries), which need not be time order. Equal times: the earlier position
            // goes first, the planner's rule for the cap. Which source of the file a row came from is a different
            // question, kept in the origin tag (numbered in the order the sources first appear), so the sources stay
            // apart afterwards ([StoredRows.sources]). No row from a file is a row this device recorded itself.
            val merge = (stored.evictionRanks.maxOfOrNull { mergeNumber(it) } ?: 0L) + 1
            val oldestFirst = plan.fileSources.indices
                .filter { plan.fileSources[it] != null }
                .sortedWith(compareBy<Int>({ plan.samples[it].time }, { it }))
            check(oldestFirst.size < MERGE_STRIDE)
            val rankAt = HashMap<Int, Long>()
            oldestFirst.forEachIndexed { age, index ->
                rankAt[index] = MERGE_BASE + merge * MERGE_STRIDE + (oldestFirst.size - age)
            }
            val sourceNumber = HashMap<Int, Int>()
            var nextExisting = 0
            val rows = plan.fileSources.mapIndexed { index, source ->
                if (source == null) {
                    StoredOrigin(stored.evictionRanks[nextExisting], stored.origins[nextExisting++])
                } else {
                    StoredOrigin(rankAt.getValue(index), -sourceNumber.getOrPut(source) { sourceNumber.size })
                }
            }
            db.delete("samples", null, null)
            insertSamples(db, plan.samples, rows)
            afterWritesInTransaction?.invoke()
            db.setTransactionSuccessful()
            return outcome
        } finally {
            db.endTransaction()
        }
    }

    private class StoredOrigin(val evictionRank: Long, val origin: Int)

    private fun insertSamples(db: SQLiteDatabase, samples: List<Observation>, origins: List<StoredOrigin>) {
        require(samples.size == origins.size)
        db.compileStatement(
            "INSERT INTO samples(time,level,plugged,charging,counter,temperature,screen_on,plug_type,current_ua,voltage_mv,imported,local) " +
                "VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
        ).use { statement ->
            for ((index, s) in samples.withIndex()) {
                statement.clearBindings()
                statement.bindLong(11, origins[index].evictionRank)
                statement.bindLong(12, origins[index].origin.toLong())
                statement.bindLong(1, s.time)
                statement.bindLong(2, s.level.toLong())
                statement.bindLong(3, if (s.plugged) 1L else 0L)
                statement.bindLong(4, if (s.charging) 1L else 0L)
                s.counter?.let { statement.bindLong(5, it.toLong()) }
                s.temperature?.let { statement.bindDouble(6, it.toDouble()) }
                s.screenOn?.let { statement.bindLong(7, if (it) 1L else 0L) }
                s.plugType?.let { statement.bindLong(8, it.toLong()) }
                s.currentMicroamps?.let { statement.bindLong(9, it.toLong()) }
                s.voltageMv?.let { statement.bindLong(10, it.toLong()) }
                statement.executeInsert()
            }
        }
    }

    fun clear() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("samples", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Test seam: runs inside [importSamples]' transaction, after the rows were deleted and written and before the
     * commit, so a test can hold the write lock open (or fail the import after its writes) while a collector write
     * queues behind it. Always null in the app.
     */
    @Volatile
    internal var afterWritesInTransaction: (() -> Unit)? = null

    /** Test seam: runs when [record] is about to ask for the write lock, so a test knows a writer is contending. */
    @Volatile
    internal var onRecordAttempt: (() -> Unit)? = null

    companion object {
        const val DEFAULT_DB_NAME = "history.db"

        /** The `local` tag of a row this device recorded itself; a row a file added has `-n` for its n-th source (0-based). */
        const val LOCAL_ORIGIN = 1

        /** Version of the sample columns a backup carries (see `docs/BACKUP_FORMAT.md`); it does not change with [DB_VERSION]. */
        const val SCHEMA_VERSION = 6

        /**
         * Version of the database file: 7 added `imported` (what tells the recorder which rows to evict first),
         * 8 added the index that serves the recorder's eviction lookup, 9 added `local` (whether this device recorded
         * the row itself) and the index that serves the recorder's last-local-row lookup. 10 has the schema of 9: it
         * only keeps a version-9 build, which would misread the values written now, from opening the file.
         */
        const val DB_VERSION = 10

        /**
         * Where the ranked `imported` values start. Every value below it is a bare merge number (0: recorded here), as
         * databases written before version 10 hold: those builds computed the number in a 32-bit `Int`, so none is
         * above [Int.MAX_VALUE], far below this. The two ranges cannot collide, and every ranked value is above every
         * bare one, so a later merge is always evicted ahead of what such a build stored. A `Long` has room above the
         * base for more than 9 * 10^13 merge numbers of [MERGE_STRIDE] values each.
         */
        const val MERGE_BASE = 1_000_000_000_000_000L

        /**
         * The span of `imported` values that belongs to one merge. A row the n-th merge added holds
         * `MERGE_BASE + n * MERGE_STRIDE + rank`, where the rank counts from 1 for the merge's newest sample up to its
         * oldest, so "highest value first" evicts the newest merge first and the oldest sample first within it.
         */
        const val MERGE_STRIDE = 100_000L

        /** The number of the merge that wrote this `imported` value; 0 for a row no merge added. */
        fun mergeNumber(evictionRank: Long): Long =
            if (evictionRank < MERGE_BASE) evictionRank else (evictionRank - MERGE_BASE) / MERGE_STRIDE

        const val EVICTION_INDEX_SQL = "CREATE INDEX samples_evict ON samples(imported DESC, id ASC)"
        const val LOCAL_INDEX_SQL = "CREATE INDEX samples_local ON samples(local, id)"
        const val DEFAULT_RETENTION_DAYS = 30
        const val MAX_SAMPLES = 20_000
        const val BUSY_TIMEOUT_MS = 5000
        const val DAY_MS = 24 * 60 * 60_000L
        const val MAX_FORWARD_JUMP_MS = 365L * DAY_MS
        val RETENTION_OPTIONS = listOf(7, 30, 90)

        @Volatile
        private var instance: HistoryStore? = null

        fun getInstance(context: Context): HistoryStore =
            instance ?: synchronized(this) {
                instance ?: HistoryStore(context.applicationContext, DEFAULT_DB_NAME).also { instance = it }
            }
    }
}

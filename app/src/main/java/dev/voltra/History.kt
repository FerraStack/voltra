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

    fun group(readings: List<Observation>): List<BatterySession> {
        if (readings.isEmpty()) return emptyList()
        val result = mutableListOf<BatterySession>()
        var start = readings.first()
        var previous = start
        var count = 1
        var peakTemperature = start.temperature
        for (next in readings.drop(1)) {
            val gap = next.time - previous.time
            val counterDelta = if (next.counter != null && previous.counter != null) {
                next.counter.toLong() - previous.counter
            } else {
                null
            }
            val reset = gap !in 1..MAX_GAP ||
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

    fun capacity(sessions: List<BatterySession>): Int? {
        val values = sessions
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

    fun observedScreenMinutes(points: List<Observation>, now: Long, screenOn: Boolean): Int {
        val since = now - 24 * 60 * 60_000L
        val duration = points.zipWithNext().sumOf { (a, b) ->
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
    fun screenRemaining(points: List<Observation>, level: Int, plugged: Boolean, screenOn: Boolean): Int? {
        if (plugged || level <= 0) return null
        var minutes = 0.0
        var drop = 0
        points.zipWithNext().forEach { (a, b) ->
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
                "imported INTEGER NOT NULL DEFAULT 0)",
        )
        db.execSQL("CREATE INDEX samples_time ON samples(time)")
        db.execSQL("CREATE TABLE history_settings (key TEXT PRIMARY KEY, value INTEGER NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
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
        }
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

    /**
     * Time of the reading the recorder itself saved last, kept apart from the rows so that rows added by an import
     * cannot stand in for it (see [record]). Null when the recorder has not saved since the history was last
     * emptied, or before this value existed.
     */
    private fun lastRecordedMs(db: SQLiteDatabase): Long? =
        db.rawQuery("SELECT value FROM history_settings WHERE key = '$KEY_LAST_RECORDED'", null).use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0) else null
        }

    private fun setLastRecordedMs(db: SQLiteDatabase, time: Long) {
        val values = ContentValues().apply {
            put("key", KEY_LAST_RECORDED)
            put("value", time)
        }
        check(db.insertWithOnConflict("history_settings", null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L)
    }

    private fun forgetLastRecorded(db: SQLiteDatabase) {
        db.delete("history_settings", "key = ?", arrayOf(KEY_LAST_RECORDED))
    }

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
            val latest = db.rawQuery(
                "SELECT time, level, plugged, charging, screen_on, plug_type, temperature FROM samples ORDER BY id DESC LIMIT 1",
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
            // The jump is measured from the last reading the recorder saved, not from the last row: an import can
            // add rows newer than that, and they must not hide a clock jump from this guard.
            val previousSaved = if (latest == null) null else lastRecordedMs(db) ?: latest[0]
            val suspiciousForwardJump = previousSaved != null && r.time - previousSaved > MAX_FORWARD_JUMP_MS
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
                setLastRecordedMs(db, r.time)
                // Guard against clock forward jumps (> 365 days) wiping historical data.
                if (!suspiciousForwardJump) {
                    db.delete("samples", "time < ?", arrayOf((r.time - retentionDays(db) * DAY_MS).toString()))
                }
                // Over the cap, rows added by a merge go first (oldest first), then the oldest rows by insertion order.
                // Nothing the device recorded itself is evicted while an imported row can be evicted instead, so a merge
                // can never push a stored row out earlier than it would have gone without the merge.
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

    fun observations(): List<Observation> = readObservations(readableDatabase)

    private fun readObservations(db: SQLiteDatabase): List<Observation> = readRows(db).first

    /** The stored rows in insertion order, and for each whether a merge added it (see [record]'s cap eviction). */
    private fun readRows(db: SQLiteDatabase): Pair<List<Observation>, List<Boolean>> {
        val result = mutableListOf<Observation>()
        val imported = mutableListOf<Boolean>()
        db.rawQuery(
            "SELECT time,level,plugged,charging,counter,temperature,screen_on,plug_type,current_ua,voltage_mv,imported " +
                "FROM (SELECT * FROM samples ORDER BY id DESC LIMIT $MAX_SAMPLES) ORDER BY id",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                imported.add(c.getInt(10) != 0)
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
        return result to imported
    }

    /**
     * Imports already-validated [samples] in one transaction. The plan ([ImportPlanner]) is computed inside the
     * transaction, which holds the database write lock, from the rows and retention actually stored at that moment, so
     * a collector write, a retention change or the passage of time since the summary was shown cannot slip past it:
     *  - if [expected] (the outcome the user agreed to) no longer matches, [ImportRefusal.PLAN_CHANGED] is thrown and
     *    nothing changes. For a replace that includes the exact set of stored rows being deleted;
     *  - a replace that would store nothing is refused ([ImportRefusal.NOTHING_TO_RESTORE]) instead of erasing history;
     *  - a replace needs [backupRetentionDays], which only a checksummed backup carries ([ImportRefusal.REPLACE_NOT_ALLOWED]).
     * A merge never deletes a stored row. Any exception rolls everything back: previous rows and retention setting
     * stay as they were.
     */
    fun importSamples(
        samples: List<Observation>,
        mode: ImportMode,
        backupRetentionDays: Int?,
        now: Long = System.currentTimeMillis(),
        expected: ImportOutcome? = null,
    ): ImportOutcome {
        require(samples.size <= MAX_SAMPLES) { "Too many samples: ${samples.size}" }
        require(backupRetentionDays == null || backupRetentionDays in RETENTION_OPTIONS)
        if (mode == ImportMode.REPLACE && backupRetentionDays == null) {
            throw ImportException(ImportRefusal.REPLACE_NOT_ALLOWED)
        }
        val db = writableDatabase
        db.beginTransaction()
        try {
            val currentRetention = retentionDays(db)
            val (existing, existingImported) = readRows(db)
            val plan = ImportPlanner.plan(samples, existing, mode, currentRetention, backupRetentionDays, now)
            val outcome = plan.outcome
            if (expected != null && !outcome.agreesWith(expected)) throw ImportException(ImportRefusal.PLAN_CHANGED)
            if (outcome.stored == 0) {
                if (mode == ImportMode.REPLACE) throw ImportException(ImportRefusal.NOTHING_TO_RESTORE)
                // Nothing new to add: leave the history and the retention setting exactly as they are.
                db.setTransactionSuccessful()
                return outcome.copy(retentionDays = currentRetention, existingLost = 0, totalAfter = existing.size)
            }
            if (outcome.retentionDays != currentRetention) {
                val values = ContentValues().apply {
                    put("key", "retention_days")
                    put("value", outcome.retentionDays)
                }
                check(db.insertWithOnConflict("history_settings", null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L)
            }
            if (mode == ImportMode.REPLACE) {
                forgetLastRecorded(db)
            } else if (existing.isNotEmpty() && lastRecordedMs(db) == null) {
                // History from before the marker existed: pin it to the newest stored row so rows added below do not
                // become the recorder's reference.
                setLastRecordedMs(db, existing.last().time)
            }
            // A merge marks the rows it adds, and keeps the mark on rows an earlier merge added: the recorder evicts
            // those first when the cap is reached. A replace stores the backup as the device's own history.
            var nextExisting = 0
            val imported = plan.added.map { added ->
                if (mode == ImportMode.MERGE) added || existingImported[nextExisting++] else false
            }
            db.delete("samples", null, null)
            insertSamples(db, plan.samples, imported)
            afterWritesInTransaction?.invoke()
            db.setTransactionSuccessful()
            return outcome
        } finally {
            db.endTransaction()
        }
    }

    private fun insertSamples(db: SQLiteDatabase, samples: List<Observation>, imported: List<Boolean>) {
        require(samples.size == imported.size)
        db.compileStatement(
            "INSERT INTO samples(time,level,plugged,charging,counter,temperature,screen_on,plug_type,current_ua,voltage_mv,imported) " +
                "VALUES (?,?,?,?,?,?,?,?,?,?,?)",
        ).use { statement ->
            for ((index, s) in samples.withIndex()) {
                statement.clearBindings()
                statement.bindLong(11, if (imported[index]) 1L else 0L)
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
            forgetLastRecorded(db)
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

        /** Version of the sample columns a backup carries (see `docs/BACKUP_FORMAT.md`); it does not change with [DB_VERSION]. */
        const val SCHEMA_VERSION = 6

        /** Version of the database file: 7 added the `imported` mark that tells the recorder which rows to evict first. */
        const val DB_VERSION = 7
        const val DEFAULT_RETENTION_DAYS = 30
        const val MAX_SAMPLES = 20_000
        const val BUSY_TIMEOUT_MS = 5000
        const val DAY_MS = 24 * 60 * 60_000L
        const val MAX_FORWARD_JUMP_MS = 365L * DAY_MS
        private const val KEY_LAST_RECORDED = "last_recorded_ms"
        val RETENTION_OPTIONS = listOf(7, 30, 90)

        @Volatile
        private var instance: HistoryStore? = null

        fun getInstance(context: Context): HistoryStore =
            instance ?: synchronized(this) {
                instance ?: HistoryStore(context.applicationContext, DEFAULT_DB_NAME).also { instance = it }
            }
    }
}

package dev.voltra

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.TimeZone

enum class ImportMode { MERGE, REPLACE }

/** Why an import was stopped before it changed anything. */
enum class ImportRefusal {
    /** Nothing from the file would be stored (everything is future-dated, outside retention, or already here). */
    NOTHING_TO_RESTORE,

    /** The history, the retention setting or the time moved since the summary was shown, so its numbers are stale. */
    PLAN_CHANGED,

    /** A file without an integrity trailer was offered as a replacement. */
    REPLACE_NOT_ALLOWED,
}

class ImportException(val reason: ImportRefusal, message: String = reason.name) : Exception(message)

/**
 * What an import does (preview) or did (result). Every count is computed by [ImportPlanner], which preview and
 * database commit share, so the numbers the user agrees to are the numbers that are applied.
 */
data class ImportOutcome(
    val mode: ImportMode,
    /** Retention setting after the import. */
    val retentionDays: Int,
    /** Samples in the file. */
    val received: Int,
    /** Samples skipped because they are dated after the moment of the import (a wrong clock or an edited file). */
    val futureDated: Int,
    /** Merge only: samples that are already stored on this device. */
    val duplicates: Int,
    /** Samples from the file that are stored after the import. */
    val stored: Int,
    /**
     * Samples from the file dropped because retention would not keep them: older than the retention window, or about
     * to leave it within [ImportPlanner.RESTORE_GRACE_MS] of the import (a row the next saves would prune is not
     * "restored"). Counted before anything is deleted, so the preview shows exactly what the import refuses.
     */
    val outsideRetention: Int,
    /** Samples from the file dropped because the history is full (oldest first). */
    val overCap: Int,
    /** Samples already on this device that the import removes (replace: all of them). */
    val existingLost: Int,
    /** Samples on this device after the import. */
    val totalAfter: Int,
    /**
     * SHA-256 of the stored rows a replace would delete (empty for a merge, which deletes nothing). It makes the
     * consent specific: any row recorded, pruned or changed while the dialog was open changes it, so the old consent
     * no longer applies. (A 32-bit hash is not enough: two different histories can collide.)
     */
    val existingFingerprint: String = "",
    /** SHA-256 of the rows from the file that this import stores, in order: the exact rows the user agreed to. */
    val keptFingerprint: String = "",
    /**
     * First and last time of the whole history after the import: the "your history will then cover" range the summary
     * promises. A merge's range includes the rows already stored, so a collector write can change it.
     */
    val resultRange: TimeRange? = null,
) {
    /**
     * True when this outcome is the one the user was shown: same mode and retention, the same rows from the file
     * stored, and every count the dialog showed (skipped as future-dated, outside retention, over the cap, already
     * present) unchanged. For a replace it is also exactly the same stored rows being deleted. Samples the collector
     * adds to a merge do not change what it deletes (nothing), so they do not matter, except that the summary promises
     * the dates the history will cover afterwards: those must still read the same, to the day in [zone] (the unit the
     * summary shows), or the promise the user accepted is no longer the result.
     */
    fun agreesWith(shown: ImportOutcome, zone: TimeZone = TimeZone.getDefault()): Boolean =
        sameDays(resultRange, shown.resultRange, zone) &&
            mode == shown.mode &&
            retentionDays == shown.retentionDays &&
            received == shown.received &&
            futureDated == shown.futureDated &&
            duplicates == shown.duplicates &&
            stored == shown.stored &&
            outsideRetention == shown.outsideRetention &&
            overCap == shown.overCap &&
            existingLost == shown.existingLost &&
            keptFingerprint == shown.keptFingerprint &&
            existingFingerprint == shown.existingFingerprint &&
            (mode == ImportMode.MERGE || totalAfter == shown.totalAfter)

    /** Samples from the file that are read but not kept for any reason other than being duplicates. */
    val notKept: Int get() = futureDated + outsideRetention + overCap
}

/** First and last time of a set of samples. */
data class TimeRange(val fromMs: Long, val toMs: Long)

/** True when both ranges are absent, or both start and end on the same calendar days in [zone]. */
internal fun sameDays(a: TimeRange?, b: TimeRange?, zone: TimeZone): Boolean {
    if (a == null || b == null) return a == null && b == null
    fun day(ms: Long) = Math.floorDiv(ms + zone.getOffset(ms), HistoryStore.DAY_MS)
    return day(a.fromMs) == day(b.fromMs) && day(a.toMs) == day(b.toMs)
}

/**
 * The planned result: [samples] is exactly what the table holds afterwards, in storage (acquisition) order. [added]
 * says, position by position, which of them come from the file (the rest are rows already stored, untouched).
 */
class ImportPlan(
    val outcome: ImportOutcome,
    val samples: List<Observation>,
    val added: List<Boolean>,
) {
    init {
        require(samples.size == added.size)
    }

    /** The rows from the file this plan stores, in storage order. */
    val keptRows: List<Observation> get() = samples.filterIndexed { index, _ -> added[index] }
}

/**
 * Pure planning of an import: no database access, no clock reads. Rules, in order:
 *
 *  1. Samples dated after [now] are skipped and counted as future-dated. A sample at or before `now` is valid, however
 *     close to `now` it is: the recorder compares each reading with the last row *this device recorded* (never with an
 *     imported row), so an imported row cannot make it drop a reading, and a backup exported a minute ago can be
 *     restored as it is. The first reading this device took stays the first local row.
 *  2. Merge keeps every stored sample exactly as it is, in its order, and weaves the new ones in by time ([weave]); a
 *     clock rollback that already splits two sessions stays split. Replace stores the file's rows as written and is the
 *     only mode that deletes stored rows.
 *  3. Rows from the file that retention would not keep are refused here, before anything is deleted, and counted in
 *     [ImportOutcome.outsideRetention] for the preview: a row older than the retention window, or one that would be
 *     older than it within [RESTORE_GRACE_MS] of the import. There is no exemption for old archives and no later
 *     protection for a row at the edge: the recorder prunes by its own clock on every save, so a row that the plan
 *     keeps is one that stays inside the window for at least [RESTORE_GRACE_MS] after the import, however many saves
 *     the collector makes in that time (it is the plain retention rule, nothing is held back for a first save). After
 *     that the row ages out like any other.
 *  4. If the history would exceed the sample cap, the oldest rows *of the file* (by time, earlier position first on a
 *     tie) are dropped. A merge never evicts a stored row, so no input order can push out newer local history.
 *     The cap is [CAPACITY], one below the table's size limit: the recorder evicts the first row by insertion order
 *     when its next save would exceed [HistoryStore.MAX_SAMPLES], and that save follows an import immediately, so the
 *     import leaves that one slot free instead of letting its own refresh evict a row.
 */
object ImportPlanner {
    /**
     * How long a row the plan keeps is guaranteed to stay inside the retention window after the import: one hour, so a
     * Replace that reports a row as restored does not lose it to the collector's next saves, even when the app is
     * reopened some minutes later. The preview counts what this refuses with the other rows retention would not keep.
     */
    const val RESTORE_GRACE_MS = 60 * 60_000L

    /** Rows an import may leave in the table: room is kept for the recorder's very next save. */
    const val CAPACITY = HistoryStore.MAX_SAMPLES - 1

    fun retentionAfter(
        mode: ImportMode,
        currentRetentionDays: Int,
        backupRetentionDays: Int?,
    ): Int = when (mode) {
        ImportMode.REPLACE -> backupRetentionDays ?: currentRetentionDays
        ImportMode.MERGE -> maxOf(currentRetentionDays, backupRetentionDays ?: currentRetentionDays)
    }

    fun plan(
        incoming: List<Observation>,
        existing: List<Observation>,
        mode: ImportMode,
        currentRetentionDays: Int,
        backupRetentionDays: Int?,
        now: Long,
    ): ImportPlan {
        val retention = retentionAfter(mode, currentRetentionDays, backupRetentionDays)
        // Compare and store rows the way the database returns them (see Observation.canonical).
        val eligible = incoming.map { it.canonical() }.filter { it.time <= now }
        val futureDated = incoming.size - eligible.size

        val base = if (mode == ImportMode.REPLACE) emptyList() else existing
        val fresh = if (mode == ImportMode.MERGE) HistoryBackup.newSamples(eligible, existing) else eligible
        val duplicates = if (mode == ImportMode.MERGE) eligible.size - fresh.size else 0

        val oldest = now + RESTORE_GRACE_MS - retention * HistoryStore.DAY_MS
        val durable = fresh.filter { it.time >= oldest }
        val outsideRetention = fresh.size - durable.size

        val room = (CAPACITY - base.size).coerceAtLeast(0)
        val kept = newestOf(durable, room)
        val overCap = durable.size - kept.size

        val woven = weave(base, kept)
        val samples = woven.map { it.first }
        return ImportPlan(
            outcome = ImportOutcome(
                mode = mode,
                retentionDays = retention,
                received = incoming.size,
                futureDated = futureDated,
                duplicates = duplicates,
                stored = kept.size,
                outsideRetention = outsideRetention,
                overCap = overCap,
                existingLost = if (mode == ImportMode.REPLACE) existing.size else 0,
                totalAfter = samples.size,
                existingFingerprint = if (mode == ImportMode.REPLACE) fingerprint(existing) else "",
                keptFingerprint = fingerprint(kept),
                resultRange = rangeOf(samples),
            ),
            samples = samples,
            added = woven.map { it.second },
        )
    }

    /** The first and last time among [rows], or null when there are none. */
    fun rangeOf(rows: List<Observation>): TimeRange? =
        if (rows.isEmpty()) null else TimeRange(rows.minOf { it.time }, rows.maxOf { it.time })

    /** SHA-256 over every column of every row, in order, so two different row lists never share a fingerprint. */
    internal fun fingerprint(rows: List<Observation>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteBuffer.allocate(64)
        buffer.putInt(rows.size)
        digest.update(buffer.array(), 0, buffer.position())
        fun ByteBuffer.tag(value: Int): ByteBuffer = put(value.toByte())
        for (row in rows) {
            buffer.clear()
            buffer.putLong(row.time)
            buffer.putInt(row.level)
            buffer.tag(if (row.plugged) 1 else 0)
            buffer.tag(if (row.charging) 1 else 0)
            // Each optional column is a presence tag followed by its value, so null and 0 never look alike.
            val counter = row.counter
            if (counter == null) buffer.tag(0) else buffer.tag(1).putInt(counter)
            val temperature = row.temperature
            if (temperature == null) buffer.tag(0) else buffer.tag(1).putInt(temperature.toRawBits())
            val screenOn = row.screenOn
            buffer.tag(if (screenOn == null) 0 else if (screenOn) 2 else 1)
            val plugType = row.plugType
            if (plugType == null) buffer.tag(0) else buffer.tag(1).putInt(plugType)
            val current = row.currentMicroamps
            if (current == null) buffer.tag(0) else buffer.tag(1).putInt(current)
            val voltage = row.voltageMv
            if (voltage == null) buffer.tag(0) else buffer.tag(1).putInt(voltage)
            digest.update(buffer.array(), 0, buffer.position())
        }
        return HistoryBackup.hex(digest.digest())
    }

    /** The [keep] newest rows of [rows] by time, in their original order; on equal times the later position stays. */
    internal fun newestOf(rows: List<Observation>, keep: Int): List<Observation> {
        if (rows.size <= keep) return rows
        val dropped = rows.indices
            .sortedWith(compareBy<Int>({ rows[it].time }, { it }))
            .take(rows.size - keep)
            .toHashSet()
        return rows.filterIndexed { index, _ -> index !in dropped }
    }

    /**
     * Merges [added] into [existing] by time without ever reordering [existing]. Both lists are walked in order and
     * the earlier head goes first (the stored sample on a tie), so existing rows keep their acquisition order, and
     * with it every clock-rollback boundary the session grouping relies on.
     */
    internal fun weave(existing: List<Observation>, added: List<Observation>): List<Pair<Observation, Boolean>> {
        val result = ArrayList<Pair<Observation, Boolean>>(existing.size + added.size)
        var i = 0
        var j = 0
        while (i < existing.size && j < added.size) {
            if (added[j].time < existing[i].time) {
                result.add(added[j++] to true)
            } else {
                result.add(existing[i++] to false)
            }
        }
        while (i < existing.size) result.add(existing[i++] to false)
        while (j < added.size) result.add(added[j++] to true)
        return result
    }
}

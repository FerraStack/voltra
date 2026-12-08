package dev.voltra

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.TimeZone

/** Why an import was stopped before it changed anything. */
enum class ImportRefusal {
    /** The history, the retention setting or the time moved since the summary was shown, so its numbers are stale. */
    PLAN_CHANGED,
}

class ImportException(val reason: ImportRefusal, message: String = reason.name) : Exception(message)

/**
 * What a merge import does (preview) or did (result). Every count is computed by [ImportPlanner], which preview and
 * database commit share, so the numbers the user agrees to are the numbers that are applied.
 */
data class ImportOutcome(
    /** Retention setting after the import. */
    val retentionDays: Int,
    /** Samples in the file. */
    val received: Int,
    /** Samples skipped because they are dated after the moment of the import (a wrong clock or an edited file). */
    val futureDated: Int,
    /** Samples that are already stored on this device. */
    val duplicates: Int,
    /** Samples from the file that are stored after the import. */
    val stored: Int,
    /**
     * Samples from the file dropped because the retention window does not reach them: dated before `import time minus
     * the retention days`, the same boundary the recorder prunes by. Counted before anything is written, so the preview
     * shows exactly what the import refuses.
     */
    val outsideRetention: Int,
    /** Samples from the file dropped because the history is full (oldest first). */
    val overCap: Int,
    /** Samples on this device after the import. */
    val totalAfter: Int,
    /** SHA-256 of the rows from the file that this import stores, in order: the exact rows the user agreed to. */
    val keptFingerprint: String = "",
    /**
     * First and last time of the whole history after the import: the "your history will then cover" range the summary
     * promises. The range includes the rows already stored, so a collector write can change it.
     */
    val resultRange: TimeRange? = null,
) {
    /**
     * True when this outcome is the one the user was shown: same retention, the same rows from the file stored, and
     * every count the dialog showed (skipped as future-dated, outside retention, over the cap, already present)
     * unchanged. Samples the collector adds do not matter, because a merge deletes nothing, except that the summary
     * promises the dates the history will cover afterwards: those must still read the same, to the day in [zone] (the
     * unit the summary shows), or the promise the user accepted is no longer the result.
     */
    fun agreesWith(shown: ImportOutcome, zone: TimeZone = TimeZone.getDefault()): Boolean =
        sameDays(resultRange, shown.resultRange, zone) &&
            retentionDays == shown.retentionDays &&
            received == shown.received &&
            futureDated == shown.futureDated &&
            duplicates == shown.duplicates &&
            stored == shown.stored &&
            outsideRetention == shown.outsideRetention &&
            overCap == shown.overCap &&
            keptFingerprint == shown.keptFingerprint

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
 * The planned result: [samples] is exactly what the table holds afterwards, in storage (acquisition) order.
 * [fileSources] says, position by position, where each of them comes from: null for a row already stored (untouched),
 * otherwise the number of the source the file gave the row (see [BackupContents.sources]; 0 for every row of a file that
 * names none).
 */
class ImportPlan(
    val outcome: ImportOutcome,
    val samples: List<Observation>,
    val fileSources: List<Int?>,
) {
    init {
        require(samples.size == fileSources.size)
    }

    /** Position by position: whether the row comes from the file (the rest are rows already stored). */
    val added: List<Boolean> get() = fileSources.map { it != null }

    /** The rows from the file this plan stores, in storage order. */
    val keptRows: List<Observation> get() = samples.filterIndexed { index, _ -> fileSources[index] != null }
}

/**
 * Pure planning of a merge import: no database access, no clock reads. Rules, in order:
 *
 *  1. Samples dated after [now] are skipped and counted as future-dated. A sample at or before `now` is valid, however
 *     close to `now` it is: the recorder compares each reading with the last row *this device recorded* (never with an
 *     imported row), so an imported row cannot make it drop a reading, and a backup exported a minute ago can be
 *     restored as it is. The first reading this device took stays the first local row.
 *  2. A merge keeps every stored sample exactly as it is, in its order, and weaves the new ones in by time ([weave]); a
 *     clock rollback that already splits two sessions stays split. It deletes nothing.
 *  3. Rows from the file that retention does not keep are refused here, and counted in [ImportOutcome.outsideRetention]
 *     for the preview: a row dated before `now - retention` is outside, exactly the rule the recorder prunes by on
 *     every save (a row dated at the boundary itself is inside). There is no exemption for old archives and nothing is
 *     held back for a row near the edge: it ages out like any other row when the recorder's saves reach it.
 *  4. If the history would exceed the sample cap, the oldest rows *of the file* (by time, earlier position first on a
 *     tie) are dropped. A merge never evicts a stored row, so no input order can push out newer local history.
 *     The cap is [CAPACITY], one below the table's size limit: the recorder evicts a row when its next save would
 *     exceed [HistoryStore.MAX_SAMPLES], and that save follows an import immediately, so the import leaves that one
 *     slot free instead of letting its own refresh evict a row. (Which row goes once the table is over the limit:
 *     [HistoryStore.MERGE_STRIDE].)
 */
object ImportPlanner {
    /** Rows an import may leave in the table: room is kept for the recorder's very next save. */
    const val CAPACITY = HistoryStore.MAX_SAMPLES - 1

    /** The retention setting after a merge: the larger of the device's and the backup's, so a merge never shortens it. */
    fun retentionAfter(currentRetentionDays: Int, backupRetentionDays: Int?): Int =
        maxOf(currentRetentionDays, backupRetentionDays ?: currentRetentionDays)

    /** A row of the file with the number of the source the file gave it. */
    internal class Candidate(val row: Observation, val source: Int)

    /** A row of the planned history: [source] is null for a row already stored. */
    internal class Woven(val row: Observation, val source: Int?)

    /**
     * Plans merging [incoming] into [existing]. [sources] says, row by row, which source of the file each row comes
     * from (see [BackupContents.sources]); null means the file does not say, and every row then has source 0.
     */
    fun plan(
        incoming: List<Observation>,
        existing: List<Observation>,
        currentRetentionDays: Int,
        backupRetentionDays: Int?,
        now: Long,
        sources: List<Int>? = null,
    ): ImportPlan {
        require(sources == null || sources.size == incoming.size) { "One source per sample is needed" }
        val retention = retentionAfter(currentRetentionDays, backupRetentionDays)
        // Compare and store rows the way the database returns them (see Observation.canonical).
        val eligible = incoming.mapIndexed { index, row -> Candidate(row.canonical(), sources?.get(index) ?: 0) }
            .filter { it.row.time <= now }
        val futureDated = incoming.size - eligible.size

        val fresh = HistoryBackup.newItems(eligible, existing) { it.row }
        val duplicates = eligible.size - fresh.size

        val oldest = now - retention * HistoryStore.DAY_MS
        val durable = fresh.filter { it.row.time >= oldest }
        val outsideRetention = fresh.size - durable.size

        val room = (CAPACITY - existing.size).coerceAtLeast(0)
        val kept = newestOf(durable, room) { it.row.time }
        val overCap = durable.size - kept.size

        val woven = weave(existing, kept)
        val samples = woven.map { it.row }
        return ImportPlan(
            outcome = ImportOutcome(
                retentionDays = retention,
                received = incoming.size,
                futureDated = futureDated,
                duplicates = duplicates,
                stored = kept.size,
                outsideRetention = outsideRetention,
                overCap = overCap,
                totalAfter = samples.size,
                keptFingerprint = fingerprint(kept.map { it.row }),
                resultRange = rangeOf(samples),
            ),
            samples = samples,
            fileSources = woven.map { it.source },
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
    internal fun newestOf(rows: List<Observation>, keep: Int): List<Observation> = newestOf(rows, keep) { it.time }

    /** Like [newestOf] for rows that carry their time elsewhere ([time] reads it). */
    internal fun <T> newestOf(rows: List<T>, keep: Int, time: (T) -> Long): List<T> {
        if (rows.size <= keep) return rows
        val dropped = rows.indices
            .sortedWith(compareBy<Int>({ time(rows[it]) }, { it }))
            .take(rows.size - keep)
            .toHashSet()
        return rows.filterIndexed { index, _ -> index !in dropped }
    }

    /**
     * Merges [added] into [existing] by time without ever reordering [existing]. Both lists are walked in order and
     * the earlier head goes first (the stored sample on a tie), so existing rows keep their acquisition order, and
     * with it every clock-rollback boundary the session grouping relies on.
     */
    internal fun weave(existing: List<Observation>, added: List<Candidate>): List<Woven> {
        val result = ArrayList<Woven>(existing.size + added.size)
        var i = 0
        var j = 0
        while (i < existing.size && j < added.size) {
            if (added[j].row.time < existing[i].time) {
                result.add(Woven(added[j].row, added[j].source))
                j++
            } else {
                result.add(Woven(existing[i++], null))
            }
        }
        while (i < existing.size) result.add(Woven(existing[i++], null))
        while (j < added.size) {
            result.add(Woven(added[j].row, added[j].source))
            j++
        }
        return result
    }
}

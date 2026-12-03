package dev.voltra

enum class ImportMode { MERGE, REPLACE }

/** Why an import was stopped before it changed anything. */
enum class ImportRefusal {
    /** Nothing from the file would be stored (everything is too recent, outside retention, or already here). */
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
    /** Samples skipped because they are newer than the import cutoff (clock skew or future dates). */
    val tooRecent: Int,
    /** Merge only: samples that are already stored on this device. */
    val duplicates: Int,
    /** Samples from the file that are stored after the import. */
    val stored: Int,
    /** Samples from the file dropped because they are older than the retention window. */
    val outsideRetention: Int,
    /** Samples from the file dropped because the history is full (oldest first). */
    val overCap: Int,
    /** Samples already on this device that the import removes (replace: all of them). */
    val existingLost: Int,
    /** Samples on this device after the import. */
    val totalAfter: Int,
    /**
     * Fingerprint of the stored rows a replace would delete (0 for a merge, which deletes nothing). It makes the
     * consent specific: a row recorded while the dialog was open changes it, so the old consent no longer applies.
     */
    val existingFingerprint: Int = 0,
) {
    /**
     * True when this outcome is the one the user was shown: same mode, same samples kept and dropped, same retention,
     * and, for a replace, exactly the same stored rows being deleted.
     */
    fun agreesWith(shown: ImportOutcome): Boolean =
        mode == shown.mode &&
            stored == shown.stored &&
            overCap == shown.overCap &&
            retentionDays == shown.retentionDays &&
            existingLost == shown.existingLost &&
            existingFingerprint == shown.existingFingerprint

    /** Samples from the file that are read but not kept for any reason other than being duplicates. */
    val notKept: Int get() = tooRecent + outsideRetention + overCap
}

/** The planned result: [samples] is exactly what the table holds afterwards, in storage (acquisition) order. */
class ImportPlan(val outcome: ImportOutcome, val samples: List<Observation>)

/**
 * Pure planning of an import: no database access, no clock reads. Rules, in order:
 *
 *  1. Samples newer than `now - [RECENT_MARGIN_MS]` are skipped. This keeps clock-skewed or future-dated input from
 *     sorting after, and therefore silently discarding, a reading the collector takes next (the recorder drops a
 *     reading that is up to that margin older than the newest stored one).
 *  2. Merge keeps every stored sample exactly as it is, in its order, and weaves the new ones in by time ([weave]); a
 *     clock rollback that already splits two sessions stays split. Replace stores the file's rows as written and is the
 *     only mode that deletes stored rows.
 *  3. Rows from the file older than the retention window are dropped. There is no exemption for old archives: a row
 *     the collector would prune on its next saves is not "restored".
 *  4. If the history would exceed the sample cap, the oldest rows *of the file* (by time, earlier position first on a
 *     tie) are dropped. A merge never evicts a stored row, so no input order can push out newer local history.
 */
object ImportPlanner {
    /** Same size as the recorder's late-reader window in [HistoryStore.record]. */
    const val RECENT_MARGIN_MS = 120_000L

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
        val cutoff = now - RECENT_MARGIN_MS
        // Compare and store rows the way the database returns them (see Observation.canonical).
        val eligible = incoming.map { it.canonical() }.filter { it.time <= cutoff }
        val tooRecent = incoming.size - eligible.size

        val base = if (mode == ImportMode.REPLACE) emptyList() else existing
        val fresh = if (mode == ImportMode.MERGE) HistoryBackup.newSamples(eligible, existing) else eligible
        val duplicates = if (mode == ImportMode.MERGE) eligible.size - fresh.size else 0

        val oldest = now - retention * HistoryStore.DAY_MS
        val durable = fresh.filter { it.time >= oldest }
        val outsideRetention = fresh.size - durable.size

        val room = (HistoryStore.MAX_SAMPLES - base.size).coerceAtLeast(0)
        val kept = newestOf(durable, room)
        val overCap = durable.size - kept.size

        val samples = weave(base, kept).map { it.first }
        return ImportPlan(
            outcome = ImportOutcome(
                mode = mode,
                retentionDays = retention,
                received = incoming.size,
                tooRecent = tooRecent,
                duplicates = duplicates,
                stored = kept.size,
                outsideRetention = outsideRetention,
                overCap = overCap,
                existingLost = if (mode == ImportMode.REPLACE) existing.size else 0,
                totalAfter = samples.size,
                existingFingerprint = if (mode == ImportMode.REPLACE) existing.hashCode() else 0,
            ),
            samples = samples,
        )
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

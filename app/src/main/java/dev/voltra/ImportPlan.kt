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
) {
    /** True when this outcome is the one the user was shown: same samples kept, same retention. */
    fun agreesWith(shown: ImportOutcome): Boolean =
        mode == shown.mode && stored == shown.stored && retentionDays == shown.retentionDays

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
 *  2. Merge keeps the stored samples exactly as they are, in their order, and weaves the new ones in by time
 *     ([weave]); a clock rollback that already splits two sessions stays split. Replace stores the file's rows as
 *     written.
 *  3. Rows older than the retention window are dropped (not when the newest row is more than a year old, the same
 *     clock-jump guard the recorder uses), then the sample cap drops the oldest rows.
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
        val eligible = incoming.filter { it.time <= cutoff }
        val tooRecent = incoming.size - eligible.size

        val base: List<Observation>
        val added: List<Observation>
        when (mode) {
            ImportMode.REPLACE -> {
                base = emptyList()
                added = eligible
            }
            ImportMode.MERGE -> {
                base = existing
                added = HistoryBackup.newSamples(eligible, existing)
            }
        }
        val duplicates = if (mode == ImportMode.MERGE) eligible.size - added.size else 0

        // Each entry remembers whether it came from the file, so the outcome can say what was kept.
        var entries: List<Pair<Observation, Boolean>> = weave(base, added)
        val newest = entries.maxOfOrNull { it.first.time }
        var outsideRetention = 0
        var existingLost = if (mode == ImportMode.REPLACE) existing.size else 0
        if (newest != null && now - newest <= HistoryStore.MAX_FORWARD_JUMP_MS) {
            val oldest = now - retention * HistoryStore.DAY_MS
            val kept = entries.filter { it.first.time >= oldest }
            outsideRetention = entries.count { it.first.time < oldest && it.second }
            if (mode == ImportMode.MERGE) existingLost += entries.count { it.first.time < oldest && !it.second }
            entries = kept
        }
        var overCap = 0
        if (entries.size > HistoryStore.MAX_SAMPLES) {
            val dropped = entries.subList(0, entries.size - HistoryStore.MAX_SAMPLES)
            overCap = dropped.count { it.second }
            if (mode == ImportMode.MERGE) existingLost += dropped.count { !it.second }
            entries = entries.subList(entries.size - HistoryStore.MAX_SAMPLES, entries.size)
        }
        val stored = entries.count { it.second }
        return ImportPlan(
            outcome = ImportOutcome(
                mode = mode,
                retentionDays = retention,
                received = incoming.size,
                tooRecent = tooRecent,
                duplicates = duplicates,
                stored = stored,
                outsideRetention = outsideRetention,
                overCap = overCap,
                existingLost = existingLost,
                totalAfter = entries.size,
            ),
            samples = entries.map { it.first },
        )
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

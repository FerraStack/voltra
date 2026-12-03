package dev.voltra

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure planning tests: fixed clock, fixed data, no database. The commit path is covered by [HistoryImportTest]. */
class ImportPlannerTest {
    private val now = 1_800_000_000_000L
    private val day = HistoryStore.DAY_MS
    private val minute = 60_000L

    private fun obs(time: Long, level: Int, plugged: Boolean = false) = Observation(
        time = time,
        level = level,
        plugged = plugged,
        charging = false,
        counter = null,
        temperature = null,
        screenOn = true,
        plugType = 0,
        currentMicroamps = null,
        voltageMv = 3900,
    )

    private fun plan(
        incoming: List<Observation>,
        existing: List<Observation> = emptyList(),
        mode: ImportMode = ImportMode.MERGE,
        current: Int = 30,
        backup: Int? = 30,
        at: Long = now,
    ) = ImportPlanner.plan(incoming, existing, mode, current, backup, at)

    @Test
    fun replaceThatWouldStoreNothingIsVisibleInThePlan() {
        // One valid-looking sample that is 40 days old, retention 30: the old code promised 1 and stored 0.
        val result = plan(listOf(obs(now - 40 * day, 50)), listOf(obs(now - minute * 10, 90)), ImportMode.REPLACE, backup = 30)
        assertEquals(0, result.outcome.stored)
        assertEquals(1, result.outcome.outsideRetention)
        assertEquals(1, result.outcome.existingLost)
        assertTrue(result.samples.isEmpty())
    }

    @Test
    fun postLimitCountsAreWhatThePreviewReports() {
        val incoming = listOf(obs(now - 50 * day, 1), obs(now - 5 * day, 2), obs(now - 10 * minute, 3), obs(now + minute, 4))
        val outcome = plan(incoming, mode = ImportMode.REPLACE, backup = 30).outcome
        assertEquals(4, outcome.received)
        assertEquals(1, outcome.futureDated)
        assertEquals(1, outcome.outsideRetention)
        assertEquals(2, outcome.stored)
        assertEquals(2, outcome.totalAfter)
        assertEquals(2, outcome.notKept)
    }

    @Test
    fun distinctSamplesInTheSameMillisecondAreBothKept() {
        val a = obs(now - day, 80)
        val b = obs(now - day, 79)
        assertEquals(listOf(a, b), plan(listOf(a, b)).samples)
        // An unrelated stored sample at that millisecond does not hide either of them.
        val stored = obs(now - day, 50, plugged = true)
        assertEquals(listOf(stored, a, b), plan(listOf(a, b), listOf(stored)).samples)
    }

    @Test
    fun importingTheSameFileAgainAddsNothingAndPreviewMatchesCommit() {
        val file = listOf(obs(now - 2 * day, 70), obs(now - 2 * day, 69), obs(now - day, 60))
        val first = plan(file, listOf(obs(now - 3 * day, 90)))
        assertEquals(3, first.outcome.stored)
        val again = plan(file, first.samples)
        assertEquals(0, again.outcome.stored)
        assertEquals(3, again.outcome.duplicates)
        assertEquals(first.samples, again.samples)
        // Preview (HistoryBackup.preview) and the commit-time plan come from the same planner.
        val contents = BackupContents(1, HistoryStore.SCHEMA_VERSION, null, null, 30, file)
        val preview = HistoryBackup.preview(contents, listOf(obs(now - 3 * day, 90)), 30, now)
        assertEquals(first.outcome, preview.merge)
    }

    @Test
    fun onlySamplesDatedAfterTheImportAreSkippedAsFutureDated() {
        // A reading from this very minute is valid (a backup exported a minute ago restores in full); only a row dated
        // after the moment of the import is refused, and it is counted as such.
        val rows = listOf(obs(now - 30_000L, 1), obs(now - 1, 2), obs(now, 3), obs(now + 1, 4), obs(now + 90_000L, 5), obs(now + 400 * day, 6))
        val outcome = plan(rows).outcome
        assertEquals(3, outcome.stored)
        assertEquals(3, outcome.futureDated)
        assertEquals(0, outcome.outsideRetention)
        assertEquals(listOf(1, 2, 3), plan(rows).samples.map { it.level })
    }

    @Test
    fun aBackupExportedInTheSameMinuteIsPlannedInBothModes() {
        val exportedAt = now - 20_000L
        val file = listOf(obs(now - 10 * minute, 80), obs(exportedAt, 79))
        for (mode in ImportMode.values()) {
            val outcome = plan(file, mode = mode).outcome
            assertEquals(mode.name, 2, outcome.stored)
            assertEquals(mode.name, 0, outcome.futureDated)
        }
    }

    @Test
    fun manyFutureRowsCannotEvictLiveHistory() {
        val live = (0 until 50).map { obs(now - (50 - it) * 10 * minute, it) }
        val future = (0 until HistoryStore.MAX_SAMPLES).map { obs(now + 1_000L + it, 7) }
        val result = plan(future, live)
        assertEquals(0, result.outcome.stored)
        assertEquals(HistoryStore.MAX_SAMPLES, result.outcome.futureDated)
        assertEquals(live, result.samples)
        assertEquals(0, result.outcome.existingLost)
    }

    @Test
    fun aFutureDatedRowNeverSortsAfterTheNewestValidOne() {
        val result = plan(listOf(obs(now + 90_000L, 1), obs(now - 3 * minute, 2)), listOf(obs(now - 20 * minute, 3)))
        assertEquals(listOf(3, 2), result.samples.map { it.level })
        assertTrue(result.samples.maxOf { it.time } <= now)
    }

    @Test
    fun mergeKeepsExistingOrderSoClockRollbackSessionsStaySplit() {
        // Stored: a reading, then the clock rolled back five minutes (two sessions).
        val t = now - 2 * day
        val stored = listOf(obs(t, 80), obs(t - 5 * minute, 79))
        assertEquals(2, Sessions.group(stored).size)
        // A distinct sample five minutes after the pre-rollback time must not fuse them.
        val merged = plan(listOf(obs(t + 5 * minute, 78)), stored).samples
        assertEquals(stored, merged.take(2))
        assertEquals(listOf(80, 79, 78), merged.map { it.level })
        val sessions = Sessions.group(merged)
        assertEquals(2, sessions.size)
        assertEquals(80, sessions[0].end.level)
        assertEquals(1, sessions[0].sampleCount)
    }

    @Test
    fun mergeWeavesEarlierSamplesBeforeAndLaterSamplesAfter() {
        val stored = listOf(obs(now - 3 * day, 50), obs(now - day, 60))
        val file = listOf(obs(now - 4 * day, 40), obs(now - 2 * day, 55), obs(now - 10 * minute, 70))
        assertEquals(listOf(40, 50, 55, 60, 70), plan(file, stored).samples.map { it.level })
    }

    @Test
    fun capDropsTheOldestRowsAndCountsThemSeparately() {
        val stored = listOf(obs(now - 1_000_000L, 11), obs(now - 900_000L, 12), obs(now - 800_000L, 13))
        val file = (0 until HistoryStore.MAX_SAMPLES).map { obs(now - 10 * minute - (HistoryStore.MAX_SAMPLES - 1 - it) * 1_000L, 50) }
        val outcome = plan(file, stored).outcome
        // One slot stays free for the recorder's next save, so the import fills at most CAPACITY rows.
        assertEquals(ImportPlanner.CAPACITY, outcome.totalAfter)
        assertEquals(4, outcome.overCap)
        assertEquals(0, outcome.existingLost)
        assertEquals(ImportPlanner.CAPACITY - 3, outcome.stored)
    }

    @Test
    fun retentionRules() {
        assertEquals(90, plan(listOf(obs(now - day, 1)), current = 30, backup = 90).outcome.retentionDays)
        assertEquals(30, plan(listOf(obs(now - day, 1)), current = 30, backup = 7).outcome.retentionDays)
        assertEquals(7, plan(listOf(obs(now - day, 1)), mode = ImportMode.REPLACE, current = 30, backup = 7).outcome.retentionDays)
        // An archive older than the window is not "restored": the recorder would prune it on its next saves.
        val old = listOf(obs(now - 400 * day, 1), obs(now - 399 * day, 2))
        val archive = plan(old, listOf(obs(now - 10 * minute, 3)), mode = ImportMode.REPLACE, backup = 7).outcome
        assertEquals(0, archive.stored)
        assertEquals(2, archive.outsideRetention)
    }

    @Test
    fun outcomeAgreementIgnoresCollectorWritesButNotAChangedPlan() {
        val utc = java.util.TimeZone.getTimeZone("UTC")
        val file = listOf(obs(now - 2 * day, 70))
        val shown = plan(file, listOf(obs(now - 3 * day, 90), obs(now - 30 * minute, 88))).outcome
        // A collector sample arrived after the dialog was shown: same samples kept, same retention, and the history
        // still covers the same days.
        val later = plan(file, listOf(obs(now - 3 * day, 90), obs(now - 30 * minute, 88), obs(now - 5 * minute, 85))).outcome
        assertTrue(later.agreesWith(shown, utc))
        // Retention changed meanwhile.
        assertTrue(!plan(file, current = 90, backup = 30).outcome.agreesWith(shown.copy(retentionDays = 30), utc))
        // Time moved so the sample is now outside the window.
        assertTrue(!plan(file, at = now + 40 * day).outcome.agreesWith(shown, utc))
        // Only the promised dates changed: the same rows are kept, but the history now ends on another day.
        val tomorrow = plan(file, listOf(obs(now - 3 * day, 90), obs(now - 30 * minute, 88), obs(now + day, 85)), at = now + day + minute).outcome
        assertTrue(tomorrow.copy(resultRange = shown.resultRange).agreesWith(shown, utc))
        assertTrue(!tomorrow.agreesWith(shown, utc))
    }

    private val cap = HistoryStore.MAX_SAMPLES

    /** [count] stored rows ending [endAgo] ms before now, [step] ms apart, oldest first. */
    private fun recent(count: Int, endAgo: Long, step: Long, level: Int) =
        (0 until count).map { obs(now - endAgo - (count - 1 - it) * step, level) }

    @Test
    fun mergeNeverEvictsAStoredRowAtTheCapAndCountsWhatItDropsFromTheFile() {
        val stored = recent(cap, 10 * minute, 30_000L, 11)
        val newer = obs(now - 3 * minute, 99)
        val result = plan(listOf(newer), stored)
        assertEquals(stored, result.samples)
        assertEquals(0, result.outcome.stored)
        assertEquals(1, result.outcome.overCap)
        assertEquals(0, result.outcome.existingLost)
        assertEquals(cap, result.outcome.totalAfter)
    }

    @Test
    fun anUnverifiedFileIsPlannedLikeAnyMergeAndNeverDeletesStoredRows() {
        // A legacy CSV (no retention in the file) cut exactly at a row boundary looks complete; it still cannot delete.
        val stored = recent(cap, 10 * minute, 30_000L, 11)
        val result = plan(listOf(obs(now - 3 * minute, 99)), stored, backup = null)
        assertEquals(stored, result.samples)
        assertEquals(0, result.outcome.existingLost)
    }

    @Test
    fun aClockRollbackInTheFileCannotPushOutNewerLocalRows() {
        // Local history is recent. The file's first row follows all of it; the remaining rows all predate it. The old
        // planner emitted every local row first and cut that whole prefix when the cap was reached.
        val local = recent(15_000, 10 * minute, 30_000L, 11)
        val first = obs(now - 5 * minute, 90)
        val older = (0 until cap - 1).map { obs(now - 20 * day + it * 1_000L, 22) }
        val result = plan(listOf(first) + older, local)
        assertEquals(ImportPlanner.CAPACITY, result.outcome.totalAfter)
        assertEquals(0, result.outcome.existingLost)
        assertEquals(4_999, result.outcome.stored)
        assertEquals(cap - 4_999, result.outcome.overCap)
        // Every local row survives, in its original relative order, and so does the newest row of the file.
        assertEquals(local, result.samples.filter { it.level == 11 })
        assertTrue(first in result.samples)
        // The rows kept from the file are its newest by time, in file order.
        val keptOlder = result.samples.filter { it.level == 22 }
        assertEquals(older.takeLast(4_998), keptOlder)
    }

    @Test
    fun capVictimsAreChosenByAgeWithStableTiesAndKeepFileOrder() {
        val rows = listOf(obs(1_000, 1), obs(500, 2), obs(500, 3), obs(2_000, 4), obs(500, 5))
        // Keep 3: drop the two oldest by time, the earlier of equal times first (levels 2 and 3), preserving order.
        assertEquals(listOf(1, 4, 5), ImportPlanner.newestOf(rows, 3).map { it.level })
        assertEquals(rows, ImportPlanner.newestOf(rows, 5))
        assertEquals(emptyList<Observation>(), ImportPlanner.newestOf(rows, 0))
    }

    @Test
    fun replaceConsentIsBoundToTheExactRowsBeingDeleted() {
        val file = listOf(obs(now - 2 * day, 70))
        val one = listOf(obs(now - 3 * day, 90))
        val shown = plan(file, one, ImportMode.REPLACE).outcome
        assertEquals(1, shown.existingLost)
        assertTrue(plan(file, one, ImportMode.REPLACE, at = now).outcome.agreesWith(shown))
        // A second row arrived while the dialog was open: the warning said one, the commit would delete two.
        val two = one + obs(now - 5 * minute, 85)
        assertTrue(!plan(file, two, ImportMode.REPLACE).outcome.agreesWith(shown))
        // Same number of rows but a different row (one replaced): also not what was shown.
        assertTrue(!plan(file, listOf(obs(now - 3 * day, 91)), ImportMode.REPLACE).outcome.agreesWith(shown))
    }

    @Test
    fun mergeConsentFailsWhenTheLastFreeSlotIsTaken() {
        val stored = recent(cap - 2, 10 * minute, 30_000L, 11)
        val file = listOf(obs(now - 3 * minute, 99))
        val shown = plan(file, stored).outcome
        assertEquals(1, shown.stored)
        assertEquals(0, shown.overCap)
        // The collector took the last slot an import may use: the preview promised an addition that no longer fits.
        val later = plan(file, stored + obs(now - 4 * minute, 12)).outcome
        assertTrue(!later.agreesWith(shown))
        assertEquals(0, later.existingLost)
    }

    @Test
    fun negativeZeroTemperatureIsTheSameRowAsZero() {
        val negative = obs(now - day, 50).copy(temperature = -0.0f)
        val zero = obs(now - day, 50).copy(temperature = 0.0f)
        val result = plan(listOf(negative), listOf(zero))
        assertEquals(0, result.outcome.stored)
        assertEquals(1, result.outcome.duplicates)
    }

    @Test
    fun anImportLeavesOneSlotForTheRecordersNextSave() {
        // Merge: one stored row plus a full-size file. Replace: the same file alone. Neither may fill the table.
        val local = listOf(obs(now - 20 * day, 11))
        val file = (0 until cap - 1).map { obs(now - 19 * day + it * minute, 22) }
        val merge = plan(file, local)
        assertEquals(ImportPlanner.CAPACITY, merge.outcome.totalAfter)
        assertEquals(local, merge.samples.filter { it.level == 11 })
        val replace = plan(file + obs(now - 10 * minute, 23), local, ImportMode.REPLACE)
        assertEquals(ImportPlanner.CAPACITY, replace.outcome.totalAfter)
        assertEquals(1, replace.outcome.overCap)
    }

    @Test
    fun replaceConsentIsNotFooledByAHashCollisionBetweenTwoHistories() {
        // Timestamps whose Long.hashCode is the same: the former 32-bit List.hashCode fingerprint could not tell the
        // two one-row histories apart, so a row recorded and another pruned in the meantime kept the consent valid.
        val first = 1_791_410_065_410L
        val second = 1_800_000_000_000L
        assertEquals(first.hashCode(), second.hashCode())
        assertEquals(listOf(obs(first, 50)).hashCode(), listOf(obs(second, 50)).hashCode())
        val file = listOf(obs(now - 2 * day, 70))
        val shown = plan(file, listOf(obs(first, 50)), ImportMode.REPLACE).outcome
        val later = plan(file, listOf(obs(second, 50)), ImportMode.REPLACE).outcome
        assertEquals(shown.existingLost, later.existingLost)
        assertTrue(!later.agreesWith(shown))
    }

    @Test
    fun consentFailsWhenTheKeptOrSkippedRowsSwapWhileTheCountsStayTheSame() {
        // 7-day window, judged ImportPlanner.RESTORE_GRACE_MS past the import. Preview: row A (7 days minus 90 minutes
        // old) is kept and row B (ten minutes ahead) is future-dated. Forty minutes later A has left the window and B
        // is valid: one kept, one skipped in both, yet different rows.
        val a = obs(now - 7 * day + 90 * minute, 1)
        val b = obs(now + 10 * minute, 2)
        for (mode in ImportMode.values()) {
            val shown = plan(listOf(a, b), mode = mode, current = 7, backup = 7).outcome
            val later = plan(listOf(a, b), mode = mode, current = 7, backup = 7, at = now + 40 * minute).outcome
            assertEquals(mode.name, shown.stored, later.stored)
            assertEquals(mode.name, shown.overCap, later.overCap)
            assertEquals(1, shown.futureDated)
            assertEquals(1, later.outsideRetention)
            assertTrue(mode.name, !later.agreesWith(shown))
            assertTrue(mode.name, shown.keptFingerprint != later.keptFingerprint)
        }
    }

    @Test
    fun theKeptRowsFingerprintSeesEveryColumnAndTheOrder() {
        val row = obs(now - day, 50)
        val base = ImportPlanner.fingerprint(listOf(row))
        val variants = listOf(
            row.copy(time = row.time + 1), row.copy(level = 51), row.copy(plugged = true), row.copy(charging = true),
            row.copy(counter = 0), row.copy(temperature = 0f), row.copy(screenOn = false), row.copy(screenOn = null),
            row.copy(plugType = 1), row.copy(currentMicroamps = 0), row.copy(voltageMv = 3901), row.copy(voltageMv = null),
        )
        variants.forEach { assertTrue("$it", ImportPlanner.fingerprint(listOf(it)) != base) }
        val other = obs(now - 2 * day, 60)
        assertTrue(ImportPlanner.fingerprint(listOf(row, other)) != ImportPlanner.fingerprint(listOf(other, row)))
        assertEquals(base, ImportPlanner.fingerprint(listOf(row.copy())))
        assertEquals(64, base.length)
    }
}

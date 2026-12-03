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
        current: Int = 30,
        backup: Int? = 30,
        at: Long = now,
        sources: List<Int>? = null,
    ) = ImportPlanner.plan(incoming, existing, current, backup, at, sources)

    @Test
    fun anImportThatWouldStoreNothingIsVisibleInThePlanAndDeletesNothing() {
        // One valid-looking sample that is 40 days old, retention 30: nothing is stored and the stored row stays.
        val stored = listOf(obs(now - minute * 10, 90))
        val result = plan(listOf(obs(now - 40 * day, 50)), stored, backup = 30)
        assertEquals(0, result.outcome.stored)
        assertEquals(1, result.outcome.outsideRetention)
        assertEquals(stored, result.samples)
    }

    @Test
    fun postLimitCountsAreWhatThePreviewReports() {
        val incoming = listOf(obs(now - 50 * day, 1), obs(now - 5 * day, 2), obs(now - 10 * minute, 3), obs(now + minute, 4))
        val outcome = plan(incoming, backup = 30).outcome
        assertEquals(4, outcome.received)
        assertEquals(1, outcome.futureDated)
        assertEquals(1, outcome.outsideRetention)
        assertEquals(2, outcome.stored)
        assertEquals(2, outcome.totalAfter)
        assertEquals(2, outcome.notKept)
    }

    @Test
    fun retentionIsJudgedAtExactlyTheBoundaryTheRecorderPrunesBy() {
        // Thirty-day window at the moment of the import: a row dated before now - 30 days is outside, one dated at it or
        // later is inside. Nothing is held back for rows near the edge: 30 minutes inside is simply inside.
        val thirtyMinutesInside = obs(now - 30 * day + 30 * minute, 1)
        val onTheBoundary = obs(now - 30 * day, 2)
        val oneMillisecondOutside = obs(now - 30 * day - 1, 3)
        val aMinuteOutside = obs(now - 30 * day - minute, 4)
        val result = plan(listOf(aMinuteOutside, oneMillisecondOutside, onTheBoundary, thirtyMinutesInside))
        assertEquals(2, result.outcome.stored)
        assertEquals(2, result.outcome.outsideRetention)
        assertEquals(listOf(2, 1), result.samples.map { it.level })

        // The same on a seven-day window, judged by the setting the merge ends with (the larger of the two).
        val week = plan(
            listOf(obs(now - 7 * day + 30 * minute, 1), obs(now - 7 * day - 1, 2)),
            current = 7,
            backup = 7,
        ).outcome
        assertEquals(1, week.stored)
        assertEquals(1, week.outsideRetention)
        // A backup with a longer window widens what the merge keeps (it never shortens retention).
        assertEquals(2, plan(listOf(obs(now - 20 * day, 1), obs(now - 20 * day - 1, 2)), current = 7, backup = 30).outcome.stored)
    }

    @Test
    fun theRowTheRecorderWouldPruneIsTheRowThePlanRefuses() {
        // The recorder deletes `time < saveTime - retention`; the plan's boundary is the same expression at import time.
        val retention = 7
        for (offset in listOf(-1L, 0L, 1L, 30 * minute, 61 * minute)) {
            val row = obs(now - retention * day + offset, 1)
            val outcome = plan(listOf(row), current = retention, backup = retention).outcome
            val prunedAtImportTime = row.time < now - retention * day
            assertEquals("offset=$offset", if (prunedAtImportTime) 0 else 1, outcome.stored)
            assertEquals("offset=$offset", if (prunedAtImportTime) 1 else 0, outcome.outsideRetention)
        }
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
    fun aBackupExportedInTheSameMinuteIsPlannedInFull() {
        val exportedAt = now - 20_000L
        val file = listOf(obs(now - 10 * minute, 80), obs(exportedAt, 79))
        val outcome = plan(file).outcome
        assertEquals(2, outcome.stored)
        assertEquals(0, outcome.futureDated)
    }

    @Test
    fun manyFutureRowsCannotEvictLiveHistory() {
        val live = (0 until 50).map { obs(now - (50 - it) * 10 * minute, it) }
        val future = (0 until HistoryStore.MAX_SAMPLES).map { obs(now + 1_000L + it, 7) }
        val result = plan(future, live)
        assertEquals(0, result.outcome.stored)
        assertEquals(HistoryStore.MAX_SAMPLES, result.outcome.futureDated)
        assertEquals(live, result.samples)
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
        assertEquals(ImportPlanner.CAPACITY - 3, outcome.stored)
    }

    @Test
    fun retentionRules() {
        assertEquals(90, plan(listOf(obs(now - day, 1)), current = 30, backup = 90).outcome.retentionDays)
        assertEquals(30, plan(listOf(obs(now - day, 1)), current = 30, backup = 7).outcome.retentionDays)
        assertEquals(30, plan(listOf(obs(now - day, 1)), current = 30, backup = null).outcome.retentionDays)
        // An archive older than the window is not "restored": the recorder would prune it on its next saves.
        val old = listOf(obs(now - 400 * day, 1), obs(now - 399 * day, 2))
        val archive = plan(old, listOf(obs(now - 10 * minute, 3)), backup = 7).outcome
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
        assertEquals(cap, result.outcome.totalAfter)
    }

    @Test
    fun anUnverifiedFileIsPlannedLikeAnyOtherAndNeverDeletesStoredRows() {
        // A legacy CSV (no retention in the file) cut exactly at a row boundary looks complete; it still cannot delete.
        val stored = recent(cap, 10 * minute, 30_000L, 11)
        val result = plan(listOf(obs(now - 3 * minute, 99)), stored, backup = null)
        assertEquals(stored, result.samples)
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
    fun mergeConsentFailsWhenTheLastFreeSlotIsTaken() {
        val stored = recent(cap - 2, 10 * minute, 30_000L, 11)
        val file = listOf(obs(now - 3 * minute, 99))
        val shown = plan(file, stored).outcome
        assertEquals(1, shown.stored)
        assertEquals(0, shown.overCap)
        // The collector took the last slot an import may use: the preview promised an addition that no longer fits.
        val later = plan(file, stored + obs(now - 4 * minute, 12)).outcome
        assertTrue(!later.agreesWith(shown))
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
        // One stored row plus a full-size file: the import may not fill the table.
        val local = listOf(obs(now - 20 * day, 11))
        val file = (0 until cap - 1).map { obs(now - 19 * day + it * minute, 22) }
        val merge = plan(file, local)
        assertEquals(ImportPlanner.CAPACITY, merge.outcome.totalAfter)
        assertEquals(local, merge.samples.filter { it.level == 11 })
    }

    @Test
    fun consentFailsWhenTheKeptOrSkippedRowsSwapWhileTheCountsStayTheSame() {
        // 7-day window, judged at the moment of the import. Preview: row A (20 minutes inside the window) is kept and
        // row B (ten minutes ahead) is future-dated. Forty minutes later A has left the window and B is valid: one
        // kept, one skipped in both, yet different rows.
        val a = obs(now - 7 * day + 20 * minute, 1)
        val b = obs(now + 10 * minute, 2)
        val shown = plan(listOf(a, b), current = 7, backup = 7).outcome
        val later = plan(listOf(a, b), current = 7, backup = 7, at = now + 40 * minute).outcome
        assertEquals(shown.stored, later.stored)
        assertEquals(shown.overCap, later.overCap)
        assertEquals(1, shown.futureDated)
        assertEquals(1, later.outsideRetention)
        assertTrue(!later.agreesWith(shown))
        assertTrue(shown.keptFingerprint != later.keptFingerprint)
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

    // --- sources: the rows of different phones stay different sources through every limit ---------------------------

    @Test
    fun aFileWithoutSourcesGivesEveryAddedRowSourceZeroAndLeavesStoredRowsAlone() {
        val stored = listOf(obs(now - 3 * day, 50))
        val result = plan(listOf(obs(now - 4 * day, 40), obs(now - 2 * day, 55)), stored)
        assertEquals(listOf(0, null, 0), result.fileSources)
        assertEquals(listOf(true, false, true), result.added)
        assertEquals(listOf(40, 55), result.keptRows.map { it.level })
    }

    @Test
    fun theSourceOfEveryKeptRowFollowsItThroughDuplicatesFutureRowsRetentionAndTheCap() {
        val stored = listOf(obs(now - 3 * day, 50))
        val file = listOf(
            obs(now - 50 * day, 1), // source 0, outside the window
            obs(now - 3 * day, 50), // source 1, already stored
            obs(now + day, 2), // source 1, future-dated
            obs(now - 2 * day, 60), // source 2, kept
            obs(now - day, 70), // source 0, kept
        )
        val result = plan(file, stored, sources = listOf(0, 1, 1, 2, 0))
        assertEquals(listOf(50, 60, 70), result.samples.map { it.level })
        assertEquals(listOf(null, 2, 0), result.fileSources)
        assertEquals(1, result.outcome.duplicates)
        assertEquals(1, result.outcome.futureDated)
        assertEquals(1, result.outcome.outsideRetention)
    }

    @Test
    fun theCapDropsTheOldestRowsOfTheFileWhateverSourceTheyAreFrom() {
        val stored = recent(cap - 3, 10 * minute, 30_000L, 11)
        val file = listOf(obs(now - 3 * day, 1), obs(now - 2 * day, 2), obs(now - day, 3), obs(now - 5 * minute, 4))
        val result = plan(file, stored, sources = listOf(0, 1, 0, 1))
        // CAPACITY leaves room for two of them: the two newest, and each keeps its source.
        assertEquals(2, result.outcome.stored)
        assertEquals(2, result.outcome.overCap)
        assertEquals(listOf(0, 1), result.fileSources.filterNotNull())
        assertEquals(listOf(3, 4), result.keptRows.map { it.level })
    }

    @Test
    fun oneSourcePerSampleIsRequired() {
        var refused = false
        try {
            plan(listOf(obs(now - day, 1)), sources = listOf(0, 0))
        } catch (e: IllegalArgumentException) {
            refused = true
        }
        assertTrue(refused)
    }
}

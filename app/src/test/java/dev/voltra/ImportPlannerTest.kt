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
        val incoming = listOf(obs(now - 50 * day, 1), obs(now - 5 * day, 2), obs(now - 10 * minute, 3), obs(now - minute, 4))
        val outcome = plan(incoming, mode = ImportMode.REPLACE, backup = 30).outcome
        assertEquals(4, outcome.received)
        assertEquals(1, outcome.tooRecent)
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
    fun samplesTooCloseToNowOrInTheFutureAreSkipped() {
        val edge = now - ImportPlanner.RECENT_MARGIN_MS
        val outcome = plan(listOf(obs(edge, 1), obs(edge + 1, 2), obs(now + 90_000L, 3), obs(now + 400 * day, 4))).outcome
        assertEquals(1, outcome.stored)
        assertEquals(3, outcome.tooRecent)
    }

    @Test
    fun manyFutureRowsCannotEvictLiveHistory() {
        val live = (0 until 50).map { obs(now - (50 - it) * 10 * minute, it) }
        val future = (0 until HistoryStore.MAX_SAMPLES).map { obs(now + 1_000L + it, 7) }
        val result = plan(future, live)
        assertEquals(0, result.outcome.stored)
        assertEquals(HistoryStore.MAX_SAMPLES, result.outcome.tooRecent)
        assertEquals(live, result.samples)
        assertEquals(0, result.outcome.existingLost)
    }

    @Test
    fun nextLiveSampleStillFollowsTheNewestStoredOne() {
        // After any import the newest stored sample is at least two minutes behind "now", the window in which
        // HistoryStore.record treats a reading as a late reader and drops it.
        val result = plan(listOf(obs(now + 90_000L, 1), obs(now - 3 * minute, 2)), listOf(obs(now - 20 * minute, 3)))
        val newest = result.samples.maxOf { it.time }
        assertTrue(now - newest >= ImportPlanner.RECENT_MARGIN_MS)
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
        assertEquals(HistoryStore.MAX_SAMPLES, outcome.totalAfter)
        assertEquals(3, outcome.overCap)
        assertEquals(0, outcome.existingLost)
        assertEquals(HistoryStore.MAX_SAMPLES - 3, outcome.stored)
    }

    @Test
    fun retentionRules() {
        assertEquals(90, plan(listOf(obs(now - day, 1)), current = 30, backup = 90).outcome.retentionDays)
        assertEquals(30, plan(listOf(obs(now - day, 1)), current = 30, backup = 7).outcome.retentionDays)
        assertEquals(7, plan(listOf(obs(now - day, 1)), mode = ImportMode.REPLACE, current = 30, backup = 7).outcome.retentionDays)
        // A year-old history is kept as is (clock-jump guard), exactly like HistoryStore.record.
        val old = listOf(obs(now - 400 * day, 1), obs(now - 399 * day, 2))
        assertEquals(2, plan(old, mode = ImportMode.REPLACE, backup = 7).outcome.stored)
    }

    @Test
    fun outcomeAgreementIgnoresCollectorWritesButNotAChangedPlan() {
        val file = listOf(obs(now - 2 * day, 70))
        val shown = plan(file, listOf(obs(now - 3 * day, 90))).outcome
        // A collector sample arrived after the dialog was shown: same samples kept, same retention.
        val later = plan(file, listOf(obs(now - 3 * day, 90), obs(now - 5 * minute, 85))).outcome
        assertTrue(later.agreesWith(shown))
        // Retention changed meanwhile.
        assertTrue(!plan(file, current = 90, backup = 30).outcome.agreesWith(shown.copy(retentionDays = 30)))
        // Time moved so the sample is now outside the window.
        assertTrue(!plan(file, at = now + 40 * day).outcome.agreesWith(shown))
    }
}

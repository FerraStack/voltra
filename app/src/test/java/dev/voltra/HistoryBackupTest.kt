package dev.voltra

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.io.Reader
import java.io.StringReader
import java.io.StringWriter
import java.util.TimeZone

class HistoryBackupTest {
    private val base = 1_700_000_000_000L

    private fun sample(
        offsetMin: Int,
        level: Int = 80,
        counter: Int? = 3_400_000,
        temperature: Float? = 31.5f,
        screenOn: Boolean? = true,
        plugType: Int? = 2,
        current: Int? = -450_000,
        voltage: Int? = 4210,
    ) = Observation(
        time = base + offsetMin * 60_000L,
        level = level,
        plugged = plugType != null && plugType > 0,
        charging = false,
        counter = counter,
        temperature = temperature,
        screenOn = screenOn,
        plugType = plugType,
        currentMicroamps = current,
        voltageMv = voltage,
    )

    private val samples = listOf(
        sample(0, level = 80),
        sample(5, level = 79, counter = null, temperature = null, screenOn = null, plugType = null, current = null, voltage = null),
        sample(10, level = 78, temperature = 30.1f),
    )

    private fun contents(rows: List<Observation> = samples, retention: Int = 90) = BackupContents(
        formatVersion = HistoryBackup.FORMAT_VERSION,
        schemaVersion = HistoryStore.SCHEMA_VERSION,
        appVersion = "1.0.0",
        createdMs = base,
        retentionDays = retention,
        samples = rows,
    )

    private fun encode(c: BackupContents = contents()): String = StringWriter().also { HistoryBackup.write(it, c) }.toString()

    private fun failure(text: String): BackupException {
        try {
            HistoryBackup.read(StringReader(text))
        } catch (e: BackupException) {
            return e
        }
        fail("Expected the backup to be refused")
        throw AssertionError()
    }

    private fun assertRefused(expected: BackupError, text: String): BackupException {
        val e = failure(text)
        assertEquals(e.message, expected, e.error)
        return e
    }

    private fun sha(lines: List<String>): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        lines.forEach { digest.update((it + "\n").toByteArray(Charsets.UTF_8)) }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    /** Re-creates a file with a valid trailer for hand-edited [lines], so only the intended defect is under test. */
    private fun sealed(lines: List<String>): String = lines.joinToString("\n", postfix = "\n") + "#end sha256=${sha(lines)}\n"

    private val header = listOf(
        "#voltra-backup",
        "#format_version=1",
        "#schema_version=6",
        "#retention_days=30",
        "#sample_count=1",
        CsvExport.HEADER,
    )

    // --- format and round trip -------------------------------------------------------------------------------

    @Test
    fun writesDocumentedLayout() {
        val lines = encode().trimEnd('\n').split('\n')
        assertEquals("#voltra-backup", lines[0])
        assertEquals("#format_version=1", lines[1])
        assertEquals("#schema_version=6", lines[2])
        assertEquals("#app_version=1.0.0", lines[3])
        assertEquals("#created_ms=$base", lines[4])
        assertEquals("#retention_days=90", lines[5])
        assertEquals("#sample_count=3", lines[6])
        assertEquals(CsvExport.HEADER, lines[7])
        assertEquals("1700000000000,80,true,false,3400000,31.5,true,2,-450000,4210", lines[8])
        assertEquals("1700000300000,79,false,false,,,,,,", lines[9])
        assertEquals("#end sha256=${sha(lines.subList(0, 11))}", lines[11])
        assertEquals(12, lines.size)
    }

    @Test
    fun roundTripPreservesEverySampleAndSetting() {
        val read = HistoryBackup.read(StringReader(encode()))
        assertEquals(samples, read.samples)
        assertEquals(90, read.retentionDays)
        assertEquals(1, read.formatVersion)
        assertEquals(6, read.schemaVersion)
        assertEquals("1.0.0", read.appVersion)
        assertEquals(base, read.createdMs)
    }

    @Test
    fun roundTripOfLargeHistoryAtTheCap() {
        val rows = (0 until HistoryStore.MAX_SAMPLES).map { sample(it, level = it % 101) }
        val read = HistoryBackup.read(StringReader(encode(contents(rows, retention = 7))))
        assertEquals(rows, read.samples)
        assertEquals(7, read.retentionDays)
    }

    // --- sources: which phone each reading comes from ----------------------------------------------------------

    @Test
    fun sourcesAreWrittenAfterTheSampleCountRenumberedAndReadBackLabelForLabel() {
        val text = encode(contents().copy(sources = listOf(7, 7, 3)))
        val lines = text.trimEnd('\n').split('\n')
        assertEquals("#sample_count=3", lines[6])
        assertEquals("labels are renumbered by first appearance", "#source_runs=0:2,1:1", lines[7])
        assertEquals(CsvExport.HEADER, lines[8])
        val read = HistoryBackup.read(StringReader(text))
        assertEquals(samples, read.samples)
        assertEquals(listOf(0, 0, 1), read.sources)
        // The line is part of the checksummed text: changing it is caught.
        assertRefused(BackupError.CHECKSUM_MISMATCH, text.replace("#source_runs=0:2,1:1", "#source_runs=0:1,1:2"))
    }

    @Test
    fun aSourceThatReturnsKeepsItsLabel() {
        val read = HistoryBackup.read(StringReader(encode(contents().copy(sources = listOf(5, 9, 5)))))
        assertEquals(listOf(0, 1, 0), read.sources)
        assertEquals(samples, read.samples)
    }

    @Test
    fun aBackupWithoutSourceLinesReadsWithNoSources() {
        // What every writer before the source lines existed produced, and what a legacy CSV is.
        assertNull(HistoryBackup.read(StringReader(encode())).sources)
        assertNull(HistoryBackup.read(StringReader(CsvExport.HEADER + "\n" + CsvExport.formatRow(samples[0]) + "\n")).sources)
    }

    @Test
    fun aHistoryThatSwitchesSourceOnEveryRowRoundTripsAtTheCapWithoutHittingTheHeaderLineLimit() {
        val rows = (0 until HistoryStore.MAX_SAMPLES).map { sample(it, level = it % 101) }
        val sources = rows.indices.map { it % 2 }
        val text = encode(contents(rows, retention = 7).copy(sources = sources))
        val runLines = text.lineSequence().filter { it.startsWith("#source_runs=") }.toList()
        assertTrue("the runs need many lines, far more than the 32 header lines allowed", runLines.size > HistoryBackup.MAX_HEADER_LINES)
        assertTrue("every line fits the reader's line limit", runLines.all { it.length <= HistoryBackup.MAX_LINE_CHARS })
        val read = HistoryBackup.read(StringReader(text))
        assertEquals(rows, read.samples)
        assertEquals(sources, read.sources)
    }

    @Test
    fun sourceLinesCanBeSplitAnywhereBetweenRuns() {
        val lines = header.toMutableList().also { it[4] = "#sample_count=3" }
        lines.add(5, "#source_runs=0:1")
        lines.add(6, "#source_runs=1:1,0:1")
        val text = sealed(lines + listOf("1700000000000,80,true,false,,,,,,", "1700000300000,79,true,false,,,,,,", "1700000600000,78,true,false,,,,,,"))
        assertEquals(listOf(0, 1, 0), HistoryBackup.read(StringReader(text)).sources)
    }

    @Test
    fun malformedSourceLinesAreRefusedAsInvalidHeaders() {
        val row = "1700000000000,80,true,false,,,,,,"
        fun with(vararg sourceLines: String) = sealed(header.toMutableList().also { it.addAll(5, sourceLines.toList()) } + row)
        // One sample is declared; none of these describe exactly one sample with labels in order of first use.
        for (bad in listOf(
            "#source_runs=0:2", // covers two samples
            "#source_runs=0:0", // an empty run
            "#source_runs=1:1", // the first label is 0
            "#source_runs=-1:1",
            "#source_runs=a:1",
            "#source_runs=0:x",
            "#source_runs=0",
            "#source_runs=0:1:1",
            "#source_runs=",
            "#source_runs=0:1,",
        )) {
            assertRefused(BackupError.INVALID_HEADER, with(bad))
        }
        assertRefused(BackupError.INVALID_HEADER, with("#source_runs=0:1", "#source_runs=0:1")) // two lines cover two samples
        assertRefused(BackupError.INVALID_HEADER, with("#source_runs=0:1,2:1")) // label 2 skips label 1
        assertRefused(BackupError.INVALID_HEADER, with("#source_runs=0:1", "#source_runs=5:1")) // label 5 skips labels 1 to 4
        // A well-formed line for the one declared sample is accepted.
        assertEquals(listOf(0), HistoryBackup.read(StringReader(with("#source_runs=0:1"))).sources)
    }

    @Test
    fun sourceLinesAreBoundedByTheSampleLimitNotByTheHeaderLineLimit() {
        val row = "1700000000000,80,true,false,,,,,,"
        val tooMany = header.toMutableList().also { it.add(5, "#source_runs=0:${HistoryStore.MAX_SAMPLES + 1}") }
        assertRefused(BackupError.TOO_LARGE, sealed(tooMany + row))
        // More runs than the history can hold rows: refused while reading the header, before any row is looked at.
        val manyRuns = header.toMutableList()
        repeat(HistoryStore.MAX_SAMPLES / 50 + 1) { line ->
            manyRuns.add(5 + line, "#source_runs=" + (0 until 50).joinToString(",") { "${if (line == 0) it else 0}:1" })
        }
        assertRefused(BackupError.TOO_LARGE, sealed(manyRuns + row))
    }

    @Test
    fun writingMoreOrFewerSourcesThanSamplesIsRefusedBeforeAnythingIsWritten() {
        for (wrong in listOf(listOf(0, 0), listOf(0, 0, 0, 0))) {
            val out = StringWriter()
            try {
                HistoryBackup.write(out, contents().copy(sources = wrong))
                fail("Expected the export to be refused")
            } catch (e: IllegalArgumentException) {
                assertEquals("", out.toString())
            }
        }
    }

    @Test
    fun acceptsWindowsLineEndingsAndLeadingByteOrderMark() {
        val crlf = "﻿" + encode().replace("\n", "\r\n")
        assertEquals(samples, HistoryBackup.read(StringReader(crlf)).samples)
    }

    @Test
    fun ignoresUnknownHeaderKeys() {
        val lines = encode().trimEnd('\n').split('\n').dropLast(1).toMutableList()
        lines.add(4, "#note=hello")
        assertEquals(samples, HistoryBackup.read(StringReader(sealed(lines))).samples)
    }

    @Test
    fun appVersionIsSanitizedSoItCannotInjectLines() {
        val text = encode(contents().copy(appVersion = "1.0\n#retention_days=7"))
        val read = HistoryBackup.read(StringReader(text))
        assertEquals(90, read.retentionDays)
    }

    @Test
    fun fileNameIsDatedAndUsesBackupExtension() {
        val previous = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            assertEquals("voltra-backup-2026-11-21.voltra", HistoryBackup.fileName(1_795_219_200_000L))
        } finally {
            TimeZone.setDefault(previous)
        }
    }

    // --- legacy CSV (older format) ---------------------------------------------------------------------------

    @Test
    fun legacySampleCsvFromVersion100IsReadAsFormatZero() {
        val csv = StringWriter().also { CsvExport.write(it, samples) }.toString()
        val read = HistoryBackup.read(StringReader(csv))
        assertEquals(samples, read.samples)
        assertEquals(0, read.formatVersion)
        assertNull(read.retentionDays)
    }

    @Test
    fun legacyCsvToleratesTrailingBlankLinesButRejectsBadRows() {
        val csv = CsvExport.HEADER + "\n1700000000000,80,true,false,,,,,,\n\n"
        assertEquals(1, HistoryBackup.read(StringReader(csv)).samples.size)
        val bad = assertRefused(BackupError.INVALID_ROW, CsvExport.HEADER + "\n1700000000000,80,true\n")
        assertEquals(2, bad.line)
    }

    @Test
    fun legacyCsvWithoutAFinalLineEndingWasCutShort() {
        val row = "1700000000000,80,true,false,3400000,31.5,true,2,-450000,3900"
        // The 1.0.0 writer ends every row with a line feed, so these are prefixes of a real export.
        assertRefused(BackupError.TRUNCATED, CsvExport.HEADER + "\n" + row)
        assertRefused(BackupError.TRUNCATED, CsvExport.HEADER + "\n" + row + "\n" + row.dropLast(1))
        assertRefused(BackupError.TRUNCATED, CsvExport.HEADER + "\n" + row + "\n" + row.dropLast(4) + "\r")
        // A cut that happens to land on a row boundary looks complete; that is why a legacy file is merge-only.
        assertEquals(1, HistoryBackup.read(StringReader(CsvExport.HEADER + "\n" + row + "\n")).samples.size)
    }

    @Test
    fun closeFailureAfterAFullReadIsReportedAsUnreadable() {
        val text = encode()
        val failingClose = object : StringReader(text) {
            override fun close() = throw IOException("provider went away")
        }
        try {
            HistoryBackup.readAndClose(failingClose)
            fail("Expected refusal")
        } catch (e: BackupException) {
            assertEquals(BackupError.UNREADABLE, e.error)
        }
        assertEquals(samples, HistoryBackup.readAndClose(StringReader(text)).samples)
    }

    // --- validation failures ---------------------------------------------------------------------------------

    @Test
    fun garbageIsNotABackup() {
        assertRefused(BackupError.NOT_A_BACKUP, "")
        assertRefused(BackupError.NOT_A_BACKUP, "hello world\n")
        assertRefused(BackupError.NOT_A_BACKUP, "\u0000\u0001\u0002binaryÿ\n")
        assertRefused(BackupError.NOT_A_BACKUP, "{\"json\": true}\n")
    }

    @Test
    fun overlongLineAndEndlessInputAreRejectedWithoutReadingItAll() {
        assertRefused(BackupError.TOO_LARGE, "x".repeat(HistoryBackup.MAX_LINE_CHARS + 1))
        val endless = object : Reader() {
            override fun read(cbuf: CharArray, off: Int, len: Int): Int {
                for (i in 0 until len) cbuf[off + i] = if (i % 100 == 99) '\n' else 'a'
                return len
            }

            override fun close() = Unit
        }
        try {
            HistoryBackup.read(endless)
            fail("Expected refusal")
        } catch (e: BackupException) {
            assertTrue(e.error == BackupError.TOO_LARGE || e.error == BackupError.NOT_A_BACKUP)
        }
    }

    @Test
    fun endlessLegacyCsvStopsAtSizeLimit() {
        val prefix = CsvExport.HEADER + "\n"
        val endless = object : Reader() {
            private var sent = 0
            override fun read(cbuf: CharArray, off: Int, len: Int): Int {
                for (i in 0 until len) {
                    val index = sent++
                    cbuf[off + i] = if (index < prefix.length) prefix[index] else '\n'
                }
                return len
            }

            override fun close() = Unit
        }
        try {
            HistoryBackup.read(endless)
            fail("Expected refusal")
        } catch (e: BackupException) {
            assertEquals(BackupError.TOO_LARGE, e.error)
        }
    }

    @Test
    fun newerFormatVersionIsRefusedBeforeAnythingElse() {
        val text = "#voltra-backup\n#format_version=2\nsome future layout\n"
        assertRefused(BackupError.NEWER_FORMAT, text)
    }

    @Test
    fun newerSchemaVersionIsRefused() {
        val lines = header.toMutableList().also { it[2] = "#schema_version=${HistoryStore.SCHEMA_VERSION + 1}" } +
            "1700000000000,80,true,false,,,,,,"
        assertRefused(BackupError.NEWER_SCHEMA, sealed(lines))
    }

    @Test
    fun newerSchemaWithChangedColumnsStillGetsTheUpdateMessage() {
        val lines = header.toMutableList().also {
            it[2] = "#schema_version=${HistoryStore.SCHEMA_VERSION + 1}"
            it[5] = "timestamp_ms,level_percent,plugged,charging,battery_health,charge_counter_uAh"
        } + "1700000000000,80,true,false,good,3400000"
        assertRefused(BackupError.NEWER_SCHEMA, sealed(lines))
        // The same layout damage on the current schema is a corrupt file, not a newer one.
        val current = header.toMutableList().also { it[5] = "timestamp_ms,level_percent" } + "1700000000000,80"
        assertRefused(BackupError.INVALID_HEADER, sealed(current))
    }

    @Test
    fun manyDistinctUnknownHeaderKeysAreRefusedWithoutBeingStored() {
        // 850,000 short distinct keys (about 7.5 MB) made the old reader run out of memory in a 64 MiB heap.
        val head = "#voltra-backup\n#format_version=1\n#schema_version=6\n#retention_days=30\n#sample_count=1\n"
        val endless = object : Reader() {
            private var key = 0
            private var current = head
            private var position = 0
            override fun read(cbuf: CharArray, off: Int, len: Int): Int {
                for (i in 0 until len) {
                    if (position == current.length) {
                        if (key >= 850_000) return if (i == 0) -1 else i
                        current = "#k${key++}=v\n"
                        position = 0
                    }
                    cbuf[off + i] = current[position++]
                }
                return len
            }

            override fun close() = Unit
        }
        try {
            HistoryBackup.read(endless)
            fail("Expected refusal")
        } catch (e: BackupException) {
            assertEquals(BackupError.TOO_LARGE, e.error)
        }
        // A handful of informational keys is still fine.
        val lines = encode().trimEnd('\n').split('\n').dropLast(1).toMutableList()
        repeat(5) { lines.add(4, "#note$it=hello") }
        assertEquals(samples, HistoryBackup.read(StringReader(sealed(lines))).samples)
    }

    @Test
    fun schemasOlderThanSupportedAreRefused() {
        val lines = header.toMutableList().also { it[2] = "#schema_version=5" } + "1700000000000,80,true,false,,,,,,"
        assertRefused(BackupError.UNSUPPORTED_SCHEMA, sealed(lines))
    }

    @Test
    fun invalidHeadersAreRefused() {
        val row = "1700000000000,80,true,false,,,,,,"
        fun with(index: Int, line: String?) =
            sealed(header.toMutableList().also { if (line == null) it.removeAt(index) else it[index] = line } + row)
        assertRefused(BackupError.INVALID_HEADER, with(1, "#format_version=abc"))
        assertRefused(BackupError.INVALID_HEADER, with(1, "#format_version=0"))
        assertRefused(BackupError.INVALID_HEADER, with(2, "#schema_version=x"))
        assertRefused(BackupError.INVALID_HEADER, with(3, "#retention_days=14"))
        assertRefused(BackupError.INVALID_HEADER, with(3, null))
        assertRefused(BackupError.INVALID_HEADER, with(4, "#sample_count=-1"))
        assertRefused(BackupError.INVALID_HEADER, with(4, "#sample_count=one"))
        assertRefused(BackupError.INVALID_HEADER, with(5, "timestamp,level"))
        assertRefused(BackupError.INVALID_HEADER, with(3, "#retention_days=30\n#retention_days=7"))
        assertRefused(BackupError.INVALID_HEADER, with(3, "#no separator"))
        assertRefused(BackupError.TOO_LARGE, with(4, "#sample_count=${HistoryStore.MAX_SAMPLES + 1}"))
    }

    @Test
    fun truncatedFilesAreRefusedAtEveryCutPoint() {
        val lines = encode().trimEnd('\n').split('\n')
        // Cut after each complete line, including right before the trailer.
        for (keep in 1 until lines.size) {
            val cut = lines.take(keep).joinToString("\n", postfix = "\n")
            val e = failure(cut)
            assertTrue("cut after $keep lines -> ${e.error}", e.error == BackupError.TRUNCATED)
        }
        // Cut in the middle of the trailer and in the middle of a row.
        assertRefused(BackupError.TRUNCATED, encode().dropLast(20))
        val midRow = lines.take(9).joinToString("\n") + "\n1700000300000,79,fal"
        assertRefused(BackupError.INVALID_ROW, midRow)
    }

    @Test
    fun tamperedContentFailsTheChecksum() {
        val text = encode().replace(",80,true,false,", ",81,true,false,")
        assertRefused(BackupError.CHECKSUM_MISMATCH, text)
        assertRefused(BackupError.CHECKSUM_MISMATCH, encode().replace("#retention_days=90", "#retention_days=30"))
    }

    @Test
    fun deletedRowIsRefused() {
        val lines = encode().trimEnd('\n').split('\n').toMutableList()
        lines.removeAt(9)
        assertRefused(BackupError.COUNT_MISMATCH, lines.joinToString("\n", postfix = "\n"))
    }

    @Test
    fun extraRowsBeyondDeclaredCountAreRefused() {
        val lines = header.toMutableList() + listOf("1700000000000,80,true,false,,,,,,", "1700000060000,79,true,false,,,,,,")
        assertRefused(BackupError.COUNT_MISMATCH, sealed(lines))
    }

    @Test
    fun dataAfterTheTrailerIsRefused() {
        assertRefused(BackupError.TRAILING_DATA, encode() + "1700000000000,80,true,false,,,,,,\n")
        // Trailing blank lines are harmless.
        assertEquals(samples, HistoryBackup.read(StringReader(encode() + "\n\n")).samples)
    }

    @Test
    fun emptyBackupIsRefusedBecauseThereIsNothingToRestore() {
        val lines = header.toMutableList().also { it[4] = "#sample_count=0" }
        assertRefused(BackupError.EMPTY, sealed(lines))
        assertRefused(BackupError.EMPTY, CsvExport.HEADER + "\n")
    }

    @Test
    fun rowsOutOfRangeAreRefusedWithTheirLineNumber() {
        val bad = listOf(
            "abc,80,true,false,,,,,,",
            "9223372036854775808,80,true,false,,,,,,",
            "1700000000000,80,true,false,,,,,,2147483648",
            "1700000000000,101,true,false,,,,,,",
            "1700000000000,-1,true,false,,,,,,",
            "1700000000000,80,yes,false,,,,,,",
            "1700000000000,80,true,1,,,,,,",
            "1700000000000,80,true,false,2147483648,,,,,",
            "1700000000000,80,true,false,,NaN,,,,",
            "1700000000000,80,true,false,,Infinity,,,,",
            "1700000000000,80,true,false,,warm,,,,",
            "1700000000000,80,true,false,,,maybe,,,",
            "1700000000000,80,true,false,,,,,1.5,",
            "1700000000000,80,true,false,,,,,,-1",
            "1700000000000,80,true,false,,,,,",
            "1700000000000,80,true,false,,,,,,,",
            "1700000000000,80,true,false,\"1\",,,,,",
        )
        for (row in bad) {
            val e = assertRefused(BackupError.INVALID_ROW, sealed(header + row))
            assertEquals(row, 7, e.line)
        }
    }

    @Test
    fun readerFailureIsReportedAsUnreadable() {
        val broken = object : Reader() {
            override fun read(cbuf: CharArray, off: Int, len: Int): Int = throw IOException("disk gone")
            override fun close() = Unit
        }
        try {
            HistoryBackup.read(broken)
            fail("Expected refusal")
        } catch (e: BackupException) {
            assertEquals(BackupError.UNREADABLE, e.error)
        }
    }

    // --- merge planning --------------------------------------------------------------------------------------

    @Test
    fun newSamplesMatchWholeRowsOneForOne() {
        val twin = sample(5, level = 1) // same millisecond as sample(5), different reading
        val incoming = listOf(sample(0), sample(5), twin, sample(10))
        assertEquals(listOf(sample(0), twin, sample(10)), HistoryBackup.newSamples(incoming, listOf(sample(5))))
        assertEquals(emptyList<Observation>(), HistoryBackup.newSamples(incoming, incoming))
        // Identical rows are matched one for one: two in the file against one stored leaves one to add.
        assertEquals(listOf(sample(0)), HistoryBackup.newSamples(listOf(sample(0), sample(0)), listOf(sample(0))))
        assertEquals(2, HistoryBackup.newSamples(listOf(sample(0), sample(0)), emptyList()).size)
    }

    @Test
    fun previewReportsRangeCountsAndDuplicates() {
        val c = contents()
        val now = base + 3_600_000L
        val existing = listOf(samples[1], sample(-20), sample(-30))
        val preview = HistoryBackup.preview(c, existing, currentRetentionDays = 30, now = now)
        assertEquals(3, preview.sampleCount)
        assertEquals(base, preview.firstMs)
        assertEquals(base + 10 * 60_000L, preview.lastMs)
        assertEquals(2, preview.merge.stored)
        assertEquals(1, preview.merge.duplicates)
        assertEquals(90, preview.merge.retentionDays)
        assertEquals(90, preview.backupRetentionDays)
        assertEquals(1, preview.formatVersion)
        // A legacy CSV carries no retention: the merge keeps the device's own setting.
        val legacy = HistoryBackup.preview(c.copy(formatVersion = 0, retentionDays = null), existing, 30, now)
        assertEquals(30, legacy.merge.retentionDays)
        assertEquals(2, legacy.merge.stored)
    }

    @Test
    fun previewListsTheDateRangesTheMergeAddsAndTheHistoryThenCovers() {
        val now = base + 3_600_000L
        val existing = listOf(samples[1], sample(-20), sample(-30))
        val preview = HistoryBackup.preview(contents(), existing, currentRetentionDays = 30, now = now)
        // The merge adds the two rows that are not already stored; afterwards the history covers old and new rows.
        assertEquals(TimeRange(base, base + 10 * 60_000L), preview.mergeKeptRange)
        assertEquals(TimeRange(base - 30 * 60_000L, base + 10 * 60_000L), preview.mergeResultRange)
        val legacy = HistoryBackup.preview(contents().copy(formatVersion = 0, retentionDays = null), existing, 30, now)
        assertEquals(TimeRange(base, base + 10 * 60_000L), legacy.mergeKeptRange)
    }

    @Test
    fun theKeptRangeLeavesOutRowsTheLimitsDrop() {
        val now = base + 3_600_000L
        val old = sample(-100 * 24 * 60)
        val rows = listOf(old, sample(0), sample(1_000_000)) // oldest is outside 30 days, newest is in the future
        val preview = HistoryBackup.preview(contents(rows, retention = 30), emptyList(), 30, now)
        assertEquals(old.time, preview.firstMs)
        assertEquals(rows.last().time, preview.lastMs)
        assertEquals(TimeRange(base, base), preview.mergeKeptRange)
        assertEquals(TimeRange(base, base), preview.mergeResultRange)
    }

    // --- the end of the file is judged by the bytes, not by when a provider delivers them ----------------------

    /** Delivers [text] in pieces of at most [chunk] chars and never reports itself ready, like a provider that pauses. */
    private class PacedReader(private val text: String, private val chunk: Int) : Reader() {
        private var position = 0

        override fun read(buffer: CharArray, offset: Int, length: Int): Int {
            if (position >= text.length) return -1
            val count = minOf(length, chunk, text.length - position)
            text.toCharArray(buffer, offset, position, position + count)
            position += count
            return count
        }

        override fun ready(): Boolean = false

        override fun close() {}
    }

    @Test
    fun dataAfterTheTrailerIsRefusedWhateverThePacingOfTheDelivery() {
        val withExtra = encode() + "1700000000000,80,true,false,,,,,,\n"
        for (chunk in listOf(1, 2, 7, 64, withExtra.length)) {
            val e = try {
                HistoryBackup.read(PacedReader(withExtra, chunk))
                fail("chunk=$chunk: trailing data was accepted")
                throw AssertionError()
            } catch (e: BackupException) {
                e
            }
            assertEquals("chunk=$chunk", BackupError.TRAILING_DATA, e.error)
        }
    }

    @Test
    fun theSameValidBytesReadTheSameInEveryChunking() {
        val text = encode() + "\r\n\n"
        for (chunk in listOf(1, 3, 50, text.length)) {
            assertEquals("chunk=$chunk", samples, HistoryBackup.read(PacedReader(text, chunk)).samples)
        }
    }

    @Test
    fun aStreamThatEndsRightAfterTheTrailerWithoutANewlineIsStillAValidBackup() {
        val text = encode().trimEnd('\n')
        for (chunk in listOf(1, 64, text.length)) {
            assertEquals("chunk=$chunk", samples, HistoryBackup.read(PacedReader(text, chunk)).samples)
        }
    }

    // --- writer/reader contract ------------------------------------------------------------------------------

    @Test
    fun everyValueTheRecorderCanStoreReadsBack() {
        val extremes = listOf(
            sample(0, voltage = 20_001),
            sample(1, voltage = Int.MAX_VALUE, current = Int.MIN_VALUE, counter = Int.MAX_VALUE, plugType = 4096),
            sample(2, temperature = 214_748_364.7f, plugType = Int.MAX_VALUE),
            sample(3, temperature = -214_748_364.8f, counter = 1),
            sample(4, temperature = -0.0f, voltage = 1),
        ) + Observation(1, 0, plugged = false, charging = false, counter = null, temperature = null) +
            Observation(Long.MAX_VALUE, 100, plugged = true, charging = true, counter = null, temperature = 0.1f)
        val read = HistoryBackup.read(StringReader(encode(contents(extremes))))
        // Everything reads back unchanged except a negative zero, which is stored (and so exported) as zero.
        assertEquals(extremes.map { it.canonical() }, read.samples)
        assertEquals(0, read.samples[4].temperature!!.toRawBits())
    }

    @Test
    fun negativeZeroTemperatureIsReadAsZeroSoReimportingIsIdempotent() {
        val row = "1700000000000,80,true,false,,-0.0,,,,"
        val parsed = HistoryBackup.read(StringReader(CsvExport.HEADER + "\n" + row + "\n")).samples.single()
        assertEquals(0, parsed.temperature!!.toRawBits())
        assertEquals(parsed, Observation(parsed.time, 80, plugged = true, charging = false, counter = null, temperature = 0f))
        // The same row written as a sealed backup reads the same way.
        val sealedRead = HistoryBackup.read(StringReader(sealed(header.toMutableList().also { it[4] = "#sample_count=1" } + row)))
        assertEquals(parsed, sealedRead.samples.single())
    }

    @Test
    fun newerSchemaIsRefusedAsSoonAsItsVersionIsReadEvenWithAnOverlongColumnLine() {
        val longColumns = (1..60).joinToString(",") { "future_column_$it" }
        assertTrue(longColumns.length > HistoryBackup.MAX_LINE_CHARS)
        val text = listOf(
            "#voltra-backup",
            "#format_version=1",
            "#schema_version=${HistoryStore.SCHEMA_VERSION + 1}",
            "#retention_days=30",
            "#sample_count=1",
            longColumns,
            "1,2,3",
        ).joinToString("\n", postfix = "\n")
        assertRefused(BackupError.NEWER_SCHEMA, text)
        // The limits are not relaxed for the supported schema: the same overlong line there is still too large.
        val current = text.replace("#schema_version=${HistoryStore.SCHEMA_VERSION + 1}", "#schema_version=${HistoryStore.SCHEMA_VERSION}")
        assertRefused(BackupError.TOO_LARGE, current)
    }

    @Test
    fun writingAnEmptyBackupIsRefusedBeforeAnythingIsWritten() {
        val out = StringWriter()
        val e = try {
            HistoryBackup.write(out, contents(emptyList()))
            throw AssertionError("Expected the empty export to be refused")
        } catch (e: BackupException) {
            e
        }
        assertEquals(BackupError.EMPTY, e.error)
        assertEquals("", out.toString())
        // Everything the writer does produce is accepted by the reader.
        assertEquals(samples, HistoryBackup.read(StringReader(encode())).samples)
    }

    @Test
    fun exportRefusesSamplesThatCouldNotBeReadBackInsteadOfWritingAnUnrestorableFile() {
        for (bad in listOf(sample(0, level = 101), sample(0, temperature = Float.NaN), sample(0, voltage = -5))) {
            try {
                encode(contents(listOf(bad)))
                fail("Expected the export to be refused")
            } catch (expected: IllegalArgumentException) {
                // fails visibly before any file content is trusted
            }
        }
    }

    // --- sessions CSV ----------------------------------------------------------------------------------------

    @Test
    fun sessionsCsvHasDocumentedColumns() {
        val charging = Observation(base, 40, plugged = true, charging = true, counter = 1_000_000, temperature = 30f)
        val chargingEnd = Observation(base + 30 * 60_000L, 60, plugged = true, charging = true, counter = 1_800_000, temperature = 33.5f)
        val idle = Observation(base + 40 * 60_000L, 100, plugged = true, charging = false, counter = null, temperature = null)
        val sessions = listOf(
            BatterySession(charging, chargingEnd, charging = true, sampleCount = 4, peakTemperature = 33.5f),
            BatterySession(idle, idle, charging = false, sampleCount = 1),
        )
        val writer = StringWriter()
        CsvExport.writeSessions(writer, sessions)
        val lines = writer.toString().trimEnd('\n').split('\n')
        assertEquals(CsvExport.SESSIONS_HEADER, lines[0])
        assertEquals("1700000000000,1700001800000,30.0,charging,40,60,4,33.5,${sessions[0].capacity}", lines[1])
        assertEquals("1700002400000,1700002400000,0.0,plugged,100,100,1,,", lines[2])
    }

    @Test
    fun sessionsFileNameIsDated() {
        val previous = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            assertEquals("voltra-sessions-2026-11-21.csv", CsvExport.sessionsFileName(1_795_219_200_000L))
        } finally {
            TimeZone.setDefault(previous)
        }
    }
}

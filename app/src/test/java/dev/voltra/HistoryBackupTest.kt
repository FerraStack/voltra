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
    fun emptyBackupIsRefusedBecauseReplacingWithNothingWouldOnlyEraseHistory() {
        val lines = header.toMutableList().also { it[4] = "#sample_count=0" }
        assertRefused(BackupError.EMPTY, sealed(lines))
        assertRefused(BackupError.EMPTY, CsvExport.HEADER + "\n")
    }

    @Test
    fun rowsOutOfRangeAreRefusedWithTheirLineNumber() {
        val bad = listOf(
            "0,80,true,false,,,,,,", // timestamp must be positive
            "4102444800001,80,true,false,,,,,,", // after year 2100
            "abc,80,true,false,,,,,,",
            "1700000000000,101,true,false,,,,,,",
            "1700000000000,-1,true,false,,,,,,",
            "1700000000000,80,yes,false,,,,,,",
            "1700000000000,80,true,1,,,,,,",
            "1700000000000,80,true,false,-5,,,,,",
            "1700000000000,80,true,false,2147483648,,,,,",
            "1700000000000,80,true,false,,NaN,,,,",
            "1700000000000,80,true,false,,Infinity,,,,",
            "1700000000000,80,true,false,,151,,,,",
            "1700000000000,80,true,false,,-51,,,,",
            "1700000000000,80,true,false,,warm,,,,",
            "1700000000000,80,true,false,,,maybe,,,",
            "1700000000000,80,true,false,,,,256,,",
            "1700000000000,80,true,false,,,,-1,,",
            "1700000000000,80,true,false,,,,,1.5,",
            "1700000000000,80,true,false,,,,,,20001",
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
    fun newSamplesSkipsExistingTimestampsAndRepeatsInsideTheFile() {
        val incoming = listOf(sample(0), sample(5), sample(5, level = 1), sample(10))
        val existing = listOf(sample(5).time)
        val added = HistoryBackup.newSamples(incoming, existing)
        assertEquals(listOf(sample(0), sample(10)), added)
        assertEquals(emptyList<Observation>(), HistoryBackup.newSamples(incoming, incoming.map { it.time }))
    }

    @Test
    fun previewReportsRangeCountsAndDuplicates() {
        val c = contents()
        val preview = HistoryBackup.preview(c, listOf(sample(5).time, base - 1_000L, base - 2_000L))
        assertEquals(3, preview.sampleCount)
        assertEquals(base, preview.firstMs)
        assertEquals(base + 10 * 60_000L, preview.lastMs)
        assertEquals(2, preview.newCount)
        assertEquals(1, preview.duplicateCount)
        assertEquals(3, preview.existingCount)
        assertEquals(90, preview.backupRetentionDays)
        assertEquals(1, preview.formatVersion)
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

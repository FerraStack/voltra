package dev.voltra

import java.io.BufferedReader
import java.io.IOException
import java.io.Reader
import java.io.Writer
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Why a backup file was refused. Mapped to user-facing text by the UI. */
enum class BackupError {
    NOT_A_BACKUP,
    NEWER_FORMAT,
    NEWER_SCHEMA,
    UNSUPPORTED_SCHEMA,
    INVALID_HEADER,
    INVALID_ROW,
    TRUNCATED,
    COUNT_MISMATCH,
    CHECKSUM_MISMATCH,
    TRAILING_DATA,
    TOO_LARGE,
    EMPTY,
    UNREADABLE,

    /** The document provider stopped delivering data (see [ProviderRead]). */
    TIMED_OUT,

    /** Earlier reads from the same provider are still stuck, so this file was not even opened (see [ProviderRead]). */
    PROVIDER_BUSY,

    /** Earlier reads from other providers use up every reader slot, so this file was not even opened (see [ProviderRead]). */
    READERS_BUSY,
}

class BackupException(
    val error: BackupError,
    /** 1-based line number the problem was found on, or 0 when it is not tied to a line. */
    val line: Int = 0,
    message: String = error.name,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * The content of a backup file. [formatVersion] is 0 for a legacy sample CSV (no metadata), in which case
 * [retentionDays] is null.
 */
data class BackupContents(
    val formatVersion: Int,
    val schemaVersion: Int,
    val appVersion: String?,
    val createdMs: Long?,
    val retentionDays: Int?,
    val samples: List<Observation>,
)

/**
 * What the user is shown before choosing merge or replace. [merge] and [replace] are the exact outcomes the import
 * would produce right now, computed by [ImportPlanner] (the same code the database commit runs). [replace] is null for
 * a legacy sample CSV, which can only be merged.
 */
data class ImportPreview(
    val formatVersion: Int,
    val sampleCount: Int,
    val firstMs: Long,
    val lastMs: Long,
    val backupRetentionDays: Int?,
    /** Samples currently stored on this device. */
    val existingCount: Int,
    val merge: ImportOutcome,
    val replace: ImportOutcome?,
    /** Dates of the samples on this device now (what Replace would delete, what Merge adds to); null when empty. */
    val existingRange: TimeRange? = null,
    /** Dates of the file's samples that Merge would add (after every limit); null when it adds none. */
    val mergeKeptRange: TimeRange? = null,
    /** Dates of the whole history after a Merge. */
    val mergeResultRange: TimeRange? = null,
    /** Dates of the file's samples that Replace would keep (the whole history afterwards); null when none. */
    val replaceKeptRange: TimeRange? = null,
)

/** The text backup format documented in `docs/BACKUP_FORMAT.md`. */
object HistoryBackup {
    const val FORMAT_VERSION = 1
    const val MIN_SCHEMA_VERSION = 6
    const val MAGIC = "#voltra-backup"
    const val END_PREFIX = "#end sha256="
    const val MAX_ROWS = HistoryStore.MAX_SAMPLES
    const val MAX_CHARS = 8L * 1024 * 1024
    const val MAX_LINE_CHARS = 512
    const val MAX_HEADER_LINES = 32
    private const val COLUMN_COUNT = 10
    private const val SHA256_HEX_CHARS = 64
    private const val HEX = "0123456789abcdef"
    private val KNOWN_KEYS =
        setOf("format_version", "schema_version", "app_version", "created_ms", "retention_days", "sample_count")

    fun fileName(nowMs: Long = System.currentTimeMillis()): String =
        "voltra-backup-${SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(nowMs))}.voltra"

    fun write(writer: Writer, contents: BackupContents) {
        // The reader refuses a backup without samples, so none is written; checked before the first byte is output.
        if (contents.samples.isEmpty()) throw BackupException(BackupError.EMPTY, 0, "There is no history to back up")
        val retention = requireNotNull(contents.retentionDays) { "A backup needs a retention setting" }
        require(retention in HistoryStore.RETENTION_OPTIONS) { "Unsupported retention: $retention" }
        val digest = MessageDigest.getInstance("SHA-256")
        fun line(text: String) {
            writer.append(text).append('\n')
            digest.update(text.toByteArray(Charsets.UTF_8))
            digest.update(NEWLINE)
        }
        line(MAGIC)
        line("#format_version=$FORMAT_VERSION")
        line("#schema_version=${contents.schemaVersion}")
        contents.appVersion?.let { line("#app_version=${it.filter { c -> c.isLetterOrDigit() || c in ".-+_" }}") }
        contents.createdMs?.let { line("#created_ms=$it") }
        line("#retention_days=$retention")
        line("#sample_count=${contents.samples.size}")
        line(CsvExport.HEADER)
        contents.samples.forEach { line(checkedRow(it)) }
        writer.append(END_PREFIX).append(hex(digest.digest())).append('\n')
    }

    /**
     * The row text for [sample], proven to read back as exactly the same sample. Anything the reader would refuse or
     * change makes the export fail instead of producing a backup that cannot be restored. The only normalization is
     * [Observation.canonical] (a negative zero temperature is written as zero, as the database stores it).
     */
    private fun checkedRow(original: Observation): String {
        val sample = original.canonical()
        val text = CsvExport.formatRow(sample)
        val parsed = try {
            parseRow(text, 0)
        } catch (e: BackupException) {
            throw IllegalArgumentException("A stored sample cannot be represented in a backup: ${e.message}", e)
        }
        require(parsed == sample) { "A stored sample would not read back unchanged" }
        return text
    }

    /** Like [read], and also closes [reader]; a failure while closing counts as an unreadable file. */
    fun readAndClose(reader: Reader): BackupContents {
        val contents = try {
            reader.use { read(it) }
        } catch (e: IOException) {
            throw BackupException(BackupError.UNREADABLE, 0, "Could not read the file", e)
        }
        return contents
    }

    /**
     * Reads and fully validates a backup (or a legacy sample CSV) without touching any database.
     * Throws [BackupException] on any problem.
     */
    fun read(reader: Reader): BackupContents {
        val contents = try {
            readInternal(LineReader(reader))
        } catch (e: IOException) {
            throw BackupException(BackupError.UNREADABLE, 0, "Could not read the file", e)
        }
        if (contents.samples.isEmpty()) throw BackupException(BackupError.EMPTY, 0, "The file contains no samples")
        return contents
    }

    /**
     * The samples of [samples] that are not on this device yet. The identity of a sample is its complete row (all ten
     * columns), so distinct readings that share a millisecond are both kept, while a sample that is already stored, or
     * repeated identically, is matched one for one. Importing a backup again therefore adds nothing.
     */
    fun newSamples(samples: List<Observation>, existing: Collection<Observation>): List<Observation> {
        val available = HashMap<Observation, Int>()
        existing.forEach { available.merge(it, 1, Int::plus) }
        return samples.filter { sample ->
            val left = available[sample] ?: 0
            if (left > 0) {
                available[sample] = left - 1
                false
            } else {
                true
            }
        }
    }

    fun preview(
        contents: BackupContents,
        existing: List<Observation>,
        currentRetentionDays: Int,
        now: Long = System.currentTimeMillis(),
    ): ImportPreview {
        fun plan(mode: ImportMode) = ImportPlanner.plan(
            incoming = contents.samples,
            existing = existing,
            mode = mode,
            currentRetentionDays = currentRetentionDays,
            backupRetentionDays = contents.retentionDays,
            now = now,
        )
        val merge = plan(ImportMode.MERGE)
        val replace = if (contents.retentionDays != null) plan(ImportMode.REPLACE) else null
        return ImportPreview(
            formatVersion = contents.formatVersion,
            sampleCount = contents.samples.size,
            firstMs = contents.samples.minOf { it.time },
            lastMs = contents.samples.maxOf { it.time },
            backupRetentionDays = contents.retentionDays,
            existingCount = existing.size,
            merge = merge.outcome,
            replace = replace?.outcome,
            existingRange = ImportPlanner.rangeOf(existing),
            mergeKeptRange = ImportPlanner.rangeOf(merge.keptRows),
            mergeResultRange = merge.outcome.resultRange,
            replaceKeptRange = replace?.let { ImportPlanner.rangeOf(it.keptRows) },
        )
    }

    private fun readInternal(lines: LineReader): BackupContents {
        val first = lines.next()?.removePrefix("\uFEFF")
            ?: throw BackupException(BackupError.NOT_A_BACKUP, 0, "The file is empty")
        if (first == CsvExport.HEADER) return readLegacyCsv(lines)
        if (first != MAGIC) throw BackupException(BackupError.NOT_A_BACKUP, 1, "Missing backup marker")

        val digest = MessageDigest.getInstance("SHA-256")
        fun hashed(text: String) {
            digest.update(text.toByteArray(Charsets.UTF_8))
            digest.update(NEWLINE)
        }
        hashed(first)

        // Only the recognized keys are kept, so a file full of unknown keys cannot grow memory, and the number of
        // header lines is capped.
        val headers = HashMap<String, String>()
        var headerLines = 0
        var columnLine: String
        while (true) {
            val text = lines.next() ?: throw BackupException(BackupError.TRUNCATED, lines.number, "Header is incomplete")
            if (!text.startsWith("#")) {
                columnLine = text
                break
            }
            if (text.startsWith("#end")) {
                throw BackupException(BackupError.INVALID_HEADER, lines.number, "Trailer before samples")
            }
            if (++headerLines > MAX_HEADER_LINES) {
                throw BackupException(BackupError.TOO_LARGE, lines.number, "Too many header lines")
            }
            hashed(text)
            val separator = text.indexOf('=')
            if (separator < 2) throw BackupException(BackupError.INVALID_HEADER, lines.number, "Malformed header line")
            val key = text.substring(1, separator)
            if (key !in KNOWN_KEYS) continue
            if (headers.put(key, text.substring(separator + 1)) != null) {
                throw BackupException(BackupError.INVALID_HEADER, lines.number, "Duplicate header $key")
            }
            if (key == "format_version") checkFormatVersion(headers.getValue(key), lines.number)
            // A newer schema may lay out its columns differently (even with a longer column line than this reader
            // accepts), so it is refused as soon as its version is read, before any later line is looked at.
            if (key == "schema_version" && (headers.getValue(key).toIntOrNull() ?: 0) > HistoryStore.SCHEMA_VERSION) {
                throw BackupException(BackupError.NEWER_SCHEMA, lines.number, "Backup schema ${headers.getValue(key)} is newer than ${HistoryStore.SCHEMA_VERSION}")
            }
        }

        // Version metadata is judged before any schema-specific layout, so a file from a newer Voltra whose columns
        // changed still gets the "update Voltra" message instead of a generic corrupt-file error.
        if ("format_version" !in headers) {
            throw BackupException(BackupError.INVALID_HEADER, 0, "Missing format_version")
        }
        val schema = headers["schema_version"]?.toIntOrNull()
            ?: throw BackupException(BackupError.INVALID_HEADER, 0, "Missing or invalid schema_version")
        if (schema > HistoryStore.SCHEMA_VERSION) {
            throw BackupException(BackupError.NEWER_SCHEMA, 0, "Backup schema $schema is newer than ${HistoryStore.SCHEMA_VERSION}")
        }
        if (schema < MIN_SCHEMA_VERSION) {
            throw BackupException(BackupError.UNSUPPORTED_SCHEMA, 0, "Backup schema $schema is no longer supported")
        }
        val retention = headers["retention_days"]?.toIntOrNull()?.takeIf { it in HistoryStore.RETENTION_OPTIONS }
            ?: throw BackupException(BackupError.INVALID_HEADER, 0, "Missing or invalid retention_days")
        val declared = headers["sample_count"]?.toIntOrNull()?.takeIf { it >= 0 }
            ?: throw BackupException(BackupError.INVALID_HEADER, 0, "Missing or invalid sample_count")
        if (declared > MAX_ROWS) throw BackupException(BackupError.TOO_LARGE, 0, "Too many samples: $declared")
        if (columnLine != CsvExport.HEADER) {
            throw BackupException(BackupError.INVALID_HEADER, lines.number, "Unexpected column header")
        }
        hashed(columnLine)

        val rows = ArrayList<Observation>(declared)
        var trailer: String? = null
        while (trailer == null) {
            val text = lines.next() ?: throw BackupException(BackupError.TRUNCATED, lines.number, "Missing trailer")
            if (text.startsWith("#")) {
                trailer = text
            } else {
                if (rows.size >= declared) {
                    throw BackupException(BackupError.COUNT_MISMATCH, lines.number, "More samples than declared")
                }
                hashed(text)
                rows.add(parseRow(text, lines.number))
            }
        }
        if (!trailer.startsWith(END_PREFIX)) {
            throw BackupException(BackupError.INVALID_ROW, lines.number, "Unexpected line in samples")
        }
        if (rows.size != declared) {
            throw BackupException(BackupError.COUNT_MISMATCH, lines.number, "Expected $declared samples, found ${rows.size}")
        }
        val given = trailer.substring(END_PREFIX.length)
        if (given.length < SHA256_HEX_CHARS) {
            throw BackupException(BackupError.TRUNCATED, lines.number, "Trailer is incomplete")
        }
        if (!given.equals(hex(digest.digest()), ignoreCase = true)) {
            throw BackupException(BackupError.CHECKSUM_MISMATCH, lines.number, "Checksum does not match")
        }
        // Read to the real end of the stream: whether trailing bytes are refused must not depend on how a provider
        // chunks or paces its delivery. (Only blank lines may follow the trailer.) A provider that never ends the
        // stream does not complete here; the caller's deadline ([ProviderRead]) then refuses the file as stalled.
        while (true) {
            val extra = lines.next() ?: break
            if (extra.isNotBlank()) throw BackupException(BackupError.TRAILING_DATA, lines.number, "Data after trailer")
        }
        return BackupContents(
            formatVersion = FORMAT_VERSION,
            schemaVersion = schema,
            appVersion = headers["app_version"]?.takeIf { it.isNotBlank() },
            createdMs = headers["created_ms"]?.toLongOrNull(),
            retentionDays = retention,
            samples = rows,
        )
    }

    private fun checkFormatVersion(value: String, line: Int) {
        val version = value.toIntOrNull() ?: throw BackupException(BackupError.INVALID_HEADER, line, "Invalid format_version")
        if (version > FORMAT_VERSION) {
            throw BackupException(BackupError.NEWER_FORMAT, line, "Backup format $version is newer than $FORMAT_VERSION")
        }
        if (version < 1) throw BackupException(BackupError.INVALID_HEADER, line, "Invalid format_version")
    }

    /**
     * The sample CSV written by Voltra 1.0.0: column header, then rows; no metadata and no trailer. Its writer ends
     * every row with a newline, so a last row without one was cut short. A cut exactly at a row boundary cannot be
     * detected, which is why a legacy file can only be merged, never used to replace history.
     */
    private fun readLegacyCsv(lines: LineReader): BackupContents {
        val rows = ArrayList<Observation>()
        while (true) {
            val text = lines.next() ?: break
            if (text.isBlank()) continue
            if (!lines.terminated) throw BackupException(BackupError.TRUNCATED, lines.number, "The last row has no line ending")
            if (rows.size >= MAX_ROWS) throw BackupException(BackupError.TOO_LARGE, lines.number, "Too many samples")
            rows.add(parseRow(text, lines.number))
        }
        return BackupContents(
            formatVersion = 0,
            schemaVersion = MIN_SCHEMA_VERSION,
            appVersion = null,
            createdMs = null,
            retentionDays = null,
            samples = rows,
        )
    }

    internal fun parseRow(text: String, line: Int): Observation {
        val fields = text.split(',')
        if (fields.size != COLUMN_COUNT) {
            throw BackupException(BackupError.INVALID_ROW, line, "Line $line: expected $COLUMN_COUNT fields, found ${fields.size}")
        }
        fun bad(column: String): Nothing =
            throw BackupException(BackupError.INVALID_ROW, line, "Line $line: invalid $column")

        fun flag(value: String): Boolean? = when (value) {
            "true" -> true
            "false" -> false
            else -> null
        }

        // These ranges accept every value HistoryStore.record can persist from a Reading, so a backup written by
        // this app always reads back (see HistoryImportTest.everyValueTheRecorderCanStoreSurvivesExportAndImport).
        val time = fields[0].toLongOrNull() ?: bad("timestamp_ms")
        val level = fields[1].toIntOrNull()?.takeIf { it in 0..100 } ?: bad("level_percent")
        val plugged = flag(fields[2]) ?: bad("plugged")
        val charging = flag(fields[3]) ?: bad("charging")
        val counter = if (fields[4].isEmpty()) null else fields[4].toIntOrNull() ?: bad("charge_counter_uAh")
        val temperature = if (fields[5].isEmpty()) {
            null
        } else {
            fields[5].toFloatOrNull()?.takeIf { it.isFinite() } ?: bad("temperature_c")
        }
        val screenOn = if (fields[6].isEmpty()) null else flag(fields[6]) ?: bad("device_interactive")
        val plugType = if (fields[7].isEmpty()) null else fields[7].toIntOrNull() ?: bad("plug_type")
        val current = if (fields[8].isEmpty()) null else fields[8].toIntOrNull() ?: bad("current_ua")
        val voltage = if (fields[9].isEmpty()) null else fields[9].toIntOrNull()?.takeIf { it >= 0 } ?: bad("voltage_mv")
        return Observation(
            time = time,
            level = level,
            plugged = plugged,
            charging = charging,
            counter = counter,
            temperature = temperature,
            screenOn = screenOn,
            plugType = plugType,
            currentMicroamps = current,
            voltageMv = voltage,
        ).canonical()
    }

    private val NEWLINE = byteArrayOf('\n'.code.toByte())

    internal fun hex(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            out.append(HEX[(b.toInt() shr 4) and 0xF]).append(HEX[b.toInt() and 0xF])
        }
        return out.toString()
    }

    /** Reads lines with a hard cap on total size and line length so a wrong file cannot exhaust memory. */
    private class LineReader(source: Reader) {
        private val reader: Reader = if (source is BufferedReader) source else BufferedReader(source)
        private var consumed = 0L

        /** Number of the line most recently returned (1-based). */
        var number = 0
            private set

        /** Whether the line most recently returned ended with a line feed (false for a final unterminated line). */
        var terminated = true
            private set

        fun next(): String? {
            val text = StringBuilder()
            while (true) {
                val c = reader.read()
                if (c == -1) {
                    if (text.isEmpty()) return null
                    number++
                    terminated = false
                    return finish(text)
                }
                if (++consumed > MAX_CHARS) throw BackupException(BackupError.TOO_LARGE, number + 1, "File is too large")
                if (c == '\n'.code) {
                    number++
                    terminated = true
                    return finish(text)
                }
                if (text.length >= MAX_LINE_CHARS) throw BackupException(BackupError.TOO_LARGE, number + 1, "Line is too long")
                text.append(c.toChar())
            }
        }

        private fun finish(text: StringBuilder): String {
            if (text.isNotEmpty() && text[text.length - 1] == '\r') text.setLength(text.length - 1)
            return text.toString()
        }
    }
}

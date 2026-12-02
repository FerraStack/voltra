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

/** What the user is shown before choosing merge or replace. */
data class ImportPreview(
    val formatVersion: Int,
    val sampleCount: Int,
    val firstMs: Long,
    val lastMs: Long,
    val backupRetentionDays: Int?,
    /** Samples whose timestamp is not on this device yet. */
    val newCount: Int,
    /** Samples whose timestamp already exists on this device (or earlier in the file). */
    val duplicateCount: Int,
    /** Samples currently stored on this device. */
    val existingCount: Int,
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
    const val MAX_TIMESTAMP_MS = 4_102_444_800_000L
    private const val COLUMN_COUNT = 10
    private const val SHA256_HEX_CHARS = 64
    private const val HEX = "0123456789abcdef"

    fun fileName(nowMs: Long = System.currentTimeMillis()): String =
        "voltra-backup-${SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(nowMs))}.voltra"

    fun write(writer: Writer, contents: BackupContents) {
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
        contents.samples.forEach { line(CsvExport.formatRow(it)) }
        writer.append(END_PREFIX).append(hex(digest.digest())).append('\n')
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

    /** Samples in [samples] whose timestamp is not in [existingTimes] and not seen earlier in [samples]. */
    fun newSamples(samples: List<Observation>, existingTimes: Collection<Long>): List<Observation> {
        val seen = HashSet<Long>(existingTimes)
        return samples.filter { seen.add(it.time) }
    }

    fun preview(contents: BackupContents, existingTimes: List<Long>): ImportPreview {
        val added = newSamples(contents.samples, existingTimes).size
        return ImportPreview(
            formatVersion = contents.formatVersion,
            sampleCount = contents.samples.size,
            firstMs = contents.samples.minOf { it.time },
            lastMs = contents.samples.maxOf { it.time },
            backupRetentionDays = contents.retentionDays,
            newCount = added,
            duplicateCount = contents.samples.size - added,
            existingCount = existingTimes.size,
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

        val headers = LinkedHashMap<String, String>()
        while (true) {
            val text = lines.next() ?: throw BackupException(BackupError.TRUNCATED, lines.number, "Header is incomplete")
            if (!text.startsWith("#")) {
                if (text != CsvExport.HEADER) {
                    throw BackupException(BackupError.INVALID_HEADER, lines.number, "Unexpected column header")
                }
                hashed(text)
                break
            }
            if (text.startsWith("#end")) {
                throw BackupException(BackupError.INVALID_HEADER, lines.number, "Trailer before samples")
            }
            hashed(text)
            val separator = text.indexOf('=')
            if (separator < 2) throw BackupException(BackupError.INVALID_HEADER, lines.number, "Malformed header line")
            val key = text.substring(1, separator)
            if (headers.put(key, text.substring(separator + 1)) != null) {
                throw BackupException(BackupError.INVALID_HEADER, lines.number, "Duplicate header $key")
            }
            if (key == "format_version") checkFormatVersion(headers.getValue(key), lines.number)
        }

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

    /** The sample CSV written by Voltra 1.0.0: column header, then rows; no metadata and no trailer. */
    private fun readLegacyCsv(lines: LineReader): BackupContents {
        val rows = ArrayList<Observation>()
        while (true) {
            val text = lines.next() ?: break
            if (text.isBlank()) continue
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

        val time = fields[0].toLongOrNull()?.takeIf { it in 1..MAX_TIMESTAMP_MS } ?: bad("timestamp_ms")
        val level = fields[1].toIntOrNull()?.takeIf { it in 0..100 } ?: bad("level_percent")
        val plugged = flag(fields[2]) ?: bad("plugged")
        val charging = flag(fields[3]) ?: bad("charging")
        val counter = if (fields[4].isEmpty()) null else fields[4].toIntOrNull()?.takeIf { it >= 0 } ?: bad("charge_counter_uAh")
        val temperature = if (fields[5].isEmpty()) {
            null
        } else {
            fields[5].toFloatOrNull()?.takeIf { it.isFinite() && it in -50f..150f } ?: bad("temperature_c")
        }
        val screenOn = if (fields[6].isEmpty()) null else flag(fields[6]) ?: bad("device_interactive")
        val plugType = if (fields[7].isEmpty()) null else fields[7].toIntOrNull()?.takeIf { it in 0..255 } ?: bad("plug_type")
        val current = if (fields[8].isEmpty()) null else fields[8].toIntOrNull() ?: bad("current_ua")
        val voltage = if (fields[9].isEmpty()) null else fields[9].toIntOrNull()?.takeIf { it in 0..20_000 } ?: bad("voltage_mv")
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
        )
    }

    private val NEWLINE = byteArrayOf('\n'.code.toByte())

    private fun hex(bytes: ByteArray): String {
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

        fun next(): String? {
            val text = StringBuilder()
            while (true) {
                val c = reader.read()
                if (c == -1) {
                    if (text.isEmpty()) return null
                    number++
                    return finish(text)
                }
                if (++consumed > MAX_CHARS) throw BackupException(BackupError.TOO_LARGE, number + 1, "File is too large")
                if (c == '\n'.code) {
                    number++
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

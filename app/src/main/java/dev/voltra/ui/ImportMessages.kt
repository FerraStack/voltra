package dev.voltra.ui

import android.content.Context
import dev.voltra.BackupError
import dev.voltra.BackupException
import dev.voltra.ImportMode
import dev.voltra.ImportOutcome
import dev.voltra.R

/**
 * The texts the import flow shows in the snackbar. They live here, apart from the view model, so the tests (and the
 * rendered evidence) use exactly the strings the app shows, and so a new [BackupError] cannot be added without the
 * `when` below naming its message.
 */
internal fun importSummaryText(context: Context, mode: ImportMode, result: ImportOutcome): String {
    val message = when (mode) {
        ImportMode.MERGE -> context.getString(R.string.msg_import_merged, result.stored, result.duplicates)
        ImportMode.REPLACE -> context.getString(R.string.msg_import_replaced, result.totalAfter)
    }
    return if (result.notKept > 0) {
        message + " " + context.getString(R.string.msg_import_pruned, result.notKept)
    } else {
        message
    }
}

/** What the picked file could not be read for. Provider and total saturation are different causes with different remedies. */
internal fun importErrorText(context: Context, error: Throwable): String {
    val backup = error as? BackupException
    return when (backup?.error) {
        BackupError.NOT_A_BACKUP -> context.getString(R.string.err_import_not_backup)
        BackupError.NEWER_FORMAT, BackupError.NEWER_SCHEMA -> context.getString(R.string.err_import_newer)
        BackupError.UNSUPPORTED_SCHEMA -> context.getString(R.string.err_import_old)
        BackupError.TRUNCATED -> context.getString(R.string.err_import_truncated)
        BackupError.INVALID_HEADER,
        BackupError.COUNT_MISMATCH,
        BackupError.CHECKSUM_MISMATCH,
        BackupError.TRAILING_DATA,
        -> context.getString(R.string.err_import_corrupt)
        BackupError.INVALID_ROW -> context.getString(R.string.err_import_row, backup?.line ?: 0)
        BackupError.TOO_LARGE -> context.getString(R.string.err_import_too_large)
        BackupError.EMPTY -> context.getString(R.string.err_import_empty)
        BackupError.TIMED_OUT -> context.getString(R.string.err_import_stalled)
        BackupError.PROVIDER_BUSY -> context.getString(R.string.err_import_reader_busy)
        BackupError.READERS_BUSY -> context.getString(R.string.err_import_readers_busy)
        BackupError.UNREADABLE, null -> context.getString(R.string.err_import_unreadable)
    }
}

/** The snackbar for a file that was refused: the reason, and that the history was not changed. */
internal fun importRefusedText(context: Context, error: Throwable): String =
    context.getString(R.string.msg_import_refused, importErrorText(context, error))

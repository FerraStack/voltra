package dev.voltra.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import dev.voltra.ImportMode
import dev.voltra.ImportPreview
import dev.voltra.R

/**
 * Back, Escape-style system dismissal and a tap outside the dialog all mean "not now": they close the dialog (or, for
 * the Replace confirmation, return to the summary) and never confirm anything. Only a press on Merge or Replace
 * changes the history. Stated explicitly so a library default cannot silently change it.
 */
internal val ModalProperties = DialogProperties(dismissOnBackPress = true, dismissOnClickOutside = true)

/**
 * The two dialogs that follow a picked backup: the summary with Merge and Replace…, and the separate confirmation
 * Replace needs. Every number and date range shown comes from [preview], i.e. from the same plan the database commit
 * re-checks, and each choice lists the dates it keeps (and, for Replace, the dates it deletes).
 */
@Composable
fun ImportDialogs(
    preview: ImportPreview,
    confirmReplace: Boolean,
    onDismissImport: () -> Unit,
    onDismissReplace: () -> Unit,
    onRequestReplace: () -> Unit,
    onConfirm: (ImportMode) -> Unit,
) {
    val replace = preview.replace
    if (confirmReplace && replace != null) {
        AlertDialog(
            onDismissRequest = onDismissReplace,
            properties = ModalProperties,
            title = { Text(stringResource(R.string.dialog_replace_title)) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        stringResource(
                            R.string.dialog_replace_body,
                            preview.existingCount,
                            replace.stored,
                            replace.retentionDays,
                        ),
                    )
                    preview.existingRange?.let { deleted ->
                        Text(
                            stringResource(
                                R.string.dialog_replace_deleted_range,
                                Formatters.date(deleted.fromMs),
                                Formatters.date(deleted.toMs),
                            ),
                        )
                    }
                    preview.replaceKeptRange?.let { kept ->
                        Text(
                            stringResource(
                                R.string.dialog_replace_kept_range,
                                Formatters.date(kept.fromMs),
                                Formatters.date(kept.toMs),
                            ),
                        )
                    }
                    if (replace.notKept > 0) {
                        Text(stringResource(R.string.dialog_replace_not_kept, replace.notKept))
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = replace.stored > 0,
                    onClick = { onConfirm(ImportMode.REPLACE) },
                ) {
                    Text(stringResource(R.string.action_replace), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissReplace) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
        return
    }

    val merge = preview.merge
    AlertDialog(
        onDismissRequest = onDismissImport,
        properties = ModalProperties,
        title = { Text(stringResource(R.string.dialog_import_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    stringResource(
                        R.string.dialog_import_range,
                        preview.sampleCount,
                        Formatters.date(preview.firstMs),
                        Formatters.date(preview.lastMs),
                    ),
                )
                val mergeKept = preview.mergeKeptRange
                val mergeResult = preview.mergeResultRange
                if (merge.stored > 0) {
                    Text(stringResource(R.string.dialog_import_merge_line, merge.stored, merge.duplicates))
                    if (mergeKept != null && mergeResult != null) {
                        Text(
                            stringResource(
                                R.string.dialog_import_merge_range,
                                Formatters.date(mergeKept.fromMs),
                                Formatters.date(mergeKept.toMs),
                                Formatters.date(mergeResult.fromMs),
                                Formatters.date(mergeResult.toMs),
                            ),
                        )
                    }
                } else {
                    Text(stringResource(R.string.dialog_import_nothing))
                }
                // Each choice lists what it would not keep, with its own retention window.
                if (merge.notKept > 0) {
                    Text(
                        stringResource(
                            R.string.dialog_import_merge_not_kept,
                            merge.futureDated,
                            merge.outsideRetention,
                            merge.retentionDays,
                            merge.overCap,
                        ),
                    )
                }
                if (replace != null) {
                    Text(
                        stringResource(
                            R.string.dialog_import_replace_line,
                            preview.existingCount,
                            replace.stored,
                        ),
                    )
                    preview.replaceKeptRange?.let { kept ->
                        Text(
                            stringResource(
                                R.string.dialog_import_replace_range,
                                Formatters.date(kept.fromMs),
                                Formatters.date(kept.toMs),
                            ),
                        )
                    }
                    if (replace.notKept > 0) {
                        Text(
                            stringResource(
                                R.string.dialog_import_replace_not_kept,
                                replace.futureDated,
                                replace.outsideRetention,
                                replace.retentionDays,
                                replace.overCap,
                            ),
                        )
                    }
                } else {
                    Text(stringResource(R.string.dialog_import_legacy))
                }
            }
        },
        // Three actions are stacked rather than put side by side, so none is clipped by a long translation or a
        // large font size.
        confirmButton = {
            Column(horizontalAlignment = Alignment.End) {
                TextButton(
                    enabled = merge.stored > 0,
                    onClick = { onConfirm(ImportMode.MERGE) },
                ) {
                    Text(stringResource(R.string.action_merge))
                }
                if (replace != null && replace.stored > 0) {
                    TextButton(onClick = onRequestReplace) {
                        Text(stringResource(R.string.action_replace_ellipsis), color = MaterialTheme.colorScheme.error)
                    }
                }
                TextButton(onClick = onDismissImport) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        },
    )
}

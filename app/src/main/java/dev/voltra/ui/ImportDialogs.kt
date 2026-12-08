package dev.voltra.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import dev.voltra.ImportPreview
import dev.voltra.R

/**
 * Back, Escape-style system dismissal and a tap outside the dialog all mean "not now": they close the dialog and never
 * confirm anything. Only a press on Merge changes the history. Stated explicitly so a library default cannot silently
 * change it.
 */
internal val ModalProperties = DialogProperties(dismissOnBackPress = true, dismissOnClickOutside = true)

/**
 * The summary that follows a picked backup, with Merge and Cancel. Every number and date range shown comes from
 * [preview], i.e. from the same plan the database commit re-checks. Merge adds what the file brings and deletes
 * nothing, on a new phone as much as on one that already has history.
 */
@Composable
fun ImportDialogs(
    preview: ImportPreview,
    onDismissImport: () -> Unit,
    onConfirm: () -> Unit,
) {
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
                if (preview.formatVersion < 1) {
                    Text(stringResource(R.string.dialog_import_legacy))
                }
            }
        },
        // The two actions are stacked rather than put side by side, so neither is clipped by a long translation or a
        // large font size.
        confirmButton = {
            Column(horizontalAlignment = Alignment.End) {
                TextButton(
                    enabled = merge.stored > 0,
                    onClick = onConfirm,
                ) {
                    Text(stringResource(R.string.action_merge))
                }
                TextButton(onClick = onDismissImport) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        },
    )
}

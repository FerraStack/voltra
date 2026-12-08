package dev.voltra.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** How long a recreated page may take to reach the scroll range that holds its saved offset. */
internal const val SCROLL_RESTORE_WINDOW_MS = 500L

/**
 * A page's saved scroll position that is also restored at the very end of the page.
 *
 * A recreated activity lays out once before the window insets arrive. The page is that much taller then, so its
 * scroll range is that much shorter, and [ScrollState] cuts a restored offset down to it. The range grows back with
 * the insets, but the offset does not. This puts it back, once.
 */
@Composable
internal fun rememberRestoredScrollState(): ScrollState {
    val state = rememberScrollState()
    // Taken in the first composition, before any measurement can cut it down.
    val saved = remember(state) { Snapshot.withoutReadObservation { state.value } }
    LaunchedEffect(state) { state.restoreOnceMeasured(saved) }
    return state
}

private suspend fun ScrollState.restoreOnceMeasured(saved: Int) {
    if (saved <= 0) return
    // The range is unknown (the largest Int) until the page is first measured.
    snapshotFlow { maxValue }.first { it != Int.MAX_VALUE }
    val cut = value
    if (cut >= saved) return
    // A page that really is shorter now never gets there; it ends at its new end below.
    withTimeoutOrNull(SCROLL_RESTORE_WINDOW_MS) { snapshotFlow { maxValue }.first { it >= saved } }
    // Anything else that moved the page in the meantime, a finger first of all, wins.
    if (value == cut) scrollTo(saved)
}

package dev.voltra

import androidx.compose.runtime.Composable
import dev.voltra.ui.VoltraUiState
import dev.voltra.ui.screens.SettingsScreen

/** The Settings screen with every callback a no-op, for tests that look at one state of it. */
@Composable
internal fun SettingsScreenForTest(state: VoltraUiState, retentionDays: Int = 30, onCancelImportRead: () -> Unit = {}) {
    SettingsScreen(
        state = state,
        retentionDays = retentionDays,
        onDesignInputChanged = {},
        onSaveDesign = {},
        onSelectMultiplier = {},
        onToggleMonitoring = {},
        onToggleBackground = {},
        onToggleChargeAlert = {},
        onPreviewChargeThreshold = {},
        onCommitChargeThreshold = {},
        onToggleTempAlert = {},
        onPreviewTempThreshold = {},
        onCommitTempThreshold = {},
        onToggleLowAlert = {},
        onPreviewLowThreshold = {},
        onCommitLowThreshold = {},
        onOpenNotificationSettings = {},
        onSelectTheme = {},
        onSelectTemperatureUnit = {},
        onSelectRetention = {},
        onExportCsv = {},
        onExportBackup = {},
        onExportSessionsCsv = {},
        onImportBackup = {},
        onCancelImportRead = onCancelImportRead,
        onRequestClearHistory = {},
    )
}

/** A preview with every line of the import dialog non-empty; times are fixed so the dates are the same every run. */
internal fun sampleImportPreview(now: Long, legacy: Boolean = false): ImportPreview {
    val day = HistoryStore.DAY_MS
    fun obs(time: Long, level: Int) = Observation(
        time = time,
        level = level,
        plugged = false,
        charging = false,
        counter = null,
        temperature = null,
        screenOn = true,
        plugType = 0,
        currentMicroamps = null,
        voltageMv = 3900,
    )
    // A 90-day backup of 1,000 samples taken over 100 days (so some are outside the window), three of them dated in
    // the future, and 600 samples already on the device of which 150 are also in the file.
    val step = 100 * day / 1_000
    val file = (0 until 1_000).map { obs(now - 100 * day + it * step, 20 + it % 80) } +
        (1..3).map { obs(now + it * day, 50) }
    val local = (0 until 450).map { obs(now - 25 * day + it * 5 * 60_000L, 30 + it % 60) } + file.subList(800, 950)
    val contents = BackupContents(1, HistoryStore.SCHEMA_VERSION, "1.0.0", now, 90, file)
        .let { if (legacy) it.copy(formatVersion = 0, retentionDays = null) else it }
    return HistoryBackup.preview(contents, local, currentRetentionDays = 30, now = now)
}

private fun supportObs(time: Long, level: Int) = Observation(
    time = time,
    level = level,
    plugged = false,
    charging = false,
    counter = null,
    temperature = null,
    screenOn = true,
    plugType = 0,
    currentMicroamps = null,
    voltageMv = 3900,
)

/**
 * A preview of a file whose every row is older than the 30-day retention window: the merge keeps nothing (Merge is
 * disabled) and the dialog says why. 400 samples from 60 to 45 days before [now].
 */
internal fun refusedImportPreview(now: Long): ImportPreview {
    val day = HistoryStore.DAY_MS
    val file = (0 until 400).map { supportObs(now - 60 * day + it * (15 * day / 400), 20 + it % 80) }
    val local = (0 until 450).map { supportObs(now - 25 * day + it * 5 * 60_000L, 30 + it % 60) }
    val contents = BackupContents(1, HistoryStore.SCHEMA_VERSION, "1.0.0", now, 30, file)
    return HistoryBackup.preview(contents, local, currentRetentionDays = 30, now = now)
}

/**
 * A preview whose rows are all inside the window but do not all fit: 19,500 samples are stored, so the merge adds
 * 499 of the file's 1,000 and counts 501 as over the history size limit.
 */
internal fun overCapImportPreview(now: Long): ImportPreview {
    val day = HistoryStore.DAY_MS
    val minute = 60_000L
    val file = (0 until 1_000).map { supportObs(now - 29 * day + it * minute, 20 + it % 80) }
    val local = (0 until 19_500).map { supportObs(now - 20 * day + it * minute, 30 + it % 60) }
    val contents = BackupContents(1, HistoryStore.SCHEMA_VERSION, "1.0.0", now, 30, file)
    return HistoryBackup.preview(contents, local, currentRetentionDays = 30, now = now)
}

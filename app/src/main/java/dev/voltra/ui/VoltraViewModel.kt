package dev.voltra.ui

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.voltra.AppPreferences
import dev.voltra.BackgroundSampling
import dev.voltra.BatteryRepository
import dev.voltra.BackupContents
import dev.voltra.BackupError
import dev.voltra.BackupException
import dev.voltra.BatterySnapshot
import dev.voltra.BuildConfig
import dev.voltra.ChargeAlert
import dev.voltra.CsvExport
import dev.voltra.HistoryBackup
import dev.voltra.ImportException
import dev.voltra.ImportMode
import dev.voltra.ImportPreview
import dev.voltra.ImportRefusal
import dev.voltra.ProviderRead
import dev.voltra.LowBatteryAlert
import dev.voltra.MonitorService
import dev.voltra.R
import dev.voltra.TemperatureAlert
import dev.voltra.TemperatureUnit
import dev.voltra.ThemeMode
import dev.voltra.ui.components.ChartMetric
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.Writer
import java.util.concurrent.atomic.AtomicInteger

enum class NavDestination {
    OVERVIEW,
    HISTORY,
    HEALTH,
    SETTINGS,
}

data class VoltraUiState(
    val snapshot: BatterySnapshot? = null,
    /** True when the first snapshot could not be read, so the app can offer a retry instead of spinning forever. */
    val loadFailed: Boolean = false,
    val selectedTab: NavDestination = NavDestination.OVERVIEW,
    val isRefreshing: Boolean = false,
    val retentionBusy: Boolean = false,
    val designCapacity: Int = 0,
    val designInput: String = "",
    val currentMultiplier: Int = 1,
    val chartDays: Int = 1,
    val chartMetric: ChartMetric = ChartMetric.LEVEL,
    val visibleSessions: Int = 20,
    val backgroundEnabled: Boolean = false,
    val backgroundScheduled: Boolean = false,
    val scheduleError: Boolean = false,
    val monitorRunning: Boolean = false,
    val monitorError: Boolean = false,
    val notificationsBlocked: Boolean = false,
    val chargeAlertEnabled: Boolean = false,
    val chargeAlertThreshold: Int = 80,
    val tempAlertEnabled: Boolean = false,
    val tempAlertThreshold: Int = 40,
    val lowAlertEnabled: Boolean = false,
    val lowAlertThreshold: Int = 20,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val temperatureUnit: TemperatureUnit = TemperatureUnit.CELSIUS,
    val setupDismissed: Boolean = false,
    val confirmClearDialog: Boolean = false,
    val pendingRetentionDays: Int? = null,
    val importBusy: Boolean = false,
    /** A picked file is being read and checked. This does not touch the history, so it never blocks sampling. */
    val importReading: Boolean = false,
    val importPreview: ImportPreview? = null,
    val confirmReplaceDialog: Boolean = false,
) {
    /** True while a history-changing operation runs; sampling snapshots and other history edits wait. Reading a file is not one. */
    val historyBusy: Boolean get() = retentionBusy || importBusy
}

class VoltraViewModel internal constructor(
    application: Application,
    private val repository: BatteryRepository,
    /** The clock of the import flow (summary and commit); a test fixes it. */
    private val clock: () -> Long,
) : AndroidViewModel(application) {
    constructor(application: Application) : this(application, BatteryRepository.getInstance(application), System::currentTimeMillis)

    private val app: Application = application
    private val snapshotRevision = AtomicInteger(0)

    /** The validated backup the user is looking at in the import dialog; large, so kept out of UI state. */
    private var pendingImport: BackupContents? = null

    /** The running read of a picked file, so the user can abandon a provider that never answers. */
    private var importReadJob: Job? = null

    /**
     * Where [refresh] reads a snapshot from. Instrumentation replaces it to drive a failing, delayed
     * or stale read deterministically; each refresh captures the value current when it starts.
     */
    @Volatile
    internal var snapshotSource: () -> BatterySnapshot = laterSource ?: { repository.snapshot() }

    private val _uiState = MutableStateFlow(loadInitialState())
    val uiState: StateFlow<VoltraUiState> = _uiState.asStateFlow()

    private val _snackbarMessages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val snackbarMessages: SharedFlow<String> = _snackbarMessages.asSharedFlow()

    init {
        viewModelScope.launch {
            MonitorService.isRunning.collect { running ->
                _uiState.update { state ->
                    state.copy(
                        monitorRunning = running,
                        monitorError = if (running) false else state.monitorError,
                    )
                }
            }
        }
        // The first read has its own source, so a test can fail it without failing the refreshes that
        // the activity starts on resume.
        refreshFrom(startupSource ?: snapshotSource, userInitiated = false)
    }

    private fun loadInitialState(): VoltraUiState {
        val design = repository.designCapacity
        return VoltraUiState(
            designCapacity = design,
            designInput = design.takeIf { it > 0 }?.toString().orEmpty(),
            currentMultiplier = repository.currentMultiplier,
            backgroundEnabled = BackgroundSampling.enabled(app),
            backgroundScheduled = BackgroundSampling.scheduled(app),
            monitorRunning = MonitorService.isRunning.value,
            chargeAlertEnabled = ChargeAlert.enabled(app),
            chargeAlertThreshold = ChargeAlert.threshold(app),
            tempAlertEnabled = TemperatureAlert.enabled(app),
            tempAlertThreshold = TemperatureAlert.threshold(app),
            lowAlertEnabled = LowBatteryAlert.enabled(app),
            lowAlertThreshold = LowBatteryAlert.threshold(app),
            themeMode = AppPreferences.themeMode(app),
            temperatureUnit = AppPreferences.temperatureUnit(app),
            setupDismissed = AppPreferences.isSetupDismissed(app),
        )
    }

    fun selectTab(destination: NavDestination) {
        _uiState.update { it.copy(selectedTab = destination) }
    }

    fun selectChartMetric(metric: ChartMetric) {
        _uiState.update { it.copy(chartMetric = metric) }
    }

    fun selectChartDays(days: Int) {
        _uiState.update { it.copy(chartDays = days) }
    }

    fun showMoreSessions() {
        _uiState.update { it.copy(visibleSessions = it.visibleSessions + 20) }
    }

    fun onDesignInputChanged(value: String) {
        if (value.length <= 5 && value.all(Char::isDigit)) {
            _uiState.update { it.copy(designInput = value) }
        }
    }

    fun dismissSetupCard() {
        AppPreferences.setSetupDismissed(app, true)
        _uiState.update { it.copy(setupDismissed = true) }
    }

    fun requestClearHistory() {
        _uiState.update { it.copy(confirmClearDialog = true) }
    }

    fun dismissClearHistory() {
        _uiState.update { it.copy(confirmClearDialog = false) }
    }

    fun requestRetentionChange(days: Int) {
        val currentDays = _uiState.value.snapshot?.retentionDays ?: return
        if (days == currentDays) return
        if (days < currentDays) {
            _uiState.update { it.copy(pendingRetentionDays = days) }
        } else {
            updateRetention(days)
        }
    }

    fun dismissRetentionDialog() {
        _uiState.update { it.copy(pendingRetentionDays = null) }
    }

    fun confirmRetentionChange() {
        val days = _uiState.value.pendingRetentionDays ?: return
        _uiState.update { it.copy(pendingRetentionDays = null) }
        updateRetention(days)
    }

    fun syncSystemStatus() {
        val bgEnabled = BackgroundSampling.enabled(app)
        val bgScheduled = BackgroundSampling.scheduled(app)
        val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val permitted = manager.areNotificationsEnabled()
        _uiState.update { state ->
            val anyNotificationFeature =
                state.chargeAlertEnabled || state.tempAlertEnabled || state.lowAlertEnabled || state.monitorRunning
            state.copy(
                backgroundEnabled = bgEnabled,
                backgroundScheduled = bgScheduled,
                monitorRunning = MonitorService.isRunning.value,
                notificationsBlocked = if (permitted) false else (state.notificationsBlocked || anyNotificationFeature),
            )
        }
    }

    /** With [record] false the refresh only reads: it saves no reading (the recovery after an import, see [confirmImport]). */
    fun refresh(userInitiated: Boolean = false, record: Boolean = true) {
        val source: () -> BatterySnapshot = if (record) snapshotSource else ({ repository.snapshot(record = false) })
        refreshFrom(source, userInitiated)
    }

    private fun refreshFrom(read: () -> BatterySnapshot, userInitiated: Boolean) {
        if (_uiState.value.historyBusy) return
        val revision = snapshotRevision.get()
        if (userInitiated) {
            _uiState.update { it.copy(isRefreshing = true) }
        }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { read() } }
            result.onSuccess { snapshot ->
                if (revision == snapshotRevision.get() && !_uiState.value.historyBusy) {
                    _uiState.update { state ->
                        val adjustedDays = if (state.chartDays > snapshot.retentionDays) {
                            7.coerceAtMost(snapshot.retentionDays)
                        } else {
                            state.chartDays
                        }
                        state.copy(
                            snapshot = snapshot,
                            loadFailed = false,
                            chartDays = adjustedDays,
                            isRefreshing = false,
                        )
                    }
                } else if (userInitiated) {
                    _uiState.update { it.copy(isRefreshing = false) }
                }
            }.onFailure {
                _uiState.update {
                    it.copy(
                        isRefreshing = if (userInitiated) false else it.isRefreshing,
                        loadFailed = it.snapshot == null,
                    )
                }
            }
            syncSystemStatus()
        }
    }

    fun updateDesignCapacity() {
        val input = _uiState.value.designInput
        val parsed = if (input.isEmpty()) 0 else input.toIntOrNull() ?: return
        if (parsed != 0 && parsed !in 500..50000) return
        snapshotRevision.incrementAndGet()
        viewModelScope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                repository.setDesign(parsed)
                repository.snapshot()
            }
            _uiState.update { state ->
                state.copy(
                    designCapacity = parsed,
                    designInput = parsed.takeIf { it > 0 }?.toString().orEmpty(),
                    snapshot = snapshot,
                )
            }
            _snackbarMessages.tryEmit(app.getString(R.string.msg_design_saved))
        }
    }

    fun setCurrentMultiplier(multiplier: Int) {
        if (multiplier !in BatteryRepository.MULTIPLIERS) return
        snapshotRevision.incrementAndGet()
        _uiState.update { it.copy(currentMultiplier = multiplier) }
        viewModelScope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                repository.setCurrentMultiplier(multiplier)
                repository.snapshot()
            }
            _uiState.update { it.copy(snapshot = snapshot) }
        }
    }

    fun updateRetention(days: Int) {
        _uiState.update { it.copy(retentionBusy = true) }
        snapshotRevision.incrementAndGet()
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { repository.setRetentionDaysAndSnapshot(days) }
            }
            snapshotRevision.incrementAndGet()
            result.onSuccess { snapshot ->
                _uiState.update { state ->
                    val adjustedDays = if (state.chartDays > snapshot.retentionDays) {
                        7.coerceAtMost(snapshot.retentionDays)
                    } else {
                        state.chartDays
                    }
                    state.copy(
                        snapshot = snapshot,
                        chartDays = adjustedDays,
                        retentionBusy = false,
                    )
                }
                _snackbarMessages.tryEmit(app.getString(R.string.msg_retention_updated, days))
            }.onFailure {
                _uiState.update { it.copy(retentionBusy = false) }
                _snackbarMessages.tryEmit(app.getString(R.string.msg_retention_failed))
            }
        }
    }

    fun clearHistory() {
        _uiState.update { it.copy(confirmClearDialog = false) }
        snapshotRevision.incrementAndGet()
        viewModelScope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                repository.clear()
                repository.snapshot()
            }
            _uiState.update { state ->
                state.copy(
                    designCapacity = 0,
                    designInput = "",
                    snapshot = snapshot,
                    visibleSessions = 20,
                )
            }
            _snackbarMessages.tryEmit(app.getString(R.string.msg_history_cleared))
        }
    }

    fun setBackgroundSampling(enabled: Boolean) {
        viewModelScope.launch {
            val (active, scheduled) = withContext(Dispatchers.IO) {
                val ok = BackgroundSampling.setEnabled(app, enabled) && enabled
                ok to BackgroundSampling.scheduled(app)
            }
            _uiState.update { state ->
                state.copy(
                    backgroundEnabled = active,
                    backgroundScheduled = scheduled,
                    scheduleError = enabled && !active,
                )
            }
        }
    }

    fun setMonitoring(enabled: Boolean) {
        if (!enabled) {
            MonitorService.stop(app)
            _uiState.update { it.copy(monitorRunning = false, monitorError = false) }
            return
        }
        val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!manager.areNotificationsEnabled()) {
            _uiState.update { it.copy(notificationsBlocked = true, monitorError = true) }
            return
        }
        val started = runCatching {
            MonitorService.start(app)
            true
        }.getOrDefault(false)
        _uiState.update { it.copy(monitorRunning = started, monitorError = !started) }
    }

    fun onMonitorPermissionResult(granted: Boolean) {
        if (granted) {
            _uiState.update { it.copy(notificationsBlocked = false) }
            setMonitoring(true)
        } else {
            _uiState.update { it.copy(notificationsBlocked = true, monitorError = true) }
        }
    }

    fun setChargeAlertEnabled(enabled: Boolean) {
        ChargeAlert.setEnabled(app, enabled)
        _uiState.update { it.copy(chargeAlertEnabled = enabled) }
    }

    fun onChargeAlertPermissionResult(granted: Boolean) {
        ChargeAlert.setEnabled(app, granted)
        _uiState.update { it.copy(chargeAlertEnabled = granted, notificationsBlocked = !granted) }
    }

    fun previewChargeAlertThreshold(threshold: Int) {
        _uiState.update { it.copy(chargeAlertThreshold = threshold.coerceIn(60, 100)) }
    }

    fun commitChargeAlertThreshold() {
        ChargeAlert.setThreshold(app, _uiState.value.chargeAlertThreshold)
    }

    fun setTempAlertEnabled(enabled: Boolean) {
        TemperatureAlert.setEnabled(app, enabled)
        _uiState.update { it.copy(tempAlertEnabled = enabled) }
    }

    fun onTempAlertPermissionResult(granted: Boolean) {
        TemperatureAlert.setEnabled(app, granted)
        _uiState.update { it.copy(tempAlertEnabled = granted, notificationsBlocked = !granted) }
    }

    fun previewTempAlertThreshold(thresholdC: Int) {
        _uiState.update { it.copy(tempAlertThreshold = thresholdC.coerceIn(35, 50)) }
    }

    fun commitTempAlertThreshold() {
        TemperatureAlert.setThreshold(app, _uiState.value.tempAlertThreshold)
    }

    fun setLowAlertEnabled(enabled: Boolean) {
        LowBatteryAlert.setEnabled(app, enabled)
        _uiState.update { it.copy(lowAlertEnabled = enabled) }
    }

    fun onLowAlertPermissionResult(granted: Boolean) {
        LowBatteryAlert.setEnabled(app, granted)
        _uiState.update { it.copy(lowAlertEnabled = granted, notificationsBlocked = !granted) }
    }

    fun previewLowAlertThreshold(threshold: Int) {
        _uiState.update { it.copy(lowAlertThreshold = threshold.coerceIn(5, 30)) }
    }

    fun commitLowAlertThreshold() {
        LowBatteryAlert.setThreshold(app, _uiState.value.lowAlertThreshold)
    }

    fun setThemeMode(mode: ThemeMode) {
        AppPreferences.setThemeMode(app, mode)
        _uiState.update { it.copy(themeMode = mode) }
    }

    fun setTemperatureUnit(unit: TemperatureUnit) {
        AppPreferences.setTemperatureUnit(app, unit)
        _uiState.update { it.copy(temperatureUnit = unit) }
        // Refresh widget immediately so its unit updates.
        refresh()
    }

    fun notifyEmptyExport() {
        _snackbarMessages.tryEmit(app.getString(R.string.msg_export_empty))
    }

    fun exportCsv(uri: Uri) {
        viewModelScope.launch {
            val succeeded = withContext(Dispatchers.IO) {
                runCatching {
                    val data = repository.observations()
                    app.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { writer ->
                        CsvExport.write(writer, data)
                    } ?: error("Unable to open output stream")
                }.isSuccess
            }
            _snackbarMessages.tryEmit(
                app.getString(if (succeeded) R.string.msg_export_success else R.string.msg_export_failed),
            )
        }
    }

    fun exportBackup(uri: Uri) {
        writeDocument(uri, R.string.msg_backup_saved) { writer ->
            HistoryBackup.write(writer, repository.backupContents(BuildConfig.VERSION_NAME))
        }
    }

    fun exportSessionsCsv(uri: Uri) {
        writeDocument(uri, R.string.msg_sessions_exported) { writer ->
            CsvExport.writeSessions(writer, repository.sessions())
        }
    }

    private fun writeDocument(uri: Uri, successMessage: Int, write: (Writer) -> Unit) {
        viewModelScope.launch {
            val failure = withContext(Dispatchers.IO) {
                runCatching {
                    val stream = app.contentResolver.openOutputStream(uri) ?: error("Unable to open output stream")
                    stream.bufferedWriter().use(write)
                }.onFailure {
                    // Do not leave a half-written (or empty) file behind.
                    runCatching { DocumentsContract.deleteDocument(app.contentResolver, uri) }
                }.exceptionOrNull()
            }
            // The history can be cleared between the picker opening and the write; that is reported as empty.
            val message = when {
                failure == null -> successMessage
                (failure as? BackupException)?.error == BackupError.EMPTY -> R.string.msg_export_empty
                else -> R.string.msg_export_failed
            }
            _snackbarMessages.tryEmit(app.getString(message))
        }
    }

    /**
     * Reads and validates the picked file without touching the history database, then asks the user what to do. The
     * read is bounded and cancellable ([ProviderRead]) and is not a history operation: sampling and the other
     * history controls keep working while a slow or stalled provider is read.
     */
    fun onImportFilePicked(uri: Uri) {
        if (_uiState.value.historyBusy || _uiState.value.importReading) return
        _uiState.update { it.copy(importReading = true) }
        importReadJob = viewModelScope.launch {
            try {
                val contents = ProviderRead.read(
                    // Reads are counted per provider, so one stuck provider does not block files from another.
                    key = uri.authority ?: uri.scheme ?: "unknown",
                    // A give-up (cancel or timeout) reaches the provider through this signal only while it is still
                    // opening the file; after that Android no longer forwards it. A provider that stalls later is
                    // handled by closing the stream and by ProviderRead's bound on stuck readers.
                    open = { cancellation ->
                        val signal = CancellationSignal()
                        cancellation.onCancel { signal.cancel() }
                        app.contentResolver.openFileDescriptor(uri, "r", signal)
                            ?.let { ParcelFileDescriptor.AutoCloseInputStream(it) }
                    },
                    parse = { stream -> HistoryBackup.readAndClose(stream.bufferedReader()) },
                )
                val preview = withContext(Dispatchers.IO) { repository.previewImport(contents, clock()) }
                pendingImport = contents
                _uiState.update { it.copy(importReading = false, importPreview = preview) }
            } catch (e: CancellationException) {
                _snackbarMessages.tryEmit(app.getString(R.string.msg_import_cancelled))
                throw e
            } catch (e: Exception) {
                pendingImport = null
                _snackbarMessages.tryEmit(importRefusedText(app, e))
            } finally {
                _uiState.update { it.copy(importReading = false) }
            }
        }
    }

    /** Gives up on a file that is still being read; the history was never touched. */
    fun cancelImportRead() {
        importReadJob?.cancel()
    }

    fun dismissImport() {
        pendingImport = null
        _uiState.update { it.copy(importPreview = null, confirmReplaceDialog = false) }
    }

    fun requestReplaceImport() {
        _uiState.update { it.copy(confirmReplaceDialog = true) }
    }

    fun dismissReplaceConfirmation() {
        _uiState.update { it.copy(confirmReplaceDialog = false) }
    }

    fun confirmImport(mode: ImportMode) {
        val contents = pendingImport ?: return
        val shown = _uiState.value.importPreview?.let { if (mode == ImportMode.REPLACE) it.replace else it.merge } ?: return
        if (_uiState.value.importBusy) return
        pendingImport = null
        _uiState.update { it.copy(importPreview = null, confirmReplaceDialog = false, importBusy = true) }
        snapshotRevision.incrementAndGet()
        viewModelScope.launch {
            val imported = withContext(Dispatchers.IO) {
                runCatching { repository.importHistory(contents, mode, expected = shown, now = clock()) }
            }
            val result = imported.getOrNull()
            if (result == null) {
                snapshotRevision.incrementAndGet()
                val refusal = (imported.exceptionOrNull() as? ImportException)?.reason
                if (refusal == ImportRefusal.PLAN_CHANGED) {
                    // History, retention or time moved while the dialog was open: show the new numbers and ask again.
                    val fresh = withContext(Dispatchers.IO) { runCatching { repository.previewImport(contents, clock()) }.getOrNull() }
                    pendingImport = if (fresh != null) contents else null
                    _uiState.update { it.copy(importBusy = false, importPreview = fresh) }
                } else {
                    _uiState.update { it.copy(importBusy = false) }
                }
                _snackbarMessages.tryEmit(
                    app.getString(
                        when (refusal) {
                            ImportRefusal.PLAN_CHANGED -> R.string.msg_import_changed
                            ImportRefusal.NOTHING_TO_RESTORE -> R.string.msg_import_nothing
                            ImportRefusal.REPLACE_NOT_ALLOWED -> R.string.msg_import_replace_not_allowed
                            null -> R.string.msg_import_failed
                        },
                    ),
                )
                return@launch
            }
            // Read-only: a reading recorded here, at whatever time the confirmation happened, could move the history
            // away from the date range the summary promised (a merge confirmed just after midnight).
            val snapshot = withContext(Dispatchers.IO) { runCatching { repository.snapshot(record = false) }.getOrNull() }
            snapshotRevision.incrementAndGet()
            _uiState.update { state ->
                state.copy(
                    snapshot = snapshot ?: state.snapshot,
                    chartDays = if (snapshot != null && state.chartDays > snapshot.retentionDays) {
                        7.coerceAtMost(snapshot.retentionDays)
                    } else {
                        state.chartDays
                    },
                    visibleSessions = 20,
                    importBusy = false,
                )
            }
            _snackbarMessages.tryEmit(importSummaryText(app, mode, result))
            // If that read failed, try again, still read-only: an ordinary refresh would record a reading at the time
            // of this confirmation and could move the history away from the dates the summary promised.
            if (snapshot == null) refresh(record = false)
        }
    }

    internal companion object {
        /**
         * Instrumentation sets this before the activity creates its view model, so that the one read
         * the constructor starts uses it (for example a read that fails) instead of the repository.
         * Null in production.
         */
        @Volatile
        var startupSource: (() -> BatterySnapshot)? = null

        /**
         * The initial [snapshotSource] of a new view model, used by every refresh after the first one,
         * such as the activity's own refresh on resume and Retry. Null in production.
         */
        @Volatile
        var laterSource: (() -> BatterySnapshot)? = null
    }
}

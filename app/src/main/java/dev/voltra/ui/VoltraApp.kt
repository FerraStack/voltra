package dev.voltra.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Assessment as AssessmentOutlined
import androidx.compose.material.icons.outlined.FavoriteBorder as FavoriteOutlined
import androidx.compose.material.icons.outlined.OfflineBolt as OfflineBoltOutlined
import androidx.compose.material.icons.outlined.Settings as SettingsOutlined
import androidx.compose.material.icons.rounded.Assessment
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.OfflineBolt
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.voltra.CsvExport
import dev.voltra.HistoryBackup
import dev.voltra.LocalCreateDocument
import dev.voltra.LocalOpenDocument
import dev.voltra.R
import dev.voltra.ui.screens.HealthScreen
import dev.voltra.ui.screens.HistoryScreen
import dev.voltra.ui.screens.OverviewScreen
import dev.voltra.ui.screens.SettingsScreen
import kotlinx.coroutines.delay

private data class NavItemSpec(
    val destination: NavDestination,
    val labelRes: Int,
    val headerRes: Int,
    val icon: ImageVector,
    val selectedIcon: ImageVector,
)

// Each pair is an outlined and a filled drawing of one glyph. Material's bolt and timeline look the same in both
// styles, so Overview uses the bolt in a circle and History the bar chart.
private val NavItems = listOf(
    NavItemSpec(
        NavDestination.OVERVIEW, R.string.nav_overview, R.string.header_overview,
        icon = Icons.Outlined.OfflineBoltOutlined, selectedIcon = Icons.Rounded.OfflineBolt,
    ),
    NavItemSpec(
        NavDestination.HISTORY, R.string.nav_history, R.string.header_history,
        icon = Icons.Outlined.AssessmentOutlined, selectedIcon = Icons.Rounded.Assessment,
    ),
    NavItemSpec(
        NavDestination.HEALTH, R.string.nav_health, R.string.header_health,
        icon = Icons.Outlined.FavoriteOutlined, selectedIcon = Icons.Rounded.Favorite,
    ),
    NavItemSpec(
        NavDestination.SETTINGS, R.string.nav_settings, R.string.header_settings,
        icon = Icons.Outlined.SettingsOutlined, selectedIcon = Icons.Rounded.Settings,
    ),
)

// The selected tab is told apart by shape and weight too, not only by colour (whose differences are below 3:1):
// a filled glyph and a bold label, in the bar and in the rail.
@Composable
private fun NavIcon(item: NavItemSpec, selected: Boolean) {
    val icon = if (selected) item.selectedIcon else item.icon
    // The tag names the drawing in use, for the test that guards the cue.
    Icon(icon, contentDescription = null, modifier = Modifier.testTag(icon.name))
}

@Composable
private fun NavLabel(item: NavItemSpec, selected: Boolean) {
    val label = stringResource(item.labelRes)
    // Both weights are always laid out and only one is shown, so choosing a tab does not widen the rail or move
    // anything. The bold one drops the style's tracking: it is then no wider than the regular one and does not
    // start to wrap at a large font where the regular one fits.
    Box(contentAlignment = Alignment.TopCenter) {
        for (bold in listOf(false, true)) {
            Text(
                text = label,
                fontWeight = if (bold) FontWeight.Bold else null,
                letterSpacing = if (bold) 0.sp else TextUnit.Unspecified,
                modifier = if (bold == selected) Modifier else Modifier.alpha(0f).clearAndSetSemantics {},
            )
        }
    }
}

/** The bottom navigation of the phone layout. Shared with the tests that render the app's own chrome. */
@Composable
internal fun VoltraNavigationBar(selected: NavDestination, onSelect: (NavDestination) -> Unit) {
    NavigationBar(
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
        windowInsets = WindowInsets.safeDrawing.only(
            WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom,
        ),
    ) {
        NavItems.forEach { item ->
            NavigationBarItem(
                selected = selected == item.destination,
                onClick = { onSelect(item.destination) },
                icon = { NavIcon(item, selected == item.destination) },
                label = { NavLabel(item, selected == item.destination) },
                colors = NavigationBarItemDefaults.colors(
                    indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                    selectedIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    selectedTextColor = MaterialTheme.colorScheme.onSurface,
                    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                ),
            )
        }
    }
}

/** The side navigation of the wide layout. Shared with the tests, like the bar. */
@Composable
internal fun VoltraNavigationRail(selected: NavDestination, onSelect: (NavDestination) -> Unit) {
    NavigationRail(
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
        windowInsets = WindowInsets.safeDrawing.only(
            WindowInsetsSides.Vertical + WindowInsetsSides.Start,
        ),
        modifier = Modifier.fillMaxHeight(),
    ) {
        Spacer(Modifier.height(12.dp))
        NavItems.forEach { item ->
            NavigationRailItem(
                selected = selected == item.destination,
                onClick = { onSelect(item.destination) },
                icon = { NavIcon(item, selected == item.destination) },
                label = { NavLabel(item, selected == item.destination) },
                colors = NavigationRailItemDefaults.colors(
                    indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                    selectedIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    selectedTextColor = MaterialTheme.colorScheme.onSurface,
                    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                ),
            )
        }
    }
}

/**
 * A page with the snackbar below it, not over it: while a message shows, the page ends above it, so the message never
 * hides what the page says. The [header] is laid out first at its own height and is never weighted, so a long message
 * on a short window takes the page's space and the header stays whole; the message itself keeps its full height.
 * Shared with the tests that render the app's own chrome.
 */
@Composable
internal fun PageAboveSnackbar(
    hostState: SnackbarHostState,
    modifier: Modifier = Modifier,
    header: @Composable () -> Unit = {},
    page: @Composable (Modifier) -> Unit,
) {
    Column(modifier = modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        header()
        page(Modifier.weight(1f))
        SnackbarHost(hostState)
    }
}

@Composable
fun VoltraApp(
    viewModel: VoltraViewModel,
    isActive: Boolean,
) {
    val context = LocalContext.current
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    // One scroll state per tab so switching tabs does not throw the reader back to the top.
    val overviewScroll = rememberRestoredScrollState()
    val historyScroll = rememberRestoredScrollState()
    val healthScroll = rememberRestoredScrollState()
    val settingsScroll = rememberRestoredScrollState()

    // Settings, History and Health are reached from Overview, so Back returns there before leaving the app.
    BackHandler(enabled = state.snapshot != null && state.selectedTab != NavDestination.OVERVIEW) {
        viewModel.selectTab(NavDestination.OVERVIEW)
    }

    val monitorPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        viewModel.onMonitorPermissionResult(granted)
    }
    val chargeAlertPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        viewModel.onChargeAlertPermissionResult(granted)
    }
    val tempAlertPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        viewModel.onTempAlertPermissionResult(granted)
    }
    val lowAlertPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        viewModel.onLowAlertPermissionResult(granted)
    }
    val exportLauncher = rememberLauncherForActivityResult(LocalCreateDocument("text/csv")) { uri ->
        if (uri != null) viewModel.exportCsv(uri)
    }

    val backupExportLauncher = rememberLauncherForActivityResult(
        LocalCreateDocument("application/octet-stream"),
    ) { uri ->
        if (uri != null) viewModel.exportBackup(uri)
    }
    val sessionsExportLauncher = rememberLauncherForActivityResult(LocalCreateDocument("text/csv")) { uri ->
        if (uri != null) viewModel.exportSessionsCsv(uri)
    }
    val importLauncher = rememberLauncherForActivityResult(LocalOpenDocument()) { uri ->
        if (uri != null) viewModel.onImportFilePicked(uri)
    }

    LaunchedEffect(viewModel) {
        viewModel.snackbarMessages.collect { message ->
            snackbarHostState.showSnackbar(message)
        }
    }

    LaunchedEffect(isActive) {
        while (isActive) {
            viewModel.refresh()
            delay(15_000L)
        }
    }

    fun requestNotificationOrRun(
        launcher: androidx.activity.result.ActivityResultLauncher<String>,
        onAllowed: () -> Unit,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            onAllowed()
        }
    }

    fun triggerCsvExport() {
        val current = state.snapshot
        if (current == null || current.observations.isEmpty()) {
            viewModel.notifyEmptyExport()
        } else {
            exportLauncher.launch(CsvExport.fileName(current.reading.time))
        }
    }

    fun triggerBackupExport() {
        val current = state.snapshot
        if (current == null || current.observations.isEmpty()) {
            viewModel.notifyEmptyExport()
        } else {
            backupExportLauncher.launch(HistoryBackup.fileName(current.reading.time))
        }
    }

    fun triggerSessionsExport() {
        val current = state.snapshot
        if (current == null || current.sessions.isEmpty()) {
            viewModel.notifyEmptyExport()
        } else {
            sessionsExportLauncher.launch(CsvExport.sessionsFileName(current.reading.time))
        }
    }

    fun openNotificationSettings() {
        val intent = if (Build.VERSION.SDK_INT >= 26) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
        }
        runCatching { context.startActivity(intent) }
    }

    // Confirmation dialogs
    state.pendingRetentionDays?.let { days ->
        AlertDialog(
            onDismissRequest = viewModel::dismissRetentionDialog,
            title = { Text(stringResource(R.string.dialog_shorten_retention_title)) },
            text = { Text(stringResource(R.string.dialog_shorten_retention_body, days)) },
            confirmButton = {
                TextButton(onClick = viewModel::confirmRetentionChange) {
                    Text(stringResource(R.string.action_delete_old_data))
                }
            },
            dismissButton = {
                TextButton(onClick = viewModel::dismissRetentionDialog) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    if (state.confirmClearDialog) {
        AlertDialog(
            onDismissRequest = viewModel::dismissClearHistory,
            title = { Text(stringResource(R.string.dialog_clear_title)) },
            text = { Text(stringResource(R.string.dialog_clear_body)) },
            confirmButton = {
                TextButton(onClick = viewModel::clearHistory) {
                    Text(stringResource(R.string.action_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = viewModel::dismissClearHistory) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    state.importPreview?.let { preview ->
        ImportDialogs(
            preview = preview,
            onDismissImport = viewModel::dismissImport,
            onConfirm = viewModel::confirmImport,
        )
    }

    val currentSnapshot = state.snapshot
    if (currentSnapshot == null) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .safeDrawingPadding(),
            contentAlignment = Alignment.Center,
        ) {
            if (state.loadFailed) {
                Column(
                    modifier = Modifier.padding(horizontal = 32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Text(
                        text = stringResource(R.string.load_failed_message),
                        color = MaterialTheme.colorScheme.onBackground,
                        fontSize = 16.sp,
                        textAlign = TextAlign.Center,
                    )
                    Button(onClick = { viewModel.refresh(userInitiated = true) }) {
                        Text(stringResource(R.string.action_retry))
                    }
                }
            } else {
                val loadingDescription = stringResource(R.string.cd_loading)
                CircularProgressIndicator(
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.semantics { contentDescription = loadingDescription },
                )
            }
        }
        return
    }

    val currentNav = NavItems.first { it.destination == state.selectedTab }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        val useRail = maxWidth >= 600.dp
        val largeText = LocalDensity.current.fontScale >= 1.5f
        // Four columns only where the content column reaches its 840 dp cap (the rail takes the rest of the width): at
        // 720 dp the cards are too narrow for a word such as «Повышенное» in Russian, so that width gets two.
        val metricColumns = when {
            maxWidth >= 840.dp -> if (largeText) 2 else 4
            largeText -> 1
            else -> 2
        }

        // The header is its own slot: PageAboveSnackbar keeps it whole and gives the page, not the header, the space a
        // snackbar takes on a short window. On such a window (a phone turned sideways) the header is compact: no
        // wordmark and a smaller title, so the header and the longest message both fit at 200 % font.
        val compactHeader = maxHeight < 480.dp
        val header: @Composable () -> Unit = {
                // Header
                Row(
                    modifier = Modifier
                        .widthIn(max = 840.dp)
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = if (compactHeader) 6.dp else 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(Modifier.weight(1f)) {
                        if (!compactHeader) {
                            Text(
                                text = stringResource(R.string.brand_wordmark),
                                color = MaterialTheme.colorScheme.primary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Black,
                                letterSpacing = 3.sp,
                            )
                        }
                        Text(
                            text = stringResource(currentNav.headerRes),
                            color = MaterialTheme.colorScheme.onBackground,
                            fontSize = if (compactHeader) 20.sp else 27.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.semantics { heading() },
                        )
                    }
                    if (state.selectedTab != NavDestination.SETTINGS) {
                        IconButton(
                            onClick = { viewModel.selectTab(NavDestination.SETTINGS) },
                            modifier = Modifier.background(
                                MaterialTheme.colorScheme.surfaceContainer,
                                RoundedCornerShape(16.dp),
                            ),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Settings,
                                contentDescription = stringResource(R.string.cd_open_settings),
                                tint = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
        }

        val body: @Composable (Modifier) -> Unit = { contentModifier ->
            Column(
                modifier = contentModifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                    val pageHeight = maxHeight
                    when (state.selectedTab) {
                        NavDestination.OVERVIEW -> OverviewScreen(
                            state = state,
                            snapshot = currentSnapshot,
                            metricColumns = metricColumns,
                            pageHeight = pageHeight,
                            onRefresh = { viewModel.refresh(userInitiated = true) },
                            onOpenSettings = { viewModel.selectTab(NavDestination.SETTINGS) },
                            onDismissSetup = viewModel::dismissSetupCard,
                            scrollState = overviewScroll,
                        )
                        NavDestination.HISTORY -> HistoryScreen(
                            state = state,
                            snapshot = currentSnapshot,
                            onSelectMetric = viewModel::selectChartMetric,
                            onSelectDays = viewModel::selectChartDays,
                            onShowMoreSessions = viewModel::showMoreSessions,
                            onExportCsv = ::triggerCsvExport,
                            scrollState = historyScroll,
                        )
                        NavDestination.HEALTH -> HealthScreen(
                            state = state,
                            snapshot = currentSnapshot,
                            onOpenSettings = { viewModel.selectTab(NavDestination.SETTINGS) },
                            scrollState = healthScroll,
                        )
                        NavDestination.SETTINGS -> SettingsScreen(
                            state = state,
                            retentionDays = currentSnapshot.retentionDays,
                            onDesignInputChanged = viewModel::onDesignInputChanged,
                            onSaveDesign = viewModel::updateDesignCapacity,
                            onSelectMultiplier = viewModel::setCurrentMultiplier,
                            onToggleMonitoring = { enabled ->
                                if (enabled) {
                                    requestNotificationOrRun(monitorPermission) { viewModel.setMonitoring(true) }
                                } else {
                                    viewModel.setMonitoring(false)
                                }
                            },
                            onToggleBackground = viewModel::setBackgroundSampling,
                            onToggleChargeAlert = { enabled ->
                                if (enabled) {
                                    requestNotificationOrRun(chargeAlertPermission) { viewModel.setChargeAlertEnabled(true) }
                                } else {
                                    viewModel.setChargeAlertEnabled(false)
                                }
                            },
                            onPreviewChargeThreshold = viewModel::previewChargeAlertThreshold,
                            onCommitChargeThreshold = viewModel::commitChargeAlertThreshold,
                            onToggleTempAlert = { enabled ->
                                if (enabled) {
                                    requestNotificationOrRun(tempAlertPermission) { viewModel.setTempAlertEnabled(true) }
                                } else {
                                    viewModel.setTempAlertEnabled(false)
                                }
                            },
                            onPreviewTempThreshold = viewModel::previewTempAlertThreshold,
                            onCommitTempThreshold = viewModel::commitTempAlertThreshold,
                            onToggleLowAlert = { enabled ->
                                if (enabled) {
                                    requestNotificationOrRun(lowAlertPermission) { viewModel.setLowAlertEnabled(true) }
                                } else {
                                    viewModel.setLowAlertEnabled(false)
                                }
                            },
                            onPreviewLowThreshold = viewModel::previewLowAlertThreshold,
                            onCommitLowThreshold = viewModel::commitLowAlertThreshold,
                            onOpenNotificationSettings = ::openNotificationSettings,
                            onSelectTheme = viewModel::setThemeMode,
                            onSelectTemperatureUnit = viewModel::setTemperatureUnit,
                            onSelectRetention = viewModel::requestRetentionChange,
                            onExportCsv = ::triggerCsvExport,
                            onExportBackup = ::triggerBackupExport,
                            onExportSessionsCsv = ::triggerSessionsExport,
                            onImportBackup = { importLauncher.launch(arrayOf("*/*")) },
                            onCancelImportRead = viewModel::cancelImportRead,
                            onRequestClearHistory = viewModel::requestClearHistory,
                            scrollState = settingsScroll,
                        )
                    }
                }
            }
        }

        if (useRail) {
            Scaffold(
                containerColor = MaterialTheme.colorScheme.background,
                contentWindowInsets = WindowInsets.safeDrawing.only(
                    WindowInsetsSides.Top + WindowInsetsSides.Bottom + WindowInsetsSides.End,
                ),
            ) { innerPadding ->
                Row(modifier = Modifier.fillMaxSize()) {
                    VoltraNavigationRail(selected = state.selectedTab, onSelect = viewModel::selectTab)
                    PageAboveSnackbar(
                        hostState = snackbarHostState,
                        modifier = Modifier
                            .weight(1f)
                            .padding(innerPadding)
                            .consumeWindowInsets(innerPadding),
                        header = header,
                        page = body,
                    )
                }
            }
        } else {
            Scaffold(
                containerColor = MaterialTheme.colorScheme.background,
                contentWindowInsets = WindowInsets.safeDrawing,
                bottomBar = {
                    VoltraNavigationBar(selected = state.selectedTab, onSelect = viewModel::selectTab)
                },
            ) { innerPadding ->
                PageAboveSnackbar(
                    hostState = snackbarHostState,
                    modifier = Modifier
                        .padding(innerPadding)
                        .consumeWindowInsets(innerPadding),
                    header = header,
                    page = body,
                )
            }
        }
    }
}

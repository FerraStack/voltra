# Changelog

All notable changes to Voltra are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [1.2.0] - 2026-12-10

### Changed
- The app itself uses the Ember Glow colours of the launcher icon and widget: olive surfaces with a lime accent in the dark theme, pale olive with a darkened lime accent in the light theme, including the window background shown before the first frame and the colours of snackbars. Error, warning and the temperature, current and voltage chart colours are unchanged; layout and text are unchanged.
- The selected tab of the bottom bar and the side rail is marked by a filled icon and a bold label, not only by colour. To have a filled and an outlined drawing of each, Overview now shows a bolt in a circle and History a bar chart.
- The Health screen's count of qualifying charges counts the same charges as the capacity estimate: only those this phone recorded itself, not rows brought in by a backup import.
- Builds not signed with the release key install as `dev.voltra.debug` beside the release app and no longer replace it.

### Fixed
- A screen left at its very end came back slightly short of it when Android recreated it; it now returns to where it was left.
- Landscape at the largest font size: the Overview charge gauge can be seen whole.
- Screen readers meet each alert threshold slider once, with its name and value together.
- When stuck file providers hold every reader, a retry from one of them now says that no storage location can be opened yet, instead of suggesting another location.
- A picked file's stream is closed once, however many parts of the import would close it, and the close is counted against the reader limit while it is inside the provider.
- A snackbar message takes its own space under the page instead of covering it, so the text below a long message (for example on Settings under "Monitoring") stays readable.
- On short windows the screen header stays whole instead of being cut off.

## [1.1.0] - 2026-12-08

### Added
- Local history backup and import for moving to a new phone without any cloud service: Settings → History & Data → Export backup / Import backup, through the Android file picker (no storage permission, no network; the pickers ask the system for on-device locations only, `EXTRA_LOCAL_ONLY`). The versioned plain-text format (`voltra-backup-YYYY-MM-DD.voltra`, with sample count and SHA-256 trailer) is documented in `docs/BACKUP_FORMAT.md`.
- Import is a merge, and only a merge: it validates the whole file (format, schema version, row ranges, truncation, checksum) before the history database is touched, shows the date range and the exact outcome (added, already present, skipped), and then adds what the file brings. It never deletes a stored sample. A restore is not always identical to the backup, even on a new phone with an empty history: an import keeps at most 19,999 samples, so one of a full 20,000-row backup is left out, and samples older than the retention limit at the time of the import are skipped (as are samples dated after it). Samples are matched by their complete row, so distinct readings in the same millisecond are never merged away; when the history is full the file's oldest samples are skipped; the stored order is kept so clock-rollback sessions stay split; `-0.0` and `0.0` temperatures are the same value.
- The import runs in a single SQLite transaction that re-plans against the live data and refuses a stale summary, so any failure leaves existing history and retention untouched. The consent is bound to SHA-256 digests of the exact rows added, every count shown and the dates the summary promises the history will cover (to the day). Backups from a newer Voltra (even with changed columns) are refused with a clear message.
- Retention is judged at exactly the boundary the recorder prunes by: a row from the file dated before the import time minus the retention days is skipped and counted in the preview, a row dated at or after it is kept. There is no exemption for old archives and no extra margin.
- An import fills at most 19,999 of the 20,000 history slots, so the recorder's next save never evicts a stored sample, and the recorder compares readings and measures its clock-jump guard against the last row the device recorded itself (history database versions 7 to 10, backup format unchanged), so an imported sample can neither hide a real battery transition nor cause pruning of older local history.
- Readings of different phones never form one session: a backup names the source of each reading (an optional `source_runs` header line that other readers ignore), so a history that already holds another phone's readings keeps the two phones apart after it is exported and merged on a third phone; a file without it (an older backup, or the 1.0.0 sample CSV, which cannot carry it) is read as one phone's readings. Capacity and health estimates, including the widget's, come only from the rows this device recorded, and the refresh after an import does not save a reading, so the history shown covers the dates the summary promised.
- Reading a picked file is bounded (20 s) and cancellable from Settings, does not wait for a provider to close a file after its verified trailer, and does not block background sampling or other history controls while it runs. A busy reader reports whether this provider or all providers are stuck.
- Sessions CSV export (`voltra-sessions-YYYY-MM-DD.csv`) for spreadsheets; the 1.0.0 sample CSV can also be imported (it has no integrity data, so a last row without a line ending is refused as cut short).
- Backups the app itself writes always read back: the reader accepts every value the recorder can persist, and the writer refuses to export a sample the reader could not restore.
- Settings: the theme and retention chips wrap instead of scrolling sideways (a long Russian label was cut off), and an import in progress shows a status line.

### Changed
- New Ember Glow launcher icon (a charge ring with a bolt), including the themed monochrome variant.
- The monitoring and charge-limit notifications use the Ember Glow mark (charge ring and bolt) as their status bar icon.
- The home-screen widget uses the Ember Glow colours: a deep olive card with lime and light-lime text, in both system themes. Layout and content are unchanged.
- System Back on Health, History or Settings returns to Overview instead of leaving the app, and each tab keeps its scroll position.
- A failed first battery reading shows an error with Retry instead of an endless spinner.
- In Settings, a whole switch row is tappable, and sliders and section headings are named for screen readers.
- The widget labels the health figure as an estimate ("Health ~94%").

### Fixed
- The home-screen widget no longer clips the battery level and details at small sizes, its picker preview shows the health estimate in full, and on Android 12+ a larger widget keeps temperature and health.
- Literal `%%` no longer appears in explanatory texts.
- Text cut off or pushed out of place with long Russian labels or large font sizes, chart labels off their grid lines, and an unavailable level shown as `−1%`.
- Low contrast of dark-theme borders and chips and of the light-theme temperature readout, and several English and Russian wording errors.

### Not included
- Password-based backup encryption is deferred; backups are plain text.

## [1.0.0] - 2026-11-21

### Added
- Full English (default) and Russian localization with Android 13+ per-app locale configuration (`locales_config.xml`).
- Dedicated grouped Settings screen (Battery & Calibration, Monitoring, Alerts, Appearance & Units, History & Data, About).
- Cohesive Dark, Light, and System Material 3 themes with dynamic edge-to-edge system bar styling.
- Celsius (°C) and Fahrenheit (°F) temperature display unit setting applied across screens, charts, notifications, and widget.
- Interactive `HistoryChart` with Y/X axis labels, touch/drag scrubbing readout, stable snapshot timestamp, and 24h / 7d / 30d range selector.
- Adaptive layout switching between `NavigationBar` (phones) and `NavigationRail` + 4-column metric grid (tablets/landscape).
- Pull-to-refresh on Overview and a dismissible first-run setup card.
- Adaptive 108dp launcher icon with monochrome themed variant and custom monochrome vector notification status icons.
- Charging-constraint `JobInfo` (`setRequiresCharging(true)`) alongside periodic 15-minute background sampling for Android 8+ reliability.
- Dated CSV export filenames (`voltra-history-YYYY-MM-DD.csv`) with empty-history guard and snackbar feedback.
- R8 code shrinking, resource shrinking, reproducible signing configuration, and automated GitHub Release workflow publishing signed APK, AAB, and `SHA256SUMS`.
- Expanded JVM unit test suite covering alert hysteresis, SQLite migrations v1–v6, clock forward-jump protection, and CSV export formatting.

### Changed
- Converted `HistoryStore` and `BatteryRepository` into process-wide singletons with SQLite WAL mode, `PRAGMA busy_timeout = 5000`, cached capacity/health estimation, and single-read snapshots.
- Refactored monolithic `MainActivity` into modular `ui`, `theme`, `components`, `screens`, and `VoltraViewModel` preserving state across configuration changes and running storage operations on `Dispatchers.IO`.
- Replaced hardcoded Russian domain strings with typed enums (`BatteryHealthStatus`, `PowerSource`, `CapacityExclusionReason`).
- Upgraded `BatteryWidget` with Android 12+ rounded corners, target cell sizing, preview layout, and localized formatting.

### Fixed
- Guarded history pruning against forward RTC clock jumps exceeding 365 days so historical samples are not wiped.
- Hardened `MonitorService` with `ServiceCompat.startForeground(..., FOREGROUND_SERVICE_TYPE_SPECIAL_USE)`, reactive `StateFlow<Boolean> isRunning`, immediate `ACTION_POWER_CONNECTED` / `ACTION_POWER_DISCONNECTED` handling, guarded receiver cleanup, and a dedicated `MonitorStopReceiver` so stale notifications after process death cannot crash.
- Set `android:exported="false"` on `BatterySampleJob` and added `fullBackupContent` rules matching `dataExtractionRules`.

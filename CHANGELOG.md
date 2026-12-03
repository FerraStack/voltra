# Changelog

All notable changes to Voltra are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Added
- Local history backup and import for moving to a new phone without any cloud service: Settings → History & Data → Export backup / Import backup, through the Android file picker (no storage permission, no network). The versioned plain-text format (`voltra-backup-YYYY-MM-DD.voltra`, with sample count and SHA-256 trailer) is documented in `docs/BACKUP_FORMAT.md`.
- Import validates the whole file (format, schema version, row ranges, truncation, checksum) before the history database is touched, shows the date range and the exact post-limit outcome of Merge and Replace (kept, already present, skipped, deleted), and offers Merge or Replace (with a second confirmation). Samples are matched by their complete row, so distinct readings in the same millisecond are never merged away, and a merge never deletes a stored sample (when the history is full the file's oldest samples are skipped), keeps the stored order so clock-rollback sessions stay split, and treats `-0.0` and `0.0` temperatures as the same value. The import runs in a single SQLite transaction that re-plans against the live data and refuses a stale summary (a Replace is bound to the exact rows it deletes) or a Replace that would store nothing, including an archive older than the retention window, so any failure leaves existing history and retention untouched; backups from a newer Voltra (even with changed columns) are refused with a clear message.
- An import fills at most 19,999 of the 20,000 history slots, so the recorder's next save never evicts a stored sample, and the recorder compares readings and measures its clock-jump guard against the last row the device recorded itself, so an imported sample can neither hide a real battery transition nor cause pruning of older local history. The Replace and Merge consent is bound to SHA-256 digests of the exact rows involved plus every count shown, and the dates the summary promises the history will cover (to the day), so history or time moving while the dialog is open is always refused and re-previewed. The first save after an import prunes by the retention decision the import took, so a row reported as restored cannot be removed by it. The import preview lists what Merge and what Replace would each not keep, with their own retention windows.
- Reading a picked file is bounded (20 s) and cancellable from Settings, does not wait for a provider to close a file after its verified trailer, and does not block background sampling or other history controls while it runs.
- Retention and the history size cap are applied inside the import transaction; rows dated in the future or within two minutes of the import are skipped so they cannot displace live samples, and background sampling keeps recording normally afterwards.
- Sessions CSV export (`voltra-sessions-YYYY-MM-DD.csv`) for spreadsheets; the 1.0.0 sample CSV can also be imported, merge-only, because it has no integrity data (a last row without a line ending is refused as cut short).
- Backup and import pickers ask the system for on-device locations only (`EXTRA_LOCAL_ONLY`).
- Backups the app itself writes always read back: the reader accepts every value the recorder can persist (any positive voltage, any reported temperature, any plug type), and the writer refuses to export a sample the reader could not restore.

- Merge marks the rows it adds and the recorder evicts those first when the history is full, so a Merge can no longer make an older local sample disappear earlier than it would have without it. A Replace judges the retention window two minutes past the import and is refused, deleting nothing, when none of the backup's samples would survive the save the app makes right after it. The import preview and the Replace confirmation show the dates each choice keeps and deletes, not only the file's range.
- Reading a picked backup checks the real end of the file (trailing data is refused regardless of how the provider delivers the bytes), closes the stream when the read is cancelled or times out (the cancellation signal reaches a provider only while it is still opening the file), and caps the blocked provider reads and closes that repeated cancelling can leave behind per provider and in total. A read refused because earlier reads of the same provider are still stuck says so, and files from other providers still import.
- Merge numbers the rows it adds by import generation and the recorder evicts the newest generation first at the cap, so rows an earlier Merge restored are never pushed out by a later one; the eviction lookup is indexed (history database version 8).
- A second import no longer cancels the retention protection of a first one that is still waiting for the recorder's next save (Merge then Merge, Replace then Merge, also across closing the app); a Replace's restored rows are no longer treated as rows this device recorded (they used to be able to suppress the new phone's first reading), tracked by a separate `local` column (history database version 9, backup format unchanged); capacity and health estimates, including the widget's, come only from the rows this device recorded; the refresh after an import no longer saves a reading, so the history shown covers the dates the summary promised; a busy reader reports whether this provider or all providers are stuck, and blocked closes are bounded per provider as well as in total.
- Settings: the theme and retention chips wrap instead of scrolling sideways (a long Russian label was cut off), and an import in progress shows a status line.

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

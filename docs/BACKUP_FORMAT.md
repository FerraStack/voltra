# Backup and import format

Voltra can move battery history to another phone without any cloud service. Everything is user-initiated, offline, and goes through Android's Storage Access Framework (the system file picker), so Voltra needs no storage permission and no network access.

The pickers are opened with `EXTRA_LOCAL_ONLY`, which asks the system to offer on-device locations only. That is a request to the picker, not something Voltra can enforce: if a cloud-backed document provider is chosen anyway (or an app lets you pick one), that provider, not Voltra, handles the file and may use the network. For a fully offline transfer pick a location on the phone (for example Downloads) and move the file with a cable or a local share.

Settings → History & Data offers:

| Action | File written | Purpose |
| --- | --- | --- |
| Export backup | `voltra-backup-YYYY-MM-DD.voltra` | Lossless history backup that Voltra can import again |
| Export history CSV | `voltra-history-YYYY-MM-DD.csv` | Samples for spreadsheets (unchanged since 1.0.0) |
| Export sessions CSV | `voltra-sessions-YYYY-MM-DD.csv` | Charge/discharge sessions for spreadsheets |
| Import backup | (reads a file) | Restore a `.voltra` backup, or a sample CSV exported by Voltra |

Backups are plain text, **not encrypted**. Anyone who can read the file can read the battery history in it. Password-based encryption is deferred (see "Not included").

## Backup file, format version 1

UTF-8 text, one record per line, `\n` line endings (`\r\n` is accepted when reading). There is no quoting because no field is free text.

```
#voltra-backup
#format_version=1
#schema_version=6
#app_version=1.0.0
#created_ms=1764720000000
#retention_days=30
#sample_count=2
timestamp_ms,level_percent,plugged,charging,charge_counter_uAh,temperature_c,device_interactive,plug_type,current_ua,voltage_mv
1764700000000,85,true,true,3400000,31.5,true,1,1500000,4210
1764700300000,86,true,true,,,,,,
#end sha256=<64 lowercase hex characters>
```

### Header lines

The first line must be exactly `#voltra-backup`. Then `#key=value` lines follow until the column header line. Unknown keys are ignored (they are hashed but never stored), so a later writer can add informational keys without a version bump. At most 32 header lines are accepted.

| Key | Required | Meaning |
| --- | --- | --- |
| `format_version` | yes | Layout of this file. `1` today. Files with a higher number are refused. |
| `schema_version` | yes | Version of Voltra's history database the data was exported from (`HistoryStore.SCHEMA_VERSION`, `6` today). Files with a higher number are refused; `6` is the oldest accepted. |
| `app_version` | no | Voltra version name, informational only. |
| `created_ms` | no | Export time, Unix milliseconds, informational only. |
| `retention_days` | yes | History retention setting at export: `7`, `30`, or `90`. |
| `sample_count` | yes | Number of sample rows that follow. Must match exactly. |

### Sample rows

The column header is exactly the header of the CSV export, and every row has exactly 10 comma-separated fields. An empty field means "unknown / sensor not available" (never zero).

| Column | Unit / type | Accepted values |
| --- | --- | --- |
| `timestamp_ms` | Unix epoch milliseconds, integer | any 64-bit integer (the recorder stores whatever the system clock said; dates in the future or too old are handled by the import rules below, not by refusing the file) |
| `level_percent` | percent, integer | `0`–`100` |
| `plugged` | boolean | `true` / `false` |
| `charging` | boolean | `true` / `false` |
| `charge_counter_uAh` | microampere-hours, integer | empty, or any 32-bit integer |
| `temperature_c` | degrees Celsius, decimal | empty, or any finite value (`-0.0` is read as `0.0`, as the database stores it) |
| `device_interactive` | boolean (screen interactive) | empty, `true`, `false` |
| `plug_type` | Android raw plug type bitmask, integer | empty, or any 32-bit integer |
| `current_ua` | microamperes as stored at measurement time, integer | empty, or any 32-bit integer |
| `voltage_mv` | millivolts, integer | empty, or `0`–`2147483647` |

These ranges accept every value the recorder can persist (it stores any positive voltage, any temperature the battery service reports, and so on), so a backup Voltra wrote always reads back. The writer checks each row against the reader before writing it; a stored sample that could not be read back makes the export fail with an error instead of producing a file that cannot be restored.

Rows are written in the database's insertion order (oldest first in practice), which is the order Voltra uses to split sessions.

### Trailer and integrity

The last line is `#end sha256=<hex>`. The digest is SHA-256 over the UTF-8 bytes of every preceding line (magic line, header lines, column header, rows), each followed by `\n`. A file with no trailer was cut short; a digest mismatch means the content changed after export. Both are refused. Nothing but blank lines may follow the trailer, and the reader checks that by reading to the real end of the file, so the verdict never depends on how a document provider chunks or paces the bytes. A provider that never ends the stream does not complete validation inside the read deadline (below), and the file is refused as stalled.

### Limits

Reading stops with an error when a file has more than 20,000 sample rows (the history cap), is longer than 8 Mi characters, has a line longer than 512 characters, has more than 32 header lines, or contains no samples at all (restoring an empty file would only erase history). The writer enforces the same rule: exporting an empty history, including one cleared after the file picker opened, writes nothing and reports that there is no history to export. Header values are kept only for the recognized keys. This keeps a wrong file (for example a photo) from being read into memory.

## Older and newer files

* **Newer than this app** (`format_version` or `schema_version` above what the installed Voltra supports): refused with a message asking the user to update Voltra. The version lines are judged as soon as they are read, before the column header (even a column line too long for the current limits), so a newer file whose columns changed still gets this message instead of a generic "damaged" error. Nothing is read further and the database is not opened for writing.
* **Older**: a reader maps the older layout to the current one. Today the only older input is the metadata-free **sample CSV** written by Voltra 1.0.0 (`voltra-history-*.csv`): its first line is the column header above and there are no `#` lines, no trailer, and no retention. It is imported as legacy format 0: samples only, the device's retention setting is kept. Because it has no count or checksum, a cut at a row boundary cannot be detected; a file whose last row has no line ending (that writer ends every row with `\n`) is refused as truncated, and a legacy file can **only be merged, never used to replace history**. When the database schema or this layout changes, the reader fills new columns with "unknown" for older files.

## Import behaviour

1. The whole file is read and validated in memory **before** the history database is opened for writing. The read is bounded (it gives up after 20 seconds without finishing, which includes a provider that never ends the stream after the last byte) and can be cancelled from Settings while it runs. What giving up (timeout or cancel) can and cannot do: while the provider is still *opening* the file, the cancellation signal given to the content resolver can interrupt it; once the file descriptor has been returned Android no longer forwards that signal, so a provider that stalls later is not told, and Voltra instead closes its end of the stream. Voltra cannot stop provider code that ignores both. Such a read keeps its slot until the provider lets go: at most two blocked reads (and two blocked closes) per provider, and four reads (and four closes) in total, can be left behind, so repeated cancelling cannot pile up threads. A further file from a provider that already has two stuck reads is refused at once with its own message ("earlier reads from this storage location are still waiting for an answer": pick the file from another location, try again later, or close and reopen Voltra) instead of being reported as this file timing out; files from other providers (for example the on-device storage) are read normally. When the four reads allowed in total are all stuck (for example two providers holding two each), a file from any other provider is refused as well, with a different message ("several storage locations are not answering"): picking another location cannot help until a stuck read ends, so it says to try again later or close and reopen Voltra. The read never touches the history, so a provider that stalls cannot block background sampling or damage anything, and abandoning it changes nothing. Any failure (not a backup, newer version, unsupported version, truncated, checksum mismatch, count mismatch, a row out of range, too large) stops here with a message and the existing history is untouched.
2. Voltra shows a summary: sample count, the date range of the file, and for each choice the exact outcome after all limits, with the dates of the samples that choice keeps (Merge: the dates it adds and the range the history covers afterwards; Replace, in the summary and again in its confirmation: the dates of the samples it deletes and of the backup samples it keeps): how many samples would be kept, how many are already on this device, how many are skipped (dated in the future, outside the retention window or leaving it within the next hour, over the size cap), and how many existing samples Replace would delete. Merge never deletes anything. Choices that would store nothing are not offered.
3. The user chooses **Merge** or **Replace** (Replace is not offered for a legacy CSV). Replace additionally requires a second explicit confirmation because it deletes the current history.
4. Everything the import changes happens in **one SQLite transaction**. The plan is computed again inside that transaction from the rows and retention actually stored at that moment. If the samples that would be kept or skipped or the retention setting differ from what the dialog showed (for example the retention setting changed, time moved a sample outside the window, or the collector filled the last free slot), nothing is written and the user is shown the new summary. The consent is bound to the exact rows: a SHA-256 over every column of the rows the import would store from the file, the counts shown (future-dated, outside retention, over the cap, already present) and the retention setting; for Replace also over the exact stored rows that would be deleted. A sample recorded while the confirmation was open invalidates a Replace, and rows swapping in or out of the window as time passes invalidates both. The summary also promises the dates the history will cover afterwards; that range is part of the consent, compared to the calendar day in the device's time zone (the unit the summary shows), so a sample the collector adds on the same day does not invalidate a Merge, but one that moves the promised first or last day (for example a summary left open across midnight) does, and the user is shown the new dates. A Replace that would keep zero samples is refused. Any error rolls the transaction back and leaves the previous history and retention setting as they were.

### Merge

The identity of a sample is its **complete row** (all ten columns), not its timestamp: the recorder can store two different readings in the same millisecond and both are real. An imported row is skipped only when an identical row is already stored, matched one for one (identical rows inside the file are matched against stored copies the same way), so importing the same backup twice adds nothing and no distinct reading is lost. A legacy CSV has the same ten columns and uses the same rule.

New rows are woven in by time, but the stored rows are **never reordered**: the existing insertion order, which Voltra uses to split sessions, is kept, so a clock rollback that already separates two sessions still separates them after a merge. The retention setting becomes the larger of the device's and the backup's, so a merge never shortens retention. **A merge never deletes or moves out a stored sample**, whether the file is a checksummed backup or an unverifiable legacy CSV: stored rows older than the window are left for the recorder to prune as usual, and when the cap leaves no room the *file's* oldest samples (by time, earlier position first on a tie) are the ones skipped, reported as "over the history size limit". Rows are compared in the form SQLite stores them: a temperature of `-0.0` is the same value as `0.0` (it is written and read as `0.0`), so re-importing a file never adds a second copy.

### Replace

All current samples are deleted and the backup's rows are stored exactly as in the file. The retention setting becomes the backup's value. Replace needs a checksummed backup; a legacy CSV carries no retention and no integrity data, so it is merge-only.

### After either mode

The normal limits are applied inside the same transaction, by the same code that produced the summary, so nothing is deleted before the user has seen what is refused: rows dated after the moment of the import are skipped and counted as future-dated (a row at or before that moment is valid, however recent: a backup exported a minute ago restores in full, because the recorder compares each reading with the last row the device recorded itself and an imported row can never make it drop one); rows that retention would not keep are refused and counted as outside the retention window: a row older than the window, and also a row that would be older than the window within **one hour** of the import (there is no exemption for old archives, and no protection for a row on the edge). The recorder prunes by its own clock on every save with the plain retention rule and holds nothing back for a first save, so a row the import reports as restored stays at least that hour however many readings are saved and however the app is closed and reopened in between, and afterwards ages out like any other row. A Replace that would keep none is refused with "nothing to restore", and nothing is deleted, instead of replacing history with data that would vanish. When the cap is exceeded the oldest samples of the file are skipped. The cap an import fills is **19,999** samples, one below the 20,000-sample history limit: the recorder evicts the oldest stored row when a save exceeds 20,000, and a save follows every import soon after, so one slot stays free and the import's own follow-up write can never push out a stored sample. Rows a Merge adds carry an import generation in the database (the `imported` column, database version 7, numbered from version 8: 0 for a row the device recorded or a Replace stored, n for the rows the n-th Merge added; the backup's own column layout, `schema_version` 6, is unchanged and the number is not exported). When ordinary recording later goes over the cap it evicts the newest generation first, oldest row first within it, and rows the device recorded itself (generation 0) last. So rows already on the device, whether recorded here or restored by an earlier Merge, always rank ahead of the rows the current Merge adds, and a Merge can never make a row that would have survived without it disappear earlier. The lookup is served by an index (`samples_evict`, database version 8), so a save at the cap does not scan or sort the table. A Replace stores the backup at generation 0 for eviction, like the device's own rows. Where a row came from is a separate column (`local`, database version 9): 1 for a row the device recorded itself, 0 for every row a file added, a Replace's rows included, and it is not exported. The recorder compares each reading, and measures its clock-jump guard (no retention pruning on a save more than 365 days after the previous one), against the last row the device recorded itself (`local` = 1), never against a row an import added or a Replace restored, so an imported sample can neither hide a real battery transition nor cause old local history to be pruned. Sessions never join readings of different sources: a session ends wherever the source changes between this device and an import (or between two imports), so an old phone's reading woven between two of this phone's is a session of its own, and no duration, drop or discharge rate is derived across them (the History screen, the screen-time estimates and the sessions CSV all use the same grouping; both phones' readings stay in the history and the charts). The derived capacity/health cache is invalidated. Capacity and health estimates (the Health screen and the widget) describe the battery in this phone, so they are computed from the rows this device recorded itself; imported sessions stay in the history, its charts and the sessions list, but never decide them, and a restored history leaves the health unknown until this phone has its own qualifying sessions. The refresh the app makes right after an import reads the battery without saving a reading, so the history shown covers exactly the dates the summary promised. Background sampling is not paused: a sample taken while an import runs waits for the database lock (5 s busy timeout) and is then recorded normally with a newer timestamp, so there are no duplicates.

## What is not in a backup

Only history samples and the retention setting are included. Design capacity, current multiplier, alert thresholds, theme, units, and background-sampling toggles describe the old phone or are personal preferences and are not exported. Nothing is exported to or imported from any online service.

## Sessions CSV

`voltra-sessions-YYYY-MM-DD.csv` is for spreadsheets only; Voltra does not import it. One row per session as shown on the History screen (gaps longer than 75 minutes, a change of power state or a change of source between this device and an import start a new session).

| Column | Unit / type |
| --- | --- |
| `start_ms`, `end_ms` | Unix epoch milliseconds of the first and last sample |
| `duration_min` | minutes between the first and last sample (one decimal) |
| `type` | `charging`, `plugged` (on power but not charging, for example full), or `discharging` |
| `start_level_percent`, `end_level_percent` | percent |
| `sample_count` | samples in the session |
| `peak_temperature_c` | °C, empty if unknown |
| `estimated_capacity_mah` | estimate from the charge counter, empty when the session does not qualify (same rules as the Health screen) |

## Not included (deferred)

* **Encryption.** Password-based encryption (for example PBKDF2 plus AES-GCM) is deferred to keep this change small and reviewable; the `format_version` field leaves room for an encrypted container later.
* Importing the sessions CSV and importing a raw `history.db` SQLite file. The text backup carries the same data with validation that is easier to make safe.

# Backup and import format

Voltra can move battery history to another phone without any cloud service. Everything is user-initiated, offline, and goes through Android's Storage Access Framework (the system file picker), so Voltra needs no storage permission and no network access.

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

The first line must be exactly `#voltra-backup`. Then `#key=value` lines follow until the column header line. Unknown keys are ignored, so a later writer can add informational keys without a version bump.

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
| `timestamp_ms` | Unix epoch milliseconds, integer | `1` to `4102444800000` (year 2100). This is the stable merge key. |
| `level_percent` | percent, integer | `0`–`100` |
| `plugged` | boolean | `true` / `false` |
| `charging` | boolean | `true` / `false` |
| `charge_counter_uAh` | microampere-hours, integer | empty, or `0`–`2147483647` |
| `temperature_c` | degrees Celsius, decimal | empty, or finite value `-50` to `150` |
| `device_interactive` | boolean (screen interactive) | empty, `true`, `false` |
| `plug_type` | Android raw plug type bitmask, integer | empty, or `0`–`255` |
| `current_ua` | microamperes as stored at measurement time, integer | empty, or any 32-bit integer |
| `voltage_mv` | millivolts, integer | empty, or `0`–`20000` |

Rows are written in the database's insertion order (oldest first in practice), which is the order Voltra uses to split sessions.

### Trailer and integrity

The last line is `#end sha256=<hex>`. The digest is SHA-256 over the UTF-8 bytes of every preceding line (magic line, header lines, column header, rows), each followed by `\n`. A file with no trailer was cut short; a digest mismatch means the content changed after export. Both are refused.

### Limits

Reading stops with an error when a file has more than 20,000 sample rows (the history cap), is longer than 8 Mi characters, has a line longer than 512 characters, or contains no samples at all (restoring an empty file would only erase history). This keeps a wrong file (for example a photo) from being read into memory.

## Older and newer files

* **Newer than this app** (`format_version` or `schema_version` above what the installed Voltra supports): refused with a message asking the user to update Voltra. Nothing is read further and the database is not opened for writing.
* **Older**: a reader maps the older layout to the current one. Today the only older input is the metadata-free **sample CSV** written by Voltra 1.0.0 (`voltra-history-*.csv`): its first line is the column header above and there are no `#` lines, no trailer, and no retention. It is imported as legacy format 0: samples only, the device's retention setting is kept, and a truncation at a line boundary cannot be detected (a cut inside a row is still rejected by row validation). When the database schema or this layout changes, the reader fills new columns with "unknown" for older files.

## Import behaviour

1. The whole file is read and validated in memory **before** the history database is opened for writing. Any failure (not a backup, newer version, unsupported version, truncated, checksum mismatch, count mismatch, a row out of range, too large) stops here with a message and the existing history is untouched.
2. Voltra shows a summary: sample count, date range, retention setting, how many samples are new on this device and how many already exist.
3. The user chooses **Merge** or **Replace**. Replace additionally requires a second explicit confirmation because it deletes the current history.
4. Everything the import changes happens in **one SQLite transaction**. Any error rolls the transaction back and leaves the previous history and retention setting as they were.

### Merge

The dedupe key is `timestamp_ms`: an imported row whose timestamp already exists on the device (or appears earlier in the same file) is skipped, so importing the same backup twice adds nothing. Remaining rows are combined with the existing rows and the history is stored in timestamp order, so charge/discharge sessions stay correct across the join. The retention setting becomes the larger of the device's and the backup's, so a merge never shortens retention.

### Replace

All current samples are deleted and the backup's rows are stored exactly as in the file (rows with equal timestamps are all kept). The retention setting becomes the backup's value. A legacy CSV carries no retention, so the device's setting is kept.

### After either mode

The normal limits are applied inside the same transaction: samples older than the retention window are pruned (skipped when the newest sample is more than 365 days old, the same clock-jump guard `HistoryStore.record` uses) and the 20,000-sample cap removes the oldest rows. The derived capacity/health cache is invalidated. Background sampling is not paused: a sample taken while an import runs waits for the database lock (5 s busy timeout) and is then recorded normally with a newer timestamp, so there are no duplicates.

## What is not in a backup

Only history samples and the retention setting are included. Design capacity, current multiplier, alert thresholds, theme, units, and background-sampling toggles describe the old phone or are personal preferences and are not exported. Nothing is exported to or imported from any online service.

## Sessions CSV

`voltra-sessions-YYYY-MM-DD.csv` is for spreadsheets only; Voltra does not import it. One row per session as shown on the History screen (gaps longer than 75 minutes or a change of power state start a new session).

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

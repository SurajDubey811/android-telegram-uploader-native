# Room SQLite Database Schema & State Transitions

Database file name: `native_uploader.db` (stored in app-private `context.noBackupFilesDir` / `filesDir` database directory so Android Auto Backup never copies active queue/session state inconsistently).  
Journal mode: `RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING` (`WAL`).  
Schema version: `1` (with exported schemas enabled in `:core:database/schemas/` for verified future migrations).

---

## 1. Tables & Indexes

### Table `upload_items`
Stores discovered SAF videos, staging state, deduplication hashes, retry telemetry, Telegram delivery confirmation, and failure diagnostics.

| Column | SQL Type | Constraints / Default | Purpose |
| --- | --- | --- | --- |
| `id` | `INTEGER` | `PRIMARY KEY AUTOINCREMENT` | Stable internal surrogate ID (also determines `staging/job_<id>/`) |
| `tree_uri` | `TEXT` | `NOT NULL` | Persisted SAF root tree URI string |
| `document_uri` | `TEXT` | `NOT NULL` | Direct SAF child `DocumentFile` URI |
| `relative_path` | `TEXT` | `NOT NULL` | Normalized relative path inside selected tree (e.g. `Action/clip 01.mp4`) |
| `file_name` | `TEXT` | `NOT NULL` | Display filename with extension |
| `mime_type` | `TEXT` | `NOT NULL` | MIME type returned by DocumentsContract or extension mapping |
| `size_bytes` | `INTEGER` | `NOT NULL` | Exact source byte length from SAF metadata |
| `last_modified_ms` | `INTEGER` | `NOT NULL` | Source document modification timestamp (epoch ms) |
| `metadata_fingerprint` | `TEXT` | `NOT NULL`, **UNIQUE INDEX** | `sha256("{treeAuthority}|{relativePath}|{sizeBytes}|{lastModifiedMs}")` |
| `content_hash` | `TEXT` | `NULL`, **INDEX** | Sampled or full SHA-256 hash (`fast:` / `sha256:`) computed during staging |
| `upload_marker` | `TEXT` | `NOT NULL`, **INDEX** | `[vid:<metadata_fingerprint.take(16)>]` appended to Telegram caption |
| `status` | `TEXT` | `NOT NULL`, **INDEX** | Enum: `PENDING`, `DOWNLOADING`, `UPLOADING`, `UPLOADED`, `FAILED`, `AMBIGUOUS` |
| `staged_file_path` | `TEXT` | `NULL` | App-private absolute path to verified staged copy (retained on `FAILED`/`AMBIGUOUS`) |
| `temp_cleaned` | `INTEGER` | `NOT NULL DEFAULT 0` | `1` once staged file & `job_<id>` cleanup verified after `UPLOADED` commit |
| `retry_count` | `INTEGER` | `NOT NULL DEFAULT 0` | Transient retry count (FloodWaits do NOT increment this counter) |
| `next_retry_at_ms` | `INTEGER` | `NULL` | Optional FloodWait / backoff resume timestamp |
| `target_channel_id` | `INTEGER` | `NULL` | TDLib chat ID targeted for this upload/reconciliation |
| `target_channel_label` | `TEXT` | `NULL` | Human-readable channel name or `@username` |
| `telegram_message_id` | `INTEGER` | `NULL` | Confirmed positive Telegram message ID |
| `caption_sent` | `TEXT` | `NULL` | Actual caption sent (truncated safely preserving `[vid:...]`) |
| `last_error_code` | `TEXT` | `NULL` | Classified error category (`FLOOD_WAIT`, `NETWORK_IO`, `FILE_TOO_LARGE`, `AMBIGUOUS_SEND`, etc.) |
| `last_error_message` | `TEXT` | `NULL` | Redacted error message |
| `source_missing` | `INTEGER` | `NOT NULL DEFAULT 0` | Flagged if SAF rescan detects file removed from device |
| `created_at_ms` | `INTEGER` | `NOT NULL` | First discovery timestamp |
| `updated_at_ms` | `INTEGER` | `NOT NULL` | Last state transition timestamp |
| `uploaded_at_ms` | `INTEGER` | `NULL` | Timestamp when Telegram delivery was confirmed |

### Table `upload_activity_events`
Append-only bounded diagnostic / user-facing activity stream shown on Dashboard & Settings logs.

| Column | SQL Type | Purpose |
| --- | --- | --- |
| `id` | `INTEGER PRIMARY KEY AUTOINCREMENT` | Chronological ordering |
| `upload_item_id` | `INTEGER NULL` | Foreign reference (nullable for job-level events like scan/pause/auth) |
| `event_type` | `TEXT NOT NULL` | `SCAN`, `STAGE_START`, `STAGE_DONE`, `UPLOAD_START`, `UPLOAD_CONFIRMED`, `AMBIGUOUS_MARKED`, `RECONCILED`, `FAILED`, `CLEANUP_WARNING`, `FLOOD_WAIT` |
| `message` | `TEXT NOT NULL` | Redacted concise description |
| `created_at_ms` | `INTEGER NOT NULL` | Event timestamp |

### Table `scan_roots`
Stores persisted SAF folder configurations + scan timestamps + file counts.

| Column | SQL Type | Purpose |
| --- | --- | --- |
| `tree_uri` | `TEXT PRIMARY KEY` | Persisted SAF URI string |
| `display_name` | `TEXT NOT NULL` | Folder name / hint (e.g. `Videos`) |
| `last_scanned_at_ms` | `INTEGER NULL` | Last scan completion time |
| `last_file_count` | `INTEGER NOT NULL DEFAULT 0` | Count from most recent scan |
| `is_active` | `INTEGER NOT NULL DEFAULT 1` | Whether actively targeted |

---

## 2. Validated Transition Rules (`UploadStateMachine`)

Allowed transitions enforced cleanly in domain logic & DAO transactions:

- `PENDING -> DOWNLOADING` (staging copy started)
- `PENDING -> UPLOADED` (matched already-existing channel marker or verified content deduplication without re-upload)
- `PENDING -> FAILED` (pre-flight permanent error, e.g., file missing in SAF or exceeds `2 GB / 4 GB` limit)
- `DOWNLOADING -> PENDING` (crash recovery cleanup or cooperative cancellation during SAF copy)
- `DOWNLOADING -> UPLOADING` (staging verified & size matched; `upload_marker` active)
- `DOWNLOADING -> FAILED` (SAF read failure, storage low, size mismatch)
- `UPLOADING -> UPLOADED` (**MUST commit before deleting staged file**)
- `UPLOADING -> AMBIGUOUS` (crash recovery, coroutine cancellation, connection drop/timeout/server uncertainty mid-send)
- `UPLOADING -> FAILED` (confirmed pre-send rejection e.g. `403 CHAT_WRITE_FORBIDDEN`, `400 VIDEO_TOO_LARGE` before ambiguous ambiguity)
- `FAILED -> PENDING` (manual Retry Failed or explicit user action; only allowed when status is `FAILED` and NOT `AMBIGUOUS`)
- `AMBIGUOUS -> UPLOADED` (channel history scan found `[vid:<16hex>]` OR user confirmed uploaded manually)
- `AMBIGUOUS -> PENDING` (**ONLY via explicit `Confirm Safe Requeue` after channel verification confirms absence** — NEVER via blind retry!)

All other transitions (such as `UPLOADED -> FAILED` or `AMBIGUOUS -> FAILED` losing ambiguous guard or cleanup failure rolling back `UPLOADED`) are explicitly rejected.

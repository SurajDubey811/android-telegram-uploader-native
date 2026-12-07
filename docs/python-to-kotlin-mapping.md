# Phase 1: Python Reference Audit & Python-to-Kotlin Architecture Mapping

Reference project audited (read-only): `/Users/suraj/Telethon`  
Target native Android project: `/Users/suraj/android-telegram-uploader-native`

---

## 1. End-to-End Subsystem Mapping

| # | Concern | Python Reference (`/Users/suraj/Telethon`) | Native Android Target (`android-telegram-uploader-native`) |
| --- | --- | --- | --- |
| 1 | **Video Discovery & Supported Extensions** | `app/config.py`: `DEFAULT_SUPPORTED_EXTENSIONS` (16 lowercase extensions: `.mp4`, `.mkv`, `.mov`, `.avi`, `.webm`, `.flv`, `.wmv`, `.m4v`, `.3gp`, `.ts`, `.mts`, `.m2ts`, `.mpg`, `.mpeg`, `.ogv`, `.vob`) | Identical 16-extension allowlist in `MediaFilter`, matched case-insensitively on display name or MIME fallback (`video/*` mapped safely when extension is valid), skipping dot-prefixed hidden entries unless explicitly selected |
| 2 | **Recursive Folder Traversal** | `app/adb_client.py`: `adb shell find` + symlink normalization + `stat` over USB/Wi-Fi ADB | Android Storage Access Framework (`ACTION_OPEN_DOCUMENT_TREE`), persisted via `takePersistableUriPermission(READ)`, iterative DFS via `DocumentsContract.queryChildDocuments` / `DocumentFile` maintaining `relativePath` and visited document-ID cycle protection |
| 3 | **Video Fingerprint Generation** | `app/db.py`: `compute_metadata_fingerprint()` = `sha256("{canonical_android_path}|{size_bytes}|{mtime_epoch}")` | `FingerprintGenerator`: `sha256("{treeAuthorityOrRoot}|{relativePath}|{sizeBytes}|{lastModifiedEpochMs}")` normalized consistently + persisted source URI & fast/full SHA-256 content hash (`ContentHasher`) |
| 4 | **SQLite Engine & State Machine** | `app/db.py`: SQLite WAL mode + `synchronous=FULL` + `busy_timeout=5000` + `RLock`; statuses `DISCOVERED`, `PENDING`, `DOWNLOADING`, `DOWNLOADED`, `UPLOADING`, `UPLOADED`, `FAILED` + `upload_ambiguous` / `upload_status` columns | Room SQLite (`native_uploader.db`) in WAL mode with explicit `UploadStatus` enum: `PENDING`, `DOWNLOADING` (SAF -> app-private staging), `UPLOADING`, `UPLOADED`, `FAILED`, `AMBIGUOUS` (making ambiguous first-class as required), plus `discoveryStatus` & staging metadata |
| 5 | **Legal State Transitions** | Guarded transitions in `app/db.py` (`upsert_discovered_video`, `mark_downloading`, `mark_downloaded`, `mark_uploading`, `mark_upload_ambiguous`, `mark_uploaded`, `reset_failed_for_retry`, `confirm_requeue`) | Explicit pure Kotlin `UploadStateMachine` validated before/inside Room `@Transaction` DAOs; `AMBIGUOUS -> PENDING` is blocked unless explicit user reconciliation (`ReconciliationDecision.CONFIRMED_MISSING_REQUEUE`) or verified channel marker absence |
| 6 | **Sequential Upload Pipeline** | `app/pipeline.py`: `UploadPipeline` processes 1 video at a time sequentially; never downloads the whole collection up front | `SequentialUploadEngine`: processes exactly 1 queued `UploadItem` end-to-end inside a coroutine-serialized Foreground Service job; never bulk-copies the folder |
| 7 | **Telegram Authentication** | `app/telegram_client.py`: Telethon `TelegramClient` (`api_id`, `api_hash`, phone, OTP, 2FA password, `.session` `0600`) | TDLib native client (`filesDir/tdlib/` database & files dir) + `TelegramAuthManager` driving `AuthorizationStateWaitTdlibParameters`, `WaitPhoneNumber`, `WaitCode`, `WaitPassword`, `Ready`, `Closed`; API credentials encrypted in `EncryptedSharedPreferences` (Keystore AES-256) |
| 8 | **Channel Resolution** | `app/telegram_client.py`: resolves `@username`, numeric channel ID (`-100...` or normalized), or exact unambiguous title | `ChannelResolver`: resolves numeric chat ID, `@username` via `searchPublicChat`, or subscribed supergroup/channel titles via `loadChats` + `searchChats`, returning ambiguity error if multiple titles match |
| 9 | **Permission Checks** | `app/telegram_client.py`: checks creator, admin `post_messages`, not left/banned, `default_banned_rights.send_messages` | `ChannelPermissionChecker`: inspects `Chat` + `Supergroup` + `ChatMemberStatus` (`Creator`, `Administrator.rights.canPostMessages`, or group `permissions.canSendVideos`), flagging read-only / non-member channels clearly before queue execution |
| 10 | **Upload Marker Generation** | `app/db.py` (`[vid:{fp[:16]}]`) & `app/telegram_client.py` (`build_video_caption`, `TELEGRAM_CAPTION_MAX_LEN = 1024`) | `CaptionMarkerFormatter`: generates `[vid:<first16HexOfFingerprint>]`, appends after `\n`, truncates filename while preserving file extension so full caption + marker is `<= 1024` UTF-16/codepoint chars |
| 11 | **Duplicate Detection** | 3-tier dedup: (a) DB metadata fingerprint `UPLOADED` check, (b) recent channel history scan (`limit=100`) for `[vid:...]`, (c) `find_uploaded_by_content_hash()` | Identical 3-tier dedup: (a) skip `UPLOADED` fingerprints, (b) scan latest 100 messages in target chat for `[vid:...]` via TDLib `getChatHistory`, (c) Room `contentHash` dedup across copies/renames (sampled fast SHA-256 `<= 1 MiB` full or `size + head/mid/tail 256 KiB`) |
| 12 | **Ambiguous Upload & Crash Recovery** | `app/pipeline.py` & `app/web/manager.py`: if send times out/disconnects/cancels mid-send, mark `UPLOADING` / `upload_ambiguous=1`; never blind-retry; next run checks Telegram history first and FAILS SAFELY if history check errors | First-class `AMBIGUOUS` status persisted immediately before sending (`UPLOADING`, `ambiguousMarker`) and on unknown send failure / cancellation / service kill recovery; recovery screen requires `Check Telegram Channel`, `Mark Uploaded Manually`, or explicit non-blind `Confirm Safe Re-queue` |
| 13 | **Temporary Storage & Cleanup Invariant** | `app/temp_storage.py` & `app/pipeline.py`: `job_<id>/` isolation, `.part` atomic transfer + exact size match, **commit `UPLOADED` in SQLite strictly before deleting temp file** | `StagingStorageManager` using `cacheDir/staging/job_<id>/` atomic `.part` copy from SAF `ContentResolver.openInputStream(uri)` + exact byte count check -> rename to staged file; Room `markUploaded` commits BEFORE `deleteStagedFile`; retained on `FAILED`/`AMBIGUOUS`; cleanup failure keeps `UPLOADED` |
| 14 | **Retry & FloodWait Classifier** | `app/retry.py`: `RetryPolicy(maxRetries=5, baseDelay=2s, maxDelay=120s, jitter=0.2, maxFloodWaits=8, maxFloodWaitSeconds=3600)` | Pure Kotlin `ErrorClassifier` & `BackoffRetryPolicy`: permanent auth/permission/size/file-missing errors fail fast; `FLOOD_WAIT_X` sleeps `(X + 1)` seconds without decrementing transient attempts; transient errors exponentially backoff with jitter; unknown send timeouts transition to `AMBIGUOUS` |
| 15 | **File Size Limits** | `STANDARD_MAX_UPLOAD_BYTES = 2_097_152_000` (2,000 MiB), `PREMIUM_MAX_UPLOAD_BYTES = 4_194_304_000` (4,000 MiB) | Identical constants in `TelegramLimits`, dynamically informed by TDLib `OptionValueBoolean("is_premium")` (with manual override in Settings), validated upfront before SAF staging |
| 16 | **Progress Tracking & Streaming** | `app/progress.py`: throttled stage events, byte speed, ETA | `UploadProgressTracker` exposing immutable `StateFlow<UploadProgressSnapshot>` + throttled `Flow` updates (byte progress from TDLib `UpdateFile`, speed EMA, ETA, item & overall batch totals) |
| 17 | **Pause / Resume / Stop / Restart Recovery** | `PipelineControl`: cooperative pause between items, graceful stop; `reset_interrupted_download_to_pending()` on crash | Cooperative `EngineController` (`pauseAfterCurrent`, `pauseOrStopNow`, `resume`) + startup recovery pass: stale `DOWNLOADING` -> `PENDING` + orphan cleanup; stale `UPLOADING` -> `AMBIGUOUS` (never auto-retried blindly!) |
| 18 | **Background Execution** | Mac `asyncio` CLI / FastAPI background task + single-job lock | Android `UploadForegroundService` (`foregroundServiceType="dataSync"`) with `NotificationCompat` actions (`Pause`/`Resume`/`Stop`), partial WakeLock/Wi-Fi lock, `Mutex` single-runner guarantee, plus `WorkManager` `RecoveryWorker` on network/charging reconnect |
| 19 | **Dry-Run & Scan Preview** | `dry_run()` read-only classification (`already_uploaded`, `pending`, `oversized`, `would_upload`) | Non-mutating `DryRunUseCase` reporting counts & byte estimates for selected SAF tree without copying or sending |
| 20 | **Security & Log Redaction** | `logging_config.py`: `SecretRedactingFilter` scrubs API hash, OTP, password, tokens | `RedactingLogger` scrubbing API ID/hash/phone/OTP/2FA/tokens in Logcat + rotating in-app diagnostic file; UI displays masked phone/channel only; SAF source files opened strictly read-only |

---

## 2. Room State Machine Specification

```text
  [Discovery] ──▶ PENDING
                    │
        (stage copy starts)
                    ▼
               DOWNLOADING ──(size mismatch / IO fail)──▶ FAILED ──(user Retry FAILED only)──▶ PENDING
                    │                                                                            ▲
      (staged copy verified, send begins)                                                        │
                    ▼                                                                            │
                UPLOADING ──(msg_id confirmed + DB commit BEFORE delete)──▶ UPLOADED             │
                    │                                                                            │
   (timeout / IO drop / cancel / crash / ambiguous RPC)                                          │
                    ▼                                                                            │
                AMBIGUOUS ──(Channel marker found via Verify)──▶ UPLOADED                        │
                    │                                                                            │
                    └──(User Verified Missing & Confirmed Requeue)───────────────────────────────┘
```

### Critical Crash Recovery Rules on App / Service Startup
1. Any record found in `DOWNLOADING`: staging did not finish sending -> reset to `PENDING`, delete partial `.part` file.
2. Any record found in `UPLOADING`: send call had started before crash/kill -> **MUST transition to `AMBIGUOUS`** (with diagnostic message noting interrupted active upload), NEVER directly to `PENDING`.
3. `FAILED` records keep `retryCount` & `lastError`; only non-ambiguous `FAILED` rows can be bulk-retried.
4. `UPLOADED` records are terminal unless the user explicitly resets history or clears DB; staged temporary files are deleted strictly *after* `UPLOADED` commits.

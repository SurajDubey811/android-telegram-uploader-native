# Native Android Application Architecture

## 1. Architecture Pattern & Layering

Clean Architecture + UDF MVVM built on Kotlin Multi-Module Gradle organization:

```text
:app                        ──▶ Application DI root, MainActivity, NavHost, Service bindings, WorkManager setup
 ├── :feature:dashboard     ──▶ Summary cards, active upload card, speed/ETA, Start/Pause/Resume/Stop, recent events
 ├── :feature:library       ──▶ SAF folder picker, recursive scan summary, search/filter scanned videos, dry-run trigger
 ├── :feature:queue         ──▶ Queued/active upload list, single-item priority inspection, retry-failed trigger
 ├── :feature:history       ──▶ Upload history table, status filters (UPLOADED/FAILED/AMBIGUOUS), details sheet
 ├── :feature:recovery      ──▶ Ambiguous & Interrupted recovery UI (Check Channel / Mark Uploaded / Confirmed Requeue)
 ├── :feature:authentication──▶ API ID/Hash setup, Phone -> OTP -> 2FA flow, channel resolution & permission verifier
 └── :feature:settings      ──▶ Retry policy, Wi-Fi/charging constraints, Premium 4GB toggle, staging cap, logs/diagnostics

 ├── :domain:model          ──▶ Pure Kotlin domain models, UploadStatus enum, UploadStateMachine, FileSizePolicy
 ├── :domain:upload         ──▶ SequentialUploadEngine, ErrorClassifier, BackoffRetryPolicy, CaptionMarkerFormatter
 └── :domain:usecase        ──▶ ScanFolderUseCase, DryRunUseCase, ReconcileAmbiguousUseCase, EngineControlUseCase

 ├── :data:repository       ──▶ UploadRepository, SettingsRepository, AuthRepository, LogRepository
 ├── :data:media            ──▶ SafVideoScanner, FingerprintGenerator, ContentHasher, StagingStorageManager, VideoMetadataReader
 └── :data:telegram         ──▶ TdGateway interface, TdLibSession (core:0.1.4), TelegramChannelResolver, PermissionChecker

 └── :core:{common,database,network,storage}
       ├── :core:common     ──▶ AppDispatchers, Clock, RedactingLogger, CoroutineResult utilities
       ├── :core:database   ──▶ Room UploadDatabase (WAL), UploadItemEntity, UploadHistoryEventEntity, UploadDao
       ├── :core:network    ──▶ ConnectivityMonitor (Wi-Fi / Metered / Offline Flow via ConnectivityManager)
       └── :core:storage    ──▶ EncryptedPreferences CredentialStore (Android Keystore AES-256), staging path helpers
```

---

## 2. Threading, Concurrency & Execution Safety

1. **Single Active Upload Guarantee**:
   `SequentialUploadEngine` guards execution with a coroutine `Mutex` inside an application-scoped singleton coordinator (`UploadCoordinator`) driven by `UploadForegroundService`. Concurrent Start requests return `AlreadyRunning` instead of spawning parallel pipelines.
2. **Strict Sequential Per-Video Pipeline**:
   For each queued `PENDING` / retryable item (one at a time):
   - Re-verify channel write permission once per run (and on auth/channel change).
   - Check file size limit (`2000 MiB` standard / `4000 MiB` Premium) BEFORE copying from SAF.
   - If status was `AMBIGUOUS` or interrupted `UPLOADING`, execute mandatory Telegram history check for `[vid:<16hex>]` (`limit = 100`):
     - If found: commit `UPLOADED` with found server message ID -> cleanup staged file if present -> continue.
     - If history fetch fails: transition/remain `AMBIGUOUS` or fail safely; **never blind-upload**.
   - Stage copy from read-only SAF `Uri` into `cacheDir/staging/job_<id>/<sanitizedName>.part`, streaming content SHA-256 during copy or verification, validate copied byte length == source byte length, promote atomically to final staged file path, update Room `tempStagedPath`.
   - Check `contentHash` against previously `UPLOADED` records for cross-filename deduplication (optional toggle enabled by default, mirroring Python reference).
   - Transition Room row to `UPLOADING` with precomputed `uploadMarker` BEFORE calling Telegram `sendVideo`.
   - Await Telegram server confirmation (`UpdateMessageSendSucceeded` or immediate non-pending `Message` with positive ID).
   - If upload throws ambiguous/network/timeout/cancellation error during send: mark `AMBIGUOUS` and retain staged file.
   - If confirmed: **inside `@Transaction` Room method, commit `UPLOADED`, `telegramMessageId`, `uploadedAtEpochMs`, and `lastError = null` STRICTLY BEFORE calling `StagingStorageManager.deleteStagedFile()`**.
   - Deletion failure after commit logs a warning / records `cleanupPending = true` without rolling back `UPLOADED`.
3. **Cooperative Pause & Graceful Stop**:
   - `Pause After Current` completes the active upload commit+cleanup cleanly and stops cleanly before the next file.
   - `Stop Now` cancels active coroutine; if cancelled during `DOWNLOADING` (SAF copy), `.part` is cleaned and status reverts to `PENDING`; if cancelled during `UPLOADING`, item is conservatively recorded `AMBIGUOUS` and staged file is preserved!
4. **Foreground Service + WorkManager Durability**:
   - `UploadForegroundService` runs `foregroundServiceType="dataSync"` (`API 26–35` compliant, Android 14+ `<uses-permission android:name="android.permission.FOREGROUND_SERVICE_DATA_SYNC"/>`).
   - Holds `PowerManager.PARTIAL_WAKE_LOCK` + optional `WifiManager.WifiLock` cleanly in `try/finally`.
   - `RecoveryWorker` (`WorkManager`) handles startup/network-restored deferred resume safely when auto-resume is enabled in Settings and no service is running, performing crash recovery first (`DOWNLOADING -> PENDING`, `UPLOADING -> AMBIGUOUS`).

---

## 3. Security & Privacy Architecture

- **Zero Hardcoded Secrets**: No Telegram `api_id`, `api_hash`, phone, OTP, or password anywhere in code, Gradle configs, resources, or APK assets.
- **Encrypted Credential Storage**: `api_id` and `api_hash` encrypted via `EncryptedSharedPreferences` backed by Android Keystore (`AES256_GCM` / `AES256_SIV`), falling back gracefully in instrumentation/Robolectric tests via injectable `CredentialStore`.
- **TDLib Session Isolation**: Stored exclusively inside `context.filesDir/tdlib/` (never shared external storage or `/sdcard`).
- **Log Redaction**: `RedactingLogger` maintains registered runtime secret values plus regex patterns (`api_hash`, 5–6 digit auth codes following auth prompts, phone numbers, 2FA password keys) and strips secrets from both message strings and exception stack traces before writing to Logcat or internal diagnostic buffers.
- **SAF Read-Only Guarantee**: All SAF operations only request read permission (`Intent.FLAG_GRANT_READ_URI_PERMISSION`) and never open `'w'`/`'rw'` descriptors or call `delete()` / `renameTo()` on source files.

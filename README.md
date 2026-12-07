# Native Android Telegram Video Uploader (`android-telegram-uploader-native`)

Native Kotlin + Jetpack Compose + Material 3 + TDLib + Room + WorkManager Android application that recursively discovers videos in user-selected folders via Android Storage Access Framework (SAF) and reliably uploads them one at a time to a Telegram channel using your personal Telegram account.

Built in strict isolation from the running Python/Web uploader (`/Users/suraj/Telethon`).

---

## Architecture & Module Structure

- `:app` — Application DI (`Hilt`), Navigation Shell (`ModalNavigationDrawer` + `NavigationBar`), `UploadForegroundService` (`foregroundServiceType="dataSync"`), `RecoveryWorker` (`WorkManager`)
- `:core:common` — Dispatchers, `Clock`, byte/speed/ETA formatting, secret-redacting logger & ring buffer
- `:core:database` — Room SQLite WAL DB (`native_uploader.db`) with exported schemas and atomic `@Transaction` state transitions
- `:core:storage` — `EncryptedCredentialStore` (`EncryptedSharedPreferences` + Android Keystore AES-256), `SettingsStorage` (DataStore), private staging directory management, rotating diagnostic file logs
- `:core:network` — `ConnectivityManager` unmetered Wi-Fi / online monitor
- `:core:ui` — Material 3 theme (light/dark/dynamic color), shared cards, status chips distinguishing `FAILED` vs `AMBIGUOUS`, confirmation dialogs
- `:domain:model` — Pure Kotlin models, explicit `UploadStateMachine`, 16-extension `MediaFilter`, `TelegramLimits` (2000 MiB standard / 4000 MiB Premium)
- `:domain:upload` — `SequentialUploadEngine`, `ReconcileAmbiguousEngine`, `ErrorClassifier`, `BackoffRetryPolicy`, `CaptionMarkerFormatter`
- `:domain:usecase` — `ScanFolderUseCase`, `DryRunUseCase`, `RetryFailedUseCase`, `ReconcileAmbiguousUseCase`, `UploadServiceController`
- `:data:media` — SAF recursive traversal (`DocumentsContract` + `DocumentFile` fallback), deterministic SHA-256 metadata fingerprint, sampled fast content hashing, atomic `.part` staged copy + verification
- `:data:telegram` — `io.github.tdlib-android:core:0.1.4` (`libtdjni.so` across `arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64` with verified 16KB ELF alignment), interactive OTP & 2FA auth, `@username`/numeric ID/title resolution, admin/creator post permission verification, two-phase `SendMessage` + `UpdateMessageSendSucceeded` confirmation
- `:data:repository` — Room-backed `UploadStoreGateway`, `UploadRepository`, `SettingsRepository`, `AuthRepository`, `LogRepository`
- `:feature:{dashboard,library,queue,history,recovery,authentication,settings}` — Independent Compose feature screens & ViewModels

---

## Core Reliability & Duplicate Prevention Guarantees

1. **Read-Only SAF Source Handling**: Original Android videos are never moved, modified, or deleted; only `FLAG_GRANT_READ_URI_PERMISSION` is persisted.
2. **Sequential 1-by-1 Processing**: Only one video is staged and uploaded at a time inside `SequentialUploadEngine`'s single-runner `Mutex`.
3. **Commit-Strictly-Before-Delete**: Room commits `UPLOADED` + `telegramMessageId` BEFORE deleting the app-private staged temporary copy (`staging/job_<id>/`).
4. **Quarantined Ambiguous Uploads**: Timeouts, disconnects, process kills, or user stop during `UPLOADING` transition/remain `AMBIGUOUS` with the staged file intact. Blind retry is rejected in both UI and DB (`IllegalStateTransitionException`).
5. **Channel History Marker Reconciliation**: Captions embed `[vid:<16-hex-fingerprint>]`. Recovery queries Telegram history (`GetChatHistory` + `SearchChatMessages`) before ever allowing requeue.
6. **FloodWait Compliance**: `FLOOD_WAIT_X` / `Too Many Requests: retry after X` errors sleep `(X + 1)` seconds cleanly without burning transient retry counts or wrongly marking ambiguous.
7. **Zero Bundled Secrets**: Telegram `api_id`, `api_hash`, phone, OTP, and 2FA passwords are entered on-device, encrypted with Android Keystore, and redacted from Logcat and rotating diagnostic log files.

---

## Building & Running Tests

Prerequisites verified on this macOS host:
- OpenJDK 17 (`/opt/homebrew/opt/openjdk@17`)
- Android SDK `platforms;android-35` & `build-tools;35.0.0` (`/Users/suraj/Library/Android/sdk`)

```bash
# Run full pure-Kotlin + Robolectric unit/integration/UI test suite
./gradlew testDebugUnitTest

# Compile Android instrumentation test suite
./gradlew compileDebugAndroidTestKotlin

# Build installable universal debug APK
./gradlew assembleDebug
# Output: app/build/outputs/apk/debug/app-debug.apk

# Build minified release APK (add release-keystore.properties in root to sign)
./gradlew assembleRelease
```

---

## Attribution

- Native Telegram Database Library (TDLib) packaged via `io.github.tdlib-android:core:0.1.4` under the **Boost Software License 1.0**.

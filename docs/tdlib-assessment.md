# Phase 3: TDLib Android Integration Assessment

## 1. Selected Library & Verified Artifact Metadata

Selected dependency: **`io.github.tdlib-android:core:0.1.4`** (Maven Central, Boost Software License 1.0), wrapped in our project-owned coroutine & StateFlow adapter (`TdLibSession` + `TdGateway` interface in `:data:telegram`).

### Verification Findings (Observed Directly from `core-0.1.4.aar` & Maven Central POM)

| Attribute | Verified Value | Notes |
| --- | --- | --- |
| Group / Artifact | `io.github.tdlib-android:core:0.1.4` | Verified on `repo1.maven.org`; latest release `2026-12-05` |
| License | Boost Software License 1.0 | Permissive commercial/open-source friendly |
| Native Binary Name | `libtdjni.so` | Bundled in `jni/<abi>/libtdjni.so` |
| Bundled Android ABIs | `arm64-v8a` (20.4 MB), `armeabi-v7a` (16.8 MB), `x86_64` (24.6 MB), `x86` (22.9 MB) | Supports physical ARM64/ARM32 hardware + Apple Silicon ARM64 & x86_64 emulators |
| 16 KB ELF Page Alignment | Verified `p_align == 16384` (`0x4000`) on all `PT_LOAD` segments in `arm64-v8a/libtdjni.so` | Android 15+ 16 KB page-size compliant |
| `minSdkVersion` | `26` (`Android 8.0`) declared in `core.aar` `AndroidManifest.xml` | App sets `minSdk = 26`, `compileSdk = 35`, `targetSdk = 35` |
| Consumer ProGuard | Bundles `-keep class org.drinkless.tdlib.** { *; }` | Prevents R8 stripping JNI callbacks |
| Kotlin Compatibility | Only transitive dependency is `kotlin-stdlib:2.0.21` | No Kotlin compiler metadata mismatch with Kotlin `2.1.21` |

### Why Direct `core:0.1.4` Wrapper Instead of `ktx:0.1.4` or `dev.g000sha256:tdl-coroutines:18.0.0`?
1. `dev.g000sha256:tdl-coroutines:18.0.0` compiles against `kotlin-stdlib:2.3.21`, creating binary metadata version conflicts against standard KSP/Compose toolchains (`Kotlin 2.1.21`).
2. `io.github.tdlib-android:ktx:0.1.4` initializes `SetTdlibParameters` eagerly inside `init()` regardless of `AuthorizationStateWaitTdlibParameters`, logs async errors via unredacted `println()`, and only parses `FLOOD_WAIT_`, missing TDLib HTTP 429 `"Too Many Requests: retry after X"` forms.
3. Wrapping `org.drinkless.tdlib.Client` directly via `TdLibSession` inside `:data:telegram` retains all benefits of `core:0.1.4` while giving us:
   - Event-driven `SetTdlibParameters` triggered specifically when `AuthorizationStateWaitTdlibParameters` is emitted.
   - Secure credential supply (read dynamically from `CredentialStore`, never passed eagerly if unconfigured).
   - Secret-redacted structured logging via `RedactingLogger`.
   - Unified `TdGateway` interface so `UploadEngine`, `TelegramRepository`, auth, channel resolution, permission checks, upload progress, and history marker verification are 100% unit-testable with deterministic fakes on JVM without loading `libtdjni.so`.

---

## 2. Critical TDLib Operational Mechanics for Reliability

### A. Two-Phase `SendMessage` Confirmation (Crucial Difference vs Telethon)
In Python Telethon, `await client.send_file(...)` blocks until the server confirms message creation and returns the final `Message.id`.

In TDLib (verified from `TdApi$SendMessage`, `TdApi$Message`, `TdApi$UpdateMessageSendSucceeded`, `TdApi$UpdateMessageSendFailed`):
1. `client.send(TdApi.SendMessage(...))` returns immediately with a local **provisional `TdApi.Message`** whose `sendingState` is typically `TdApi.MessageSendingStatePending` and whose `id` is a temporary local ID (`oldMessageId`).
2. TDLib then streams file transfer progress via `TdApi.UpdateFile` matching `video.video.id` (`file.remote.uploadedSize` / `file.size`).
3. Only when Telegram's servers confirm message creation does TDLib emit `TdApi.UpdateMessageSendSucceeded(message, oldMessageId)` where `message.id` is the **confirmed permanent server message ID** (shifted by `1048576` bit encoding in TDLib, e.g., `serverMsgId = message.id shr 20`, stored both in raw TDLib `message.id` and human display ID if needed!).
4. If sending fails, TDLib emits `TdApi.UpdateMessageSendFailed(message, oldMessageId, error)`.

**Design Guarantee**: `TdLibTelegramGateway.uploadVideo(...)` MUST suspend until `UpdateMessageSendSucceeded` (or immediate non-pending `Message`) arrives. It must NEVER treat the initial `MessageSendingStatePending` return as confirmation, and Room `UPLOADED` commit happens only after confirmation.

### B. `InputMessageVideo` Verified Signature (`core:0.1.4`)
Modern TDLib builds pass `TdApi.InputVideo`:
- `InputMessageVideo(InputVideo, FormattedText caption, showCaptionAboveMedia, selfDestructType, hasSpoiler)`
- `InputVideo(InputFileLocal(stagedPath), InputThumbnail?, cover?, startTimestamp=0, addedStickerFileIds=intArrayOf(), duration, width, height, supportsStreaming=true)`
Width, height, and duration can be extracted cleanly from the staged file via `MediaMetadataRetriever` so Telegram streams videos properly with accurate aspect ratio and duration badges, and fallback gracefully to `0` if metadata extraction fails.

### C. File Database & Storage Implications
TDLib manages its own local DB in `filesDir/tdlib/` (`useFileDatabase = true`, `useChatInfoDatabase = true`, `useMessageDatabase = true`, `useSecretChats = false`). Because our app uploads from staged files via `InputFileLocal(stagedPath)` and deletes the staged file only *after* `UPLOADED` is committed in Room, TDLib does not duplicate multi-gigabyte outgoing files when uploading; after `UPLOADED` commits, we can also optionally call `DeleteFile(tdlibFileId)` or rely on staged file deletion without retaining large duplicates.

### D. Legal & Distributable Considerations
- `io.github.tdlib-android:core:0.1.4` native library: Boost Software License 1.0 (attribution notice included in app & `README.md`).
- APK size impact: Universal APK includes ~85 MB of 4 ABI `.so` libs; ABI splits (`arm64-v8a` ~20 MB, `armeabi-v7a` ~17 MB) or APK splits dramatically reduce distribution footprint while debug APK supports all emulators and physical devices out of the box.
- Trade-offs vs custom MTProto (Kotlin) or Bot API:
  - Telegram Bot API has a strict 50 MB upload cap (unusable for large phone videos) and cannot upload via personal user account.
  - Pure Kotlin MTProto implementations lack mature, maintained 2025/2026 Android builds supporting 4 GiB uploads, 2FA SRP, DC migrations, and file-part recovery cleanly.
  - TDLib is Telegram's own official C++ MTProto engine, actively supporting 2 GiB standard / 4 GiB Premium user uploads, OTP + SRP 2FA, persistent auth sessions, channel lookup, admin permission checks, and chat history inspection.

# Physical Android Device Verification Checklist

Automated JVM, Robolectric, Room, ViewModel, and Compose UI tests verify logic, persistence, SAF cursor traversal, staging invariants, TDLib state-machine behavior (with mocked transport), and UI controls. Live device hardware and live Telegram servers must be checked using a physical Android phone:

1. **APK Installation & Launch**
   - Install `app/build/outputs/apk/debug/app-debug.apk` on a physical ARM64 Android phone (`minSdk 26`+, Android 14/15/16 supported with 16KB page size alignment).
   - Verify no crash on startup; allow Notifications when prompted on Android 13+.
2. **Real SAF Permissions & Nested Folder Discovery**
   - Tap `Library -> Choose Folder` and select `Downloads/1DMP/Videos` (including subfolders containing spaces, brackets, and non-ASCII characters).
   - Reboot the phone or force-stop the app, reopen it, and confirm `Rescan` still reads the persisted SAF tree without re-prompting.
   - Verify source video files in `/storage/emulated/0/Downloads/1DMP/Videos` keep original timestamps and byte counts untouched throughout scanning & uploading.
3. **Live Telegram Personal Account Login (TDLib)**
   - Enter personal `api_id` & `api_hash` from `https://my.telegram.org` on the `Telegram` screen.
   - Verify Phone -> OTP -> 2FA Password flow succeeds cleanly against live TDLib servers and survives full app kill/restart (`AuthorizationStateReady`).
   - Verify `@username`, numeric channel ID (`-100...`), and exact title lookup plus Creator/Admin `Post Messages` permission check.
4. **End-to-End Video Streaming Upload**
   - Upload a small test `.mp4` / `.mkv` video via Foreground Service (`UploadForegroundService` `dataSync` notification).
   - Confirm video streams properly in Telegram mobile/desktop with accurate duration, aspect ratio, filename caption, and `[vid:<16hex>]` marker.
   - Confirm temporary file in app-private `files/staging/job_<id>/` disappears strictly after Telegram message ID commits in History.
   - Test a >2 GiB file to verify Standard vs Telegram Premium 4 GiB handling.
5. **Interruption, Recovery & Doze Behavior**
   - Toggle Airplane Mode mid-upload (during `Uploading`): verify upload moves to `AMBIGUOUS`, notification/UI alert surfaces Recovery, staged file remains on disk, and tapping `Check Telegram Channel` reconciles cleanly without posting duplicates.
   - Trigger `Pause After Current` cleanly between two videos and verify active file completes before pausing.
   - Lock screen / unplug USB during multi-file upload to confirm `PARTIAL_WAKE_LOCK` + `WifiLock` keep `UploadForegroundService` active.

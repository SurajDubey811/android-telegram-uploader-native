# Workspace Isolation Verification

## Project Paths

- **Existing Python + Web Project (STRICTLY READ-ONLY)**:
  `/Users/suraj/Telethon`
- **New Native Android Project (Kotlin / Jetpack Compose)**:
  `/Users/suraj/android-telegram-uploader-native`

## Live Process Isolation Check

Verified active Python uploader process running independently in the existing workspace:

- `PID 33940` (`PPID 26671`, state `S+`, started `Mon Dec 7 11:17:02 2026`): `/Users/suraj/Telethon/.venv/bin/python /Users/suraj/Telethon/main.py dashboard`

No existing Python process, ADB session, Telegram session, SQLite database (`WAL`/`SHM`), `.env`, or temporary staging directory has been modified, paused, or stopped.

## Strict Isolation Boundaries

| Boundary | Existing Python Project (`/Users/suraj/Telethon`) | New Native Android Project (`/Users/suraj/android-telegram-uploader-native`) |
| --- | --- | --- |
| Source Code | Python (`app/`, `frontend/`, `tests/`) — read-only | Kotlin multi-module Android project |
| Version Control | Existing repository (`Telethon`) | Independent Git repository (`main` branch initialized separately) |
| Build & Dependencies | `.venv/`, `requirements.txt`, `package.json` | Independent Gradle + `gradle/libs.versions.toml` + `.gradle/` cache |
| Android Identity | Host ADB orchestrator | Dedicated application ID `com.suraj.telethonuploader` (`.debug` suffix optional) |
| Database | Host SQLite (`uploader.db` + `-wal`/`-shm`) | On-device Room SQLite DB `native_uploader.db` in app-private `noBackupFilesDir` / `filesDir` |
| Telegram Session | Host Telethon `.session` | On-device TDLib database directory `filesDir/tdlib/` (fresh login required) |
| Credentials | Host `.env` + Telethon session | On-device Android Keystore + `EncryptedSharedPreferences` (zero hardcoded secrets) |
| Media Staging | Host Mac temp dir | On-device app-private `cacheDir/staging/job_<id>/` |
| Logs | Host log directory | On-device `Logcat` + redacted rotating diagnostic ring buffer in `filesDir/logs/` |
| ADB / USB / Wi-Fi | Unchanged (Android app runs on-device via SAF, no ADB needed) | Does not invoke or alter host ADB connections |

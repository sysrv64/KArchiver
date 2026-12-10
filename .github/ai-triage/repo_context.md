# Repository context

## About the project

- **Name:** KArchiver
- **One-line description:** An Android file manager with a built-in archive
  tool: browse storage, and create, browse, extract and edit archives.
- **Audience:** Android end users who manage files and archives on phones,
  tablets, Android Desktop / Googlebook OS (HSUM), and Chromebooks, including
  power users who use Nightzuku, Shizuku, or root for restricted paths.
- **Links:** README — https://github.com/sysrv64/KArchiver/blob/main/README.md,
  Wiki — https://github.com/sysrv64/KArchiver/wiki

## Tech stack

- **Languages/versions:** Kotlin (Compose), Rust (core), Gradle/AGP, JDK 17.
- **Frameworks/libraries:** Jetpack Compose with Material 3 Expressive,
  Navigation Compose, DataStore, Room, Coil 3, kotlinx.serialization,
  coroutines, modular `karchiver-text` editor (`sysrv64/karchiver-tools`);
  Rust uses `zip`, `zesven`, `rars`, `tar`, `jni`.
- **Infrastructure:** GitHub Actions builds debug, androidTest, and release APKs
  on pushes to `main` and `dev` and runs instrumented tests on an emulator;
  release APKs are signed with a keystore held in repository secrets. The app
  targets Android 8.0+ (minSdk 26, targetSdk 37, compileSdk 37.2, Material 3 1.5.0, Compose BOM 2026.12.00).

## Repository structure

| Path | Purpose |
|---|---|
| `app/src/main/java/com/kerneldroid/karchiver/presentation/` | Compose UI: browser, archive explorer, drawer, settings, trash, recents, history. UI bugs go here. |
| `app/src/main/java/com/kerneldroid/karchiver/data/` | Repositories and platform glue: filesystem access, SAF, elevation (Nightzuku/Shizuku/root), archive service, trash, settings, logging. Data/IO/permission bugs go here. |
| `app/src/main/java/com/kerneldroid/karchiver/data/elevation/` | Root (persistent interactive shell), Nightzuku, and Shizuku (`IPrivilegedFS` v5, FD streaming, paginated listing, auto-rebind retry) engines. Bugs about `/data`, `/vendor`, system paths go here. |
| `app/src/main/java/com/kerneldroid/karchiver/data/MediaScanHelper.kt` | MediaStore scanner for extracted trees and created archives so external Files apps see them immediately. |
| `app/src/main/java/com/kerneldroid/karchiver/data/FileOpHistory.kt` | Bounded Undo / Redo stack for reversible browser file operations. |
| `rust/src/` | The archive core: `jni_bridge.rs` (JNI ABI), `backend/` (zip, 7z via `zesven`, tar, rar, single-stream), `io_util.rs` (path safety, limits), `content_search.rs`. Archive read/write bugs go here. |
| `rust/tests/` | Rust integration tests. |
| `app/src/test/` | JVM unit tests for pure Kotlin logic. |
| `app/src/androidTest/` | Android instrumented tests (Rust FUSE/archive tests, SAF/file workflows, UI & showcase screenshots). |
| `.github/workflows/build.yml` | CI: builds debug/release/androidTest APKs and runs AndroidTest on emulator. |
| `.github/workflows/emulator.yml` | Emulator verification (`real` / `static`) and UI screenshot capture into `screenshots/`. |
| `.github/workflows/project-sync.yml` | Automatically syncs issues and PRs to personal Kanban `AndroidProject` and applies `pr: *` labels. |
| `README.md`, [Wiki](https://github.com/sysrv64/KArchiver/wiki) | Feature list, architecture notes, and user documentation. |

## Conventions and code style

- No comments in code (a hard project rule in both Kotlin and Rust).
- All user-facing strings are in English.
- No emojis in code, commits, or UI.
- The app license is GPL-3.0-only; the Rust core is Apache-2.0.
- A bug fix should come with a test when the logic is testable without a device.

## What counts as a valid issue

- The bug reproduces on the latest build from `main` or the latest release.
- The report states the app version, the device and Android version, the
  storage setup (internal / SD card / SAF / All files access / Nightzuku / Shizuku / root),
  and clear reproduction steps.
- For crashes, freezes or wrong output, the report includes logcat lines or
  the saved log file (Settings -> About -> Save logs). A bug report without
  logs is normally `needs-info`, not `confirmed`.
- The claim points at a real behavior of this codebase, not at a fork or a
  different app.

## Known limitations (not bugs)

- Shell-backed Shizuku / Nightzuku runs as the `shell` user (UID 2000), so
  SELinux blocks `/data`, `/data/data` and other users' storage; root (or
  root-backed Nightzuku / Shizuku) is required for those. Issues reporting
  "Shizuku can't open /data" are expected behavior.
- Read-only partitions such as `/system` and `/vendor` cannot be written even
  as root without a remount or an overlay.
- In-place archive editing is not supported for RAR/CBR or single-stream formats
  (`.gz`, `.bz2`, `.xz`, `.zst`, `.lz4`).
- Thumbnails run as the app process, so files readable only through root,
  Nightzuku, or Shizuku show a type icon instead of a preview.
- Files opened from system paths are copied to the app cache first, so the
  normal viewer can display them.
- The debug APK is signed with a throwaway keystore per CI run, so a new debug
  build does not install over an older debug build; that is expected.

## What's out of scope

- Support for Android below 8.0 (minSdk 26).
- Windows or iOS builds.
- Features that require sending user data off the device; the app has no
  network access and does not upload anything.

## Issue and PR templates

This repository uses GitHub issue forms:
`.github/ISSUE_TEMPLATE/bug_report.yml` and
`.github/ISSUE_TEMPLATE/feature_request.yml`. The bot must react to the
template shape: verify the required fields are actually filled in, and when
they are missing, label the issue `needs-info` and ask for the specific
missing piece (version, reproduction steps, or logs) instead of guessing.

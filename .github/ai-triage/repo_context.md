# Repository context

## About the project

- **Name:** KArchiver
- **One-line description:** An offline Android file manager with a built-in
  archive tool: browse storage, and create, browse, extract, verify, search,
  and edit archives, plus a modular text/code/Markdown/LaTeX/JSON editor.
- **Audience:** Android end users on phones, tablets, Android Desktop /
  HSUM, and Chromebooks, including power users using Nightzuku, Shizuku, or
  root for restricted paths.
- **Links:** README — https://github.com/sysrv64/KArchiver/blob/main/README.md,
  Wiki — https://github.com/sysrv64/KArchiver/wiki,
  Security policy — https://github.com/sysrv64/KArchiver/blob/main/SECURITY.md

## Tech stack

- **Languages / toolchains:**
  - Kotlin `2.4.21` (Jetpack Compose with Material 3 Expressive, Compose BOM `2026.12.00`)
  - Rust `1.100.1` (`rust/rust-toolchain.toml`, NDK `28.2.13676358`, `cargo-ndk`)
  - Gradle `9.9.3`, AGP `9.5.3`, KSP `2.3.15`
  - CI runs on JDK `21` (compiling with JVM target `17`)
- **Android libraries / targets:**
  - `minSdk 26` (Android 8.0+), `targetSdk 37`, `compileSdk 37.2`
  - Navigation Compose, DataStore Preferences (`ReplaceFileCorruptionHandler`),
    Room, Coil 3, Coroutines, Nightzuku API/provider, Shizuku v13
  - Modular editor submodule: `karchiver-tools/karchiver-text` (`sysrv64/karchiver-tools`)
- **Rust core crates (`rust/Cargo.toml`):**
  - `zip`, `zesven` (7z), `rars` (RAR), `tar`, `flate2`, `bzip2`, `zstd`,
    `lzma-rust2`, `ppmd-rust`, `lz4_flex`, `brotli-decompressor`, `walkdir`,
    `crc32fast`, `twox-hash`, `serde`/`serde_json`, `jni`
- **Security & quality tooling:**
  - Offline-only app (no `android.permission.INTERNET` in app or tool manifests)
  - `cargo-deny` (`rust/deny.toml`), `zizmor` workflow audit, `dependency-review-action`
  - Coverage-guided native fuzzing (`tests/fuzz/run.py`, `rust/fuzz/`)
  - Isolated live-code emulator release gate (`tests/release_gate/run.py`)
- **CI workflows:**
  - `.github/workflows/build.yml` — Python tests, Rust `cargo-deny` / clippy / tests, native `.so` build (`arm64-v8a`, `x86_64`), JVM tests, Lint, debug/release/androidTest APKs, SLSA build provenance attestation, and emulator tests.
  - `.github/workflows/emulator.yml` — emulator verification (`real` / `static`) and UI screenshot capture into `screenshots/`.
  - `.github/workflows/fuzz.yml` — bounded coverage-guided native fuzzing campaigns (`smoke` / `release`).
  - `.github/workflows/security.yml` — SHA-pinned workflow audit (`zizmor`), PR dependency review, weekly read-only `cargo-deny` advisories check, and weekly action-update summary.
  - `.github/workflows/ai-triage.yml` — least-privilege AI triage (`contents: read`, `issues/pull-requests/discussions: write`; no `contents: write` or `actions: write`).
  - `.github/workflows/project-sync.yml` — syncs issues/PRs to `AndroidProject` and applies `pr: *` labels.

## Repository structure

| Path | Purpose |
|---|---|
| `app/src/main/java/com/kerneldroid/karchiver/presentation/` | Compose UI: browser, archive explorer, drawer, settings, trash, recents, history, snackbars, dialogs. |
| `app/src/main/java/com/kerneldroid/karchiver/presentation/browser/DualPaneLayout.kt`, `DualBrowserState.kt` | Dual Mode split/folded panes, isolated pane navigation, filters, seam resize, and edge folds. |
| `app/src/main/java/com/kerneldroid/karchiver/data/` | Repositories, SAF bridge, settings DataStore, archive inspection/editing, streaming preview JSON parser, `MediaScanHelper`, `FileOpHistory`. |
| `app/src/main/java/com/kerneldroid/karchiver/data/IncomingUriResolver.kt` | Incoming `content://` / `file://` resolution, protected app-data isolation, and `safeFileProviderUri`. |
| `app/src/main/java/com/kerneldroid/karchiver/data/lowspace/` | Molt low-space destructive extraction (Kotlin engine, partial WAL journal, recovery/quarantine, SAF/elevated access). |
| `app/src/main/java/com/kerneldroid/karchiver/data/search/SiftArchiveScanner.kt` | Sift bridge for bounded in-archive content search. |
| `app/src/main/java/com/kerneldroid/karchiver/data/elevation/` | Root, Nightzuku, and Shizuku engines; `PrivilegedFSService.kt` (`IPrivilegedFS` v13, caller-UID authorization on Binder methods). |
| `app/src/main/java/com/kerneldroid/karchiver/data/KArchiverTextBackend.kt` | Host backend connecting `:app` to `:karchiver-text` (local, SAF, elevated, and archive-entry documents; blocks own-provider URI bypasses). |
| `karchiver-tools/karchiver-text/` | Submodule: offline text/code/Markdown/LaTeX/JSON editor and viewer (`TextCodec`, `TextSessionStore`, `JsonTools`, `TextPreviewRenderer`, `KArchiverTextActivity`). |
| `rust/src/` | Native archive core: `jni_bridge.rs`, `io_util.rs` (path safety, symlink replacement, overwrite guard, limits), `content_search.rs`, `backend/` (zip, 7z, tar, rar, single-stream). |
| `rust/src/lowspace.rs` | Rust Molt low-space reclamation, split-volume reader, hole-punch compressed tar, dual-slot journal, SHA-256 verification. |
| `rust/src/sift/` | Rust Sift streaming archive content scanner and warm index. |
| `rust/tests/`, `rust/fuzz/` | Rust unit/integration tests (`hardening.rs`, `molt_hardening.rs`, `lowspace.rs`, `security.rs`, `sift_contract.rs`) and libFuzzer targets. |
| `app/src/test/`, `app/src/androidTest/` | JVM unit tests and Android instrumented tests (`ReleaseArchiveGateInstrumentedTest`, `DualLayoutInstrumentedTest`, `ExternalFileSheetInstrumentedTest`, `DialogStabilityInstrumentedTest`). |
| `tests/fuzz/`, `tests/release_gate/` | Host fuzzing runner and isolated live-device release gate runner. |

## Conventions and code style

- Use Conventional Commits (`type(scope): summary`), e.g. `fix(molt): ...`,
  `fix(core): ...`, `feat(settings): ...`, `ci(security): ...`, `docs(triage): ...`.
- Write concise comments only where they explain non-obvious invariants,
  security boundaries, or workarounds.
- Keep user-facing strings localized across all three locales (`values`,
  `values-ru`, `values-zh`) with matching keys and format specifiers.
- No emojis in code, commits, or UI.
- Default user-safety settings: `confirmDelete = true` and `copyPathQuotes = true`.
- App stays strictly offline (no `android.permission.INTERNET`).
- License: GPL-3.0-only for the Android app, Apache-2.0 for the Rust core.
- Bug fixes should include regression tests when testable without a device.

## What counts as a valid issue

- Reproduces on the latest build from `main`, `dev`, or the latest release.
- States the app version, device and Android version, storage setup
  (internal / SD card / SAF / All files access / Nightzuku / Shizuku / root),
  and clear reproduction steps.
- For crashes, freezes, or wrong output, includes logcat lines or the saved
  log file (`Settings -> About -> Save logs`). A runtime bug report without logs
  is normally `needs-info`, not `confirmed`.
- Points to real behavior in this codebase, not a fork or a different app.

## Known limitations (not bugs)

- **Molt destructive reclamation is by design:** Molt incrementally deletes or
  truncates source archive data/extents as verified files are written to fit in
  low free space. Reports complaining solely that Molt modifies/removes the
  source archive are expected behavior (`invalid`). Real WAL corruption,
  deadlock, wrong output, or premature pre-cut deletion IS a bug.
- **Security rejections are intentional:** 7z archives with `0x3F` disabled
  KDF bypass, path-traversal entries (`../`, absolute paths, Windows drive
  prefixes), escaping symlinks, self-overwriting extraction targets,
  zip/7z/tar/xz ratio/header/memory bombs, and own-`FileProvider` URI spoofing
  (`userId@authority`) are intentionally rejected.
- **Shell-backed Shizuku / Nightzuku (UID 2000):** SELinux blocks `/data`,
  `/data/data`, and other users' storage. Root (or root-backed elevation) is
  required for those paths.
- **Read-only partitions:** `/system` and `/vendor` cannot be written even as
  root without a remount or overlay.
- **Archive editing limits:** In-place editing is not supported for RAR/CBR
  or single-stream formats (`.gz`, `.bz2`, `.xz`, `.zst`, `.lz4`).
- **Thumbnails on elevated paths:** Thumbnails run in the app process, so
  files readable only via root/Nightzuku/Shizuku show a type icon.
- **System-path viewer copies:** Files opened from restricted paths are staged
  into private app cache first.
- **Editor document cap:** `karchiver-text` enforces `MAX_DOCUMENT_BYTES` to
  prevent OOM on huge files and keeps syntax highlighting bounded.
- **Throwaway CI debug keystore:** Debug APK builds from CI are signed with an
  ephemeral keystore per run and cannot upgrade over a previous debug build.

## What's out of scope

- Android below 8.0 (`minSdk 26`).
- Windows or iOS builds.
- Features requiring network access, telemetry, or cloud uploads.
- Automated dependency-bump PR bots (Renovate/Dependabot) — dependency checks
  run read-only via `.github/workflows/security.yml` to keep git history clean.

## Issue and PR templates

This repository uses GitHub issue forms
(`.github/ISSUE_TEMPLATE/bug_report.yml`,
`.github/ISSUE_TEMPLATE/feature_request.yml`), organization Issue Types (`Bug`,
`Feature`, `Task`, `Documentation`, `Question`, `Security`, `Chore`),
organization Issue Fields (`Priority`, `Area`, `Size`), and
`.github/PULL_REQUEST_TEMPLATE.md`. Verify required fields are actually filled
in; ask for the exact missing item instead of guessing.

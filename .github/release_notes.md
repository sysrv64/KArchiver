## What's New in v2026.12.1-beta (First Stable Beta)

> **Important Update — Recommended for All Users:** This release adopts CalVer versioning (`YYYY.MM.<build>`) and delivers critical archive security fixes (including a full 7z backend migration to `zesven 3.2` with `7zAES:19` key derivation), a major UI/UX overhaul with an integrated text editor, Googlebook OS / HSUM desktop support, and extensive reliability fixes across storage and elevation.

### Security & Archive Core (Rust)
- **7Z backend migrated to `zesven 3.2` (pure Rust):** Replaced `sevenz-rust2` with `zesven 3.2`, enforcing `7zAES:19` (524,288 SHA-256 KDF rounds) with fresh random 16-byte salt and IV values on both archive creation and in-place edits.
- **No silent KDF downgrade on edit:** Editing an encrypted `.7z` archive now inspects all content blocks and encrypted headers, automatically upgrading weak work factors (`< 19` or `0x3F`) to `7zAES:19`, preserving stronger work factors (`> 19`), and notifying the user via a snackbar when KDF strength is upgraded or preserved.
- **Dependency security & performance fixes:** Updated `tar` to `0.4.46` (CVE-2026-33055 / CVE-2026-33056), `zstd` to `0.14.5` (`zstd-safe 8.4.0`, `zstd-sys 2.2.0`), `serde_json` to `1.0.157`, `flate2` to `1.1.11` with `zlib-rs` + `runtime_detection` (restoring ARM64 CPU hardware acceleration), and aligned `lzma-rust2` with `zip 9.9.0`.
- **Hardened extraction & JNI bridge:** Migrated `jni_bridge` to safe `jni 0.22`, replaced `/proc/self/fd` with `BorrowedFd` dup, enforced RAR5/7z/TAR/ZIP zip-bomb, symlink, hardlink, and memory limits, and removed legacy JVM unzip fallbacks in favor of strict Rust-only extraction.

### Integrated Text Editor & Major UI/UX Improvements
- **Built-in `karchiver-text` editor:** Integrated the modular Material 3 Expressive text editor and viewer (`sysrv64/karchiver-tools`) with syntax highlighting, Markdown/JSON preview, BOM/encoding handling, find & replace, undo/redo, rounded swipe-to-dismiss snackbars, and direct in-memory save-back into editable archives.
- **Googlebook OS / Android 17 Desktop & HSUM support:** Added native desktop PC form-factor UX (right-click context menus, pointer hover, drag-and-drop, adaptive layouts) and full Headless System User Mode (HSUM) multi-user path normalization (`/storage/emulated/<userId>`, `/mnt/user/<userId>/...`, `/data/media/<userId>`).
- **UI polish & responsiveness:** Added an interactive live drawer guide, About settings/history reset, refined Recents/History/Trash ordering and filters, rounded top surfaces, swipeable snackbars, and eliminated MainActivity startup ANRs.

### Elevation, Storage & Reliability
- **Nightzuku & `IPrivilegedFS` v5:** Added native **Nightzuku** support (standard, stealth, and HSUM builds) alongside Shizuku with FD-backed streaming copy and transactional `PrivilegedFSService` operations.
- **Storage & service hardening:** Hardened SAF transactions, Trash scopes, foreground paste queueing and cancellation, `POST_NOTIFICATIONS` handling on Android 13+, and atomic cross-filesystem Undo/Redo.
- **Modernized toolchain & CI:** Upgraded to AGP 9.5.3, Kotlin 2.4.21, Gradle 9.9.3, and Rust 1.100.1, with automated `AndroidTest` emulator verification in CI.

### Verification
Verify the downloaded release APK with `SHA256SUMS.txt` and GitHub Build Provenance Attestation:
```bash
sha256sum -c SHA256SUMS.txt
gh attestation verify KArchiver-2026.12.1-beta-release.apk --repo sysrv64/KArchiver
```

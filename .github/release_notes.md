## What's New in v2026.12.3-beta

> **Important Beta Notice:** KArchiver is still under active development. Always keep a backup of sensitive or irreplaceable data before performing archive or file operations. The developer is not responsible for any data loss.

### Changes Since v2026.12.2-beta
- **Low-space extraction (Beta, off by default):** Added a 64-bit `LowSpaceZipEngine` directly inside the Extract dialog (enable under **Settings -> Archive settings -> Beta** on Android 9+). Supports single-volume **ZIP / ZIP64 / CBZ** (including subfolders, STORE/DEFLATE, Traditional ZipCrypto, and WinZip AE-1/AE-2 AES-128/192/256) and **uncompressed TAR** on the same storage volume, with verified batch tail truncation, resumable crash-recovery journaling, journal quarantine/restore, pre-truncation rollback (**Restore original archive**), `ArchiveService` foreground execution (`FOREGROUND_SERVICE_DATA_SYNC`), and cooperative Pause/Resume in **Processes**. Uses Rust `lowspaceRenameNoReplace` for atomic no-replace file publication.
- **Shizuku source descriptors (Android 11+):** Added pinned Shizuku UID 2000/0 read/write source descriptor handoff for regular, single-link ZIP/CBZ/TAR files under emulated `Android/data` or `Android/obb` extracting to a writable non-protected folder on the same volume. (Standalone `su` shell is not used for low-space writes.)
- **Space & low-space check (Android 8.1+):** Added **Space & low-space** inside the Extract dialog backed directly by `LowSpaceZipEngine.inspect()` (even when the Beta toggle is off), comparing normal vs. low-space requirements side by side with aligned tabular numbers, status banners, and compact refresh.
- **Current low-space scope:** Compressed TAR (`tar.gz`, `tar.bz2`, `tar.xz`, `tar.zst`), split/multi-volume archives, solid `7z`/`RAR`, and SAF `content://` provider sources remain on normal extraction (`SafLowSpaceArchiveAccess` and JNI `fallocate(FALLOC_FL_PUNCH_HOLE)` / JSON helpers exist in the codebase as internal plumbing and are not wired into the Extract dialog in this release).
- **One-time beta backup notice:** Added a first-launch beta disclaimer dialog matching the README warning.
- **Dialog & navigation polish:** Raised nested dialog card contrast (`surfaceContainerHighest`) across Extract, Compress, Checksums, and Space Check dialogs, unified Verify into a single dialog window to eliminate background dim flicker, and softened dialog and predictive-back transitions.
- **Text editing & browser improvements:** Merged upstream `karchiver-tools` external text editing (`#30`), added extensionless plain-text opening respecting the default text editor preference, hardened cached document imports, fixed drag-selection startup, added Share directly to the selection toolbar, and skipped the volume picker when only one volume is available.
- **Rust core & stability:** Hardened archive publishing, multi-volume ZIP handling, content search, and file transfer/undo/SAF operations.
- **Documentation & screenshots:** Synced README, CHANGELOG, and Wiki with actual code behavior and switched showcase screenshots to lossless WebP using brand logo blue (`#147EF9`).

### Verification
Verify the downloaded release APK with `SHA256SUMS.txt` and GitHub Build Provenance Attestation:
```bash
sha256sum -c SHA256SUMS.txt
gh attestation verify KArchiver-2026.12.3-beta-release.apk --repo sysrv64/KArchiver
```

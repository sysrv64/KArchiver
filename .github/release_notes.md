## What's New in v2026.12.3-beta

> **Important Beta Notice:** KArchiver is still under active development. Always keep a backup of sensitive or irreplaceable data before performing archive or file operations. The developer is not responsible for any data loss.

### Changes Since v2026.12.2-beta
- **Low-space extraction (Beta, off by default):** Replaced the legacy standalone activity with an integrated 64-bit `LowSpaceZipEngine` directly inside the Extract dialog (enable under **Settings -> Archive settings -> Beta**). Supports single-volume ZIP/ZIP64/CBZ (including subfolders, STORE/DEFLATE, ZipCrypto, and WinZip AE-1/AE-2 AES-128/192/256) and uncompressed TAR with verified batch tail truncation, resumable journaling, quarantine/rollback recovery, `ArchiveService` foreground execution, and cooperative Pause/Resume in **Processes**.
- **Privileged & SAF descriptors:** Added pinned Shizuku UID 2000/0 read/write source descriptors on Android 11+, seekable single-link SAF `content://` RW descriptor support, and `fallocate(FALLOC_FL_PUNCH_HOLE)` JNI exports. Compressed TAR (`tar.gz`, `tar.bz2`, `tar.xz`, `tar.zst`) and solid `7z`/`RAR` remain on normal extraction.
- **Check space parity & dialog UI polish:** Upgraded **Space & low-space** inside the Extract dialog to run `LowSpaceZipEngine.inspect()` directly (even when the Beta toggle is off) with aligned tabular metrics, status banners, and compact refresh. Raised nested dialog card contrast (`surfaceContainerHighest`) across Extract, Compress, Checksums, and Space Check dialogs, unified Verify into a single dialog window to eliminate background dim flicker, and softened dialog and predictive-back transitions.
- **One-time beta backup notice:** Added a first-launch beta disclaimer dialog matching the README warning.
- **Text editing & browser improvements:** Merged upstream `karchiver-tools` external text editing (`#30`), added extensionless plain-text opening respecting the default text editor preference, hardened cached document imports, fixed drag-selection startup, added Share directly to the selection toolbar, and skipped the volume picker when only one volume is available.
- **Rust core & stability:** Hardened archive publishing, multi-volume ZIP handling, content search, and file transfer/undo/SAF operations.
- **Documentation & screenshots:** Synced README, CHANGELOG, and Wiki with actual behavior, removed obsolete `dev.samy.downloads` and `tests/bridge`, modularized low-space extract UI, and switched showcase screenshots to lossless WebP using brand logo blue (`#147EF9`).

### Verification
Verify the downloaded release APK with `SHA256SUMS.txt` and GitHub Build Provenance Attestation:
```bash
sha256sum -c SHA256SUMS.txt
gh attestation verify KArchiver-2026.12.3-beta-release.apk --repo sysrv64/KArchiver
```

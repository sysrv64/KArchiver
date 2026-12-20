# Changelog

## v2026.12.3-beta (2026-12-20)

- **Low-space extraction (Beta, off by default).** Replaced the legacy `dev.samy.downloads` activity with an integrated 64-bit `LowSpaceZipEngine` directly inside the Extract dialog (enabled via **Settings → Archive settings → Beta**). Supports single-volume ZIP/ZIP64/CBZ (including subfolders, STORE/DEFLATE, ZipCrypto, and WinZip AE-1/AE-2 AES-128/192/256) and uncompressed TAR, with verified batch tail truncation, resumable journaling, quarantine/rollback recovery, `ArchiveService` foreground execution, and cooperative Pause/Resume in **Processes**. Supports pinned Shizuku UID 2000/0 source descriptors and seekable single-link SAF `content://` RW descriptors on Android 11+, and exports `fallocate(FALLOC_FL_PUNCH_HOLE)` via JNI.
- **Check space parity & UI polish.** Upgraded **Space & low-space** inside the Extract dialog to run `LowSpaceZipEngine.inspect()` directly (even when the Beta toggle is off), comparing normal vs. low-space requirements side by side with tabular numeric alignment, status banners, and compact refresh. Raised nested dialog card contrast from `surfaceContainerHigh` to `surfaceContainerHighest` across Extract, Compress, Checksums, and Space Check dialogs, unified the Verify flow into a single dialog window to remove background dim flicker, and softened dialog and predictive-back transitions.
- **Beta backup notice.** Added a one-time beta disclaimer alert on first launch reminding users to back up sensitive or irreplaceable data.
- **External text editing & browser fixes.** Merged upstream `karchiver-tools` external text editing (`#30`), added extensionless plain-text opening respecting the default text editor preference, hardened cached document imports, fixed drag-selection startup, exposed Share on the selection toolbar, and skipped the volume picker when only one volume is available.
- **CI & showcase screenshots.** Switched showcase screenshots to lossless WebP using the KArchiver SVG logo blue (`#147EF9`) with clean System UI Demo Mode.

### Low-space extraction limits

Requires Android 9+ on the same storage volume as the destination. Compressed TAR (`tar.gz`, `tar.bz2`, `tar.xz`, `tar.zst`) and solid `7z`/`RAR` archives use normal extraction because upstream decoders do not expose serializable mid-stream state or solid-block BCJ/BCJ2 snapshots. The Kotlin engine relies on verified batch tail truncation rather than mid-entry hole punching. Always keep a backup of important archives.

### Previous notable changes

- **Cached document imports.** Reject provider streams that stall or mismatch advertised length, limit staging size, avoid overwriting existing outputs, and keep long filenames within UTF-8 component limits.


# Changelog

## Unreleased

- **Archive isolation.** Android 10+ now uses single-use isolated workers by default for catalog and member reads, Verify, Sift, standard extraction and local ZIP, 7z and TAR edits. Added multipart reads, independent edit verification and bounded scratch transfers. The foreground catalog supports up to 65,536 entries. See [limits and storage requirements](docs/ISOLATED_ZIP_INSPECTION.md).
- **Multi-disk ZIP.** Browse, verify, search and extract conventional ZIP and ZIP64 sets with disk-relative offsets in isolation. The descriptor limit is now 192 volumes.
- **Molt.** Support classic ZIP directories up to 512 KiB. Allow larger first batches when a distributed directory must fit a small final volume, with journal and space checks before staging.
- **Android.** Removed unused media permissions, updated the build toolchain and corrected localized counts and input handling.
- **KArchiver Tools.** Unify large-file reading with the main editor UI backed by a bounded 4-window streaming engine. Prevent Save As from replacing the source archive, separate sessions for ambiguous member paths and ship the GPLv3 license with the library.

- **Swipe Spaces.** Replaced the split geometry with two full-screen folder spaces and native horizontal paging. Each space retains its navigation, search, filters and scrolling. Clipboard and file changes remain shared. No dock, divider or visible switch control.

## v2026.12.5-beta (2026-12-27)

- **Molt 0.16.0 & archive core.** Upgraded `karchiver_rs` to `0.16.0` with expanded split ZIP/7z/RAR5 and disk-relative ZIP profiles, standalone multi-stream `.gz`/`.bz2`/`.xz`/`.zst`/`.lz4` progressive cuts, internal compressed TAR boundaries, solid 7z Brotli group reclamation, bounded LZMA2 restart/tail sealing, alias-safe journal binding, concurrent read-only status checks, cached ZIP central-directory browsing, and complete LZ4 multi-frame reads.
- **Check space.** Separated ordinary extraction and Molt estimates with independent refresh, added authorized Shizuku/Nightzuku/Root staging budgets, and moved **Check again** into a compact refresh button beside **Choose another folder**.
- **Adaptive Dual Mode.** Added isolated two-pane folder browsing with smooth resize travel, centered rounded grabber without extra dots or fold arrows, rounded-top bottom tab with theme gradient shadow that hides smoothly behind Selection/Clipboard/FAB tools, and scrollable chips inside the active pane.
- **Global Compact Mode.** Applied compact rows, grid cards, and smaller chips across Browser, Dual Mode, Home, Recents, History, and Trash while preserving font-scale growth.
- **Sift, Elevation (`IPrivilegedFS` v13) & Storage.** Added pausable streaming Sift search rounds with a compact connected header, **Settings → Elevation → Exclude from search**, no-follow folder measurement cursors with bounded provider snapshots, decoupled pull gestures, strict SAF read routing, and rejection of unapproved privileged replacement.
- **Glimpse, UI & `karchiver-text`.** Added optional scroll anchors, bounded explicit SVG thumbnail decoding, incoming archive action preservation across preview, always-on FAB menu dimming (removed redundant toggle), drawer divider polish, and updated `karchiver-tools` with bounded preview/syntax rendering resources and stable folder picker height.
- **Verification & docs.** Added `NOTICE`, refreshed README/docs/Wiki and showcase screenshots, and verified on Android 18 Beta 2 (16 KiB pages, Nightzuku r68 + Shizuku).

## v2026.12.4-beta (2026-12-25)

- **Molt 0.9.0 low-space extraction (Beta, off by default).** Expanded verified streaming extraction across ZIP/ZIP64/CBZ, standalone compressed streams, TAR/compressed TAR, single-volume RAR 4/5/7, and 7z (including BCJ2), plus Nightzuku support.
- **Sift archive content search.** Added bounded, cancellable native archive member/content search with caching and streaming results.
- **Glimpse previews & Elevation (`IPrivilegedFS` v10).** Added authorized protected `Android/data` & `Android/obb` previews, Nightzuku SDK `13.2.5` (JDK 21), independent `IDirectoryCursor` pagination, and passive Root checks.
- **Browser, Library & `karchiver-text`.** Added batch extraction, History/Trash multi-select & drag-select, synchronized Grid layout & filters, bounded P2R folder sizing, and long-file/IME optimizations in `karchiver-text`.

## v2026.12.3-beta (2026-12-20)

- **Low-space extraction (Beta, off by default).** Added an integrated 64-bit `LowSpaceZipEngine` directly inside the Extract dialog (enabled via **Settings → Archive settings → Beta** on Android 9+). Supports single-volume ZIP/ZIP64/CBZ (including subfolders, STORE/DEFLATE, ZipCrypto, and WinZip AE-1/AE-2 AES-128/192/256) and uncompressed TAR, with verified batch tail truncation, resumable journaling, quarantine/rollback recovery, `ArchiveService` foreground execution, and cooperative Pause/Resume in **Processes**. Uses Rust `lowspaceRenameNoReplace` for atomic no-replace publication and pinned Shizuku UID 2000/0 source descriptors on Android 11+ (for regular single-link archives under emulated `Android/data` or `Android/obb`).
- **Check space parity & UI polish.** Upgraded **Space & low-space** inside the Extract dialog (Android 8.1+) to run `LowSpaceZipEngine.inspect()` directly (even when the Beta toggle is off), comparing normal vs. low-space requirements side by side with tabular numeric alignment, status banners, and compact refresh. Raised nested dialog card contrast from `surfaceContainerHigh` to `surfaceContainerHighest` across Extract, Compress, Checksums, and Space Check dialogs, unified the Verify flow into a single dialog window to remove background dim flicker, and softened dialog and predictive-back transitions.
- **Beta backup notice.** Added a one-time beta disclaimer alert on first launch reminding users to back up sensitive or irreplaceable data.
- **External text editing & browser fixes.** Merged upstream `karchiver-tools` external text editing (`#30`), added extensionless plain-text opening respecting the default text editor preference, hardened cached document imports, fixed drag-selection startup, exposed Share on the selection toolbar, and skipped the volume picker when only one volume is available.
- **CI & showcase screenshots.** Switched showcase screenshots to lossless WebP using the KArchiver SVG logo blue (`#147EF9`) with clean System UI Demo Mode.

### Low-space extraction limits

Requires Android 9+ on the same storage volume as the destination (Check space is available on Android 8.1+). Compressed TAR (`tar.gz`, `tar.bz2`, `tar.xz`, `tar.zst`), split/multi-volume archives, solid `7z`/`RAR`, and SAF `content://` provider sources use normal extraction. `SafLowSpaceArchiveAccess`, JNI `fallocate(FALLOC_FL_PUNCH_HOLE)`, and the Rust JSON low-space entry points exist as internal helpers and are not wired into the Extract dialog UI in this release. Always keep a backup of important archives.

### Previous notable changes

- **Cached document imports.** Reject provider streams that stall or mismatch advertised length, limit staging size, avoid overwriting existing outputs, and keep long filenames within UTF-8 component limits.


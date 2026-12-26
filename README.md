<p align="center">
  <img src="app/src/main/res/raw/karchiver_expressive.svg" width="112" height="84" alt="KArchiver">
</p>

# KArchiver

Android file manager and archive utility built with Jetpack Compose (Material 3 Expressive) and a Rust archive core over JNI.

- **Platform:** Android 8.0+ (API 26), `arm64-v8a` / `x86_64`, adaptive layout for phones, tablets, **Android Desktop & Googlebook OS** (PC form factor `android.hardware.type.pc`, Headless System User Mode / HSUM multi-user paths), and legacy **Chromebook** (ChromeOS ARCVM, `org.chromium.arc`, `/mnt/chromeos/MyFiles`, `user 10`).
- **Network:** No `INTERNET` permission. All file and archive operations run offline.
- **License:** Android application under GPL-3.0-only; Rust core (`rust/`) under Apache-2.0.

> [!WARNING]
> **Disclaimer:** KArchiver is still under active development (including stable beta releases). Always keep a backup of sensitive or irreplaceable data before performing archive or file operations. The developer is not responsible for any data loss.

## Capabilities

- **Archive formats:** Create, extract, browse, and test `ZIP` (including split `.z01`/`.zip.001`), `7Z` (via `zesven` with `7zAES:19` and optional header encryption), `RAR` (native read and write via `rars`), and `TAR` (`tar`, `tar.gz`, `tar.bz2`, `tar.xz`, `tar.zst`). Read, extract, browse, test, and edit `tar.lz4`; read, extract, browse, and test single-stream compressed files (`gz`, `bz2`, `xz`, `zst`, `lz4`). In-place add, rename, and delete for `ZIP`, `7Z`, and the full `TAR` family (including `tar.lz4`). Batch extraction for multiple selected archives with shared/per-archive password handling.
- **File management:** Multi-volume storage browser (Internal, SD card, USB OTG, and legacy Chromebook `My files` at `/mnt/chromeos/MyFiles`), list and adaptive grid views with uniform tiles and marquee scrolling, global sorting and type/hidden filters synchronized across Browser, Recents, History, and Trash, multi-select with Google Photos-style drag-select and optional quick icon select, copy/cut/paste with conflict resolution, Undo/Redo, bulk Favorites, disk-synced Trash, Reveal in folder, and bounded pull-to-refresh folder size calculation (with timeout and unknown-size caching for large trees like `/` and `Android/`).
- **Previews & text editor:** **Glimpse** loads image, video frame, SVG, APK/APKS/APKM/XAPK icon, and `Android/data` / `Android/obb` app folder icon previews safely through authorized SAF, Shizuku, Nightzuku, or Root routes. Built-in `karchiver-text` editor handles large files efficiently with palette-harmonized syntax status notifications.
- **Search:** Filter files by name, extension, date, size, or type. [Sift](docs/SIFT.md) searches archive members by path, glob, and eligible text contents while honoring hidden-entry and trash visibility boundaries.
- **Space & low-space check:** Check required vs. available space directly inside the Extract dialog using `LowSpaceZipEngine.inspect()` for supported ZIP, ZIP64, CBZ, TAR, 7z and eligible RAR 4/5/7 and CBR archives (including folders, encrypted entries, and authorized descriptor sources), showing normal and low-space requirements side by side without writing files or modifying the archive.
- **Privileged access:** Optional Nightzuku and Shizuku (`IPrivilegedFS` v10) and persistent-shell Root (Magisk / KernelSU / APatch) engines for restricted paths, with automatic SAF fallback and independent directory cursors.
- **Input and large screens:** Permanent navigation drawer and two-pane Settings on screens `>= 840 dp`, two-column file list on tablets, Android Desktop / Googlebook OS, and Chromebooks, and hardware keyboard shortcuts (`Ctrl+F`, `Ctrl+A`, `Ctrl+C/X/V`, `Ctrl+Z`, `Alt+Left`, `Esc`).

## Privileged access

Choose a backend in **Settings → Elevation**. Nightzuku needs **Privileged UserService**. The [Nightzuku SDK](https://github.com/kerneldroid/nightzuku-api/releases/tag/v13.2.5) also provides the [Shizuku](https://github.com/RikkaApps/Shizuku-API) compatibility classes. Each directory request gets an independent cursor. Name checks skip metadata, and file properties use a direct lookup. Selecting Root or tapping **Recheck** can prompt for superuser access. Opening Settings alone does not start a shell.

[Local1stDotApp/XFiles](https://github.com/Local1stDotApp/XFiles/tree/798d461c797cdf3ea1b0af7d63b3b06131a26e3a/app-common/src/main/java/app/local1st/files/core/fs) (GPL-3.0) informed passive Root checks, numeric file metadata and Binder lifecycle handling. KArchiver implements these independently.

## Low-space extraction (Beta)

Built into both debug and release builds (**disabled by default**). Enable it in **Settings → Archive settings → Beta** after accepting the beta warning to extract supported archives directly from the Extract dialog with verified batch tail truncation, resumable journaling, foreground `ArchiveService` execution, and cooperative pause/resume in **Processes**.

Molt requires Android 9+ and a directly writable output folder on the same volume. It checks destination conflicts before shrinking the source and adjusts each batch to current free space. **Keep a backup of important archives.** Each verified batch permanently shortens the original. Start it when other archive and transfer jobs are idle; jobs submitted while Molt is running wait for it to finish or pause.

Molt checks all password-protected entries before the first cut and waits for foreground promotion before starting. It binds each cut to a pre-staging digest of the source bytes that will be discarded and rechecks source identity, the recorded bytes, and verified outputs before shrinking. These checks add bounded streaming I/O per batch and cannot lock out every uncooperative external writer; close other apps that might modify the source or outputs. Enter one password for the entire archive. A resumed job may ask again because the journal never stores passwords. ZIP password checks, staging of independent STORE and DEFLATE entries, and output hashes can use up to four workers. Publication, journal updates and cuts run serially.

The recovery journal is private to the app. Status and untouched-cut discard verify its saved trailer blobs in bounded reads; replay and rollback still need memory for their bounded trailer records and refuse cleanly if the heap budget is insufficient. A confirmed rollback is tied to the exact journal generation. Molt rechecks the published outputs and the remaining source before truncation, verifies the new length and trailer afterwards, and retains recovery evidence if verification fails. This is not a substitute for a backup or an exclusive filesystem transaction.

- ZIP/ZIP64/CBZ supports subfolders, STORE, DEFLATE, Deflate64 (9), BZIP2 (12), LZMA1 (14), Zstandard (20/93), XZ (95), PPMd (98), ZipCrypto and WinZip AE-1/AE-2 AES-128/192/256. Bounded classic and standard fixed-record ZIP64 PE-prefixed ZIP layouts can be shrunk with their original relative or absolute offset convention and executable prefix preserved byte-for-byte (never execute or delete that prefix). Deflate64 is supported on the Molt path only, with exact final-block and packed-size checks and a bounded 64 KiB history window. The central directory is read in bounded windows and retained metadata is limited according to the app heap. Ambiguous prefixed ZIP64 extensible records and arbitrary gap/multipart layouts remain excluded.
- Standalone GZIP (.gz), BZIP2 (.bz2), XZ (.xz), Zstandard (.zst) and LZ4 (.lz4) extract one or more complete, verified data streams to the filename without its final extension. They stream from the pinned source in 64 KiB transfers, within the normal extraction limits; all output must fit before the source can shrink. An already verified matching output is reused without staging it again.
- Uncompressed TAR supports regular and POSIX contiguous files, directories, GNU long names, leading ./ components, local PAX paths and sizes, and strictly validated GNU PAX 0.1 and 1.0 sparse members. Sparse staging preserves holes where the filesystem supports them while verifying the complete logical output and conservatively charging its full allocation (including dense copy fallback). GNU PAX 0.0 and other sparse variants remain unsupported. For TAR.GZ, TAR.BZ2, TAR.XZ, TAR.ZST and TAR.LZ4, Molt accepts complete sequential compressed streams with up to 4096 entries subject to the bounded journal metadata budget. A first streaming pass verifies the TAR layout and member digests; a second pass decodes directly into output-member staging with no full decoded TAR scratch. All members and both compressed/decoded stream digests verify before publication and the original shrinks only after durable outputs. XZ decoder memory and Zstandard window limits still apply.
- Single-volume RAR 4/CBR supports ASCII and Unicode paths, directories, 64-bit sizes, Store and independent 2.0/2.6/2.9 compressed streams in RAR 4 framing with a relocatable ENDARC. Large independent RAR 4 data, including visible-header salted encryption, streams both packed and decoded data. Visible empty RAR4 directories carrying a salt but no ciphertext are directory metadata, not password verification. RAR 5/7 supports UTF-8 names, directories, Store and independent compressed or visible-header password-protected members verified with CRC32 or BLAKE2sp. Large RAR 5/7 members stream both packed and decoded data in 64 KiB transfers from the pinned source. RAR 5/7 preserves a leading stored, CRC-checked UTF-8 archive comment (up to 64 KiB), original archive name/time metadata, and reserved locators with no active service offset. When only the comment or user metadata remains, Molt keeps that archive even if empty-container deletion is enabled. A non-solid RAR5 quick-open cache can be retired in its own journaled step before any file is removed: the locator must point to the final plain QO service, each cached header must match a real file/directory header byte-for-byte, and the patched locator must keep its width. Limits: 4,096 members, 8 MiB of cache, 256-byte archive prefix. Recovery records, encrypted comments, solid quick-open layouts and other auxiliary data are not supported. Plain stored files also stream without the encoded-member cap. RAR 4 (2.0/2.6/2.9 codecs) and RAR 5/7 solid replay with visible headers starts at the most recent independent dictionary reset: up to 64 members and 256 MiB declared output per dependency chain, with range-scoped history proof (independent of physical archive offset), a 256 MiB retained-header verification budget and a 32 GiB aggregate replay admission budget. Independent records do not count against a chain's limits. Earlier required history stays intact until its own cut; the original main header, retained chain ranges and projected retained structure are bound to journal v5 and revalidated during recovery (existing v4 journals remain readable). Standard extraction limits and the native 64 MiB reader-workspace ceiling still apply. Use normal extraction for larger solid chains, hidden headers, split archives or unsupported framing.
- 7z uses [zesven](https://crates.io/crates/zesven) for supported stream graphs with CRC32 and visible names, including AES. Molt streams unfiltered Copy data and can reclaim individual files inside a shared Copy block. It streams independent and solid LZMA/LZMA2, DEFLATE, BZIP2 and Zstandard folders, optionally encrypted with 7z AES (KDF power up to 22 on the streaming path). A bounded linear chain of Delta and x86/ARM/Thumb/ARM64/PowerPC/SPARC/IA-64/RISC-V BCJ filters is supported, including valid aligned nonzero start positions and encrypted streams. AES-stored files can also stream. Four-input BCJ2 supports direct or individually compressed branches, including packed inputs protected by 7z AES when filenames are visible. Each branch has a bounded reader; the whole folder shares a 64 MiB decoder-memory budget and a 2²²-iteration password-derivation budget. Physical extents and branch sizes are checked before a cut. Encrypted filenames are not supported. Molt checks any declared packed CRCs against the on-disk extents before producing output or shrinking the archive, and preserves them on retained streams. Each file CRC and the complete packed extent are verified; LZMA dictionaries and Zstandard windows remain capped at 32 MiB. Other supported codec chains retain the 8 MiB packed/unpacked fallback, with dictionary/model limits checked before decoding. Plain indexes use a heap-scaled 1–4 MiB / 4096–16384-record budget; encoded indexes must resolve in one bounded pass (≤1 MiB, ≤4096 records, one packed stream; no nested or encrypted metadata). Molt journals both headers and rebuilds the index with names, coder settings, sizes, checksums, timestamps and attributes. Compressed or encrypted solid folders are reclaimed only after every file verifies and all output is durable; they require enough space for the whole folder and support up to 4096 files with per-file CRCs and bounded journal metadata on the streaming path (64 for the legacy fallback). Empty records interspersed in a solid folder are retained separately.

On Android 11+, Molt can also open supported regular single-link archive sources via Shizuku or Nightzuku (UID 2000/0 within authorized emulated `Android/data` or `Android/obb`), or supported archives through a persisted read/write SAF folder grant from the Android external storage provider. Both descriptor-backed routes require a seekable regular file, the same directly writable output volume, and leave the empty archive in place; they never delete the source through elevated or SAF access.

[HatchZip](https://github.com/xevrion/hatchzip) inspired the in-place extraction workflow. Molt uses KArchiver’s own batch planner and recovery journal.

## Screenshots

<p align="center">
  <img src="screenshots/01_browser.webp" width="23%" alt="File Browser">
  <img src="screenshots/03_drawer.webp" width="23%" alt="Navigation Drawer">
  <img src="screenshots/04_compress_dialog.webp" width="23%" alt="Compress Dialog">
  <img src="screenshots/02_settings.webp" width="23%" alt="Settings">
</p>
<p align="center"><sub>All 8 distinct emulator showcase screenshots (Browser list/grid, Drawer, Home, Recents, Extract dialog, Compress dialog, Settings) are published in the <code>karchiver-screenshots-*</code> workflow artifact.</sub></p>

## Documentation

Detailed guides live in the [Wiki](https://github.com/sysrv64/KArchiver/wiki):

- [Supported Formats & Compression](https://github.com/sysrv64/KArchiver/wiki/Supported-Formats)
- [Low-Space Extraction (Beta)](https://github.com/sysrv64/KArchiver/wiki/Low-Space-ZIP-Extract)
- [Saving & Newer Drafts (`karchiver-text`)](https://github.com/sysrv64/KArchiver/wiki/Saving-and-Newer-Drafts)
- [Nightzuku, Shizuku & Root Access](https://github.com/sysrv64/KArchiver/wiki/Shizuku-and-Root)
- [Storage, Tablets, Android Desktop (Googlebook OS / HSUM) & Chromebooks](https://github.com/sysrv64/KArchiver/wiki/Storage-and-Chromebooks)
- [Keyboard Shortcuts](https://github.com/sysrv64/KArchiver/wiki/Keyboard-Shortcuts)
- [Building & Testing from Source](https://github.com/sysrv64/KArchiver/wiki/Building-and-Testing)
- [Troubleshooting & Logs](https://github.com/sysrv64/KArchiver/wiki/Troubleshooting)

See [SECURITY.md](SECURITY.md) for security guarantees and release verification instructions.

## Acknowledgements

KArchiver is independently implemented, with inspiration and design references from:

- [Tomato](https://github.com/nsh07/Tomato) — inspiration for parts of the Material 3 Expressive UI.
- [Voyager](https://github.com/AlanHuang99/Voyager) — general design inspiration.
- [HatchZip](https://github.com/xevrion/hatchzip) — inspiration for the in-place low-space extraction workflow (Molt).
- [Local1stDotApp/XFiles](https://github.com/Local1stDotApp/XFiles) — design references for passive Root checks, numeric file metadata, and Binder lifecycle handling.

See [NOTICE](NOTICE) for full attributions.

<p align="center">
  <img src="app/src/main/res/raw/karchiver_expressive.svg" width="112" height="84" alt="KArchiver">
</p>

# KArchiver

Android file manager and archive utility built with Jetpack Compose (Material 3 Expressive) and a Rust archive core (`karchiver_rs` `0.16.0`) over JNI.

- **Platform:** Android 8.0+ (API 26), `arm64-v8a` / `x86_64`, adaptive layout for phones, tablets, **Android Desktop & Googlebook OS** (PC / HSUM), and legacy **Chromebook** (ChromeOS ARCVM).
- **Network:** No `INTERNET` permission. All file and archive operations run offline.
- **License:** Android app and KArchiver Tools use GPL-3.0-only. The Rust core (`rust/`) uses Apache-2.0.

> [!WARNING]
> **Disclaimer:** KArchiver is still under active development. Always keep a backup of sensitive or irreplaceable data before performing archive or file operations. The developer is not responsible for any data loss.

## Capabilities

- **[Archive isolation](docs/ISOLATED_ZIP_INSPECTION.md)** runs by default on Android 10+ for browsing, member reads, Verify, Sift, standard extraction and supported local edits. Raw ZIP/7z splits, conventional multi-disk ZIP/ZIP64 and RAR sets support up to 192 inputs. Split and RAR archives are read-only. Standard extraction needs private cache space for the selected data.
- **Archive formats:** Create, extract, browse, and test `ZIP` (incl. split), `7Z` (`zesven`, `7zAES:19` + header encryption), `RAR` (native read/write via `rars`), and `TAR` (`tar`, `tar.gz`, `tar.bz2`, `tar.xz`, `tar.zst`). Read, extract, browse, test, and edit `tar.lz4`; read/extract/test single-stream `.gz`, `.bz2`, `.xz`, `.zst`, `.lz4`. In-place add, rename, and delete for `ZIP`, `7Z`, and `TAR` family; batch extraction with shared/per-archive passwords.
- **File management:** Multi-volume browser (Internal, SD card, USB OTG, Chromebook `My files`), **Swipe Spaces** with two independent full-screen folders and a shared clipboard, optional **Compact Mode** (rows, grid cards, and chips across Browser, Swipe Spaces, Home, Recents, History, and Trash), optional scroll anchors, list/grid views, multi-select & drag-select, copy/cut/paste with conflict resolution, Undo/Redo, Favorites, disk-synced Trash, Reveal in folder, and bounded pull-to-refresh folder sizing.
- **Previews & text editor:** **Glimpse** loads image, video frame, bounded SVG, APK/APKS/APKM/XAPK icon, and `Android/data` / `Android/obb` app folder icon previews via authorized SAF, Shizuku, Nightzuku, or Root routes. Built-in [`karchiver-text`](https://github.com/sysrv64/karchiver-tools) editor handles large files with bounded preview/syntax rendering, status notifications, and stable folder picker navigation.
- **Search:** Filter by name, extension, date, size, or type; optionally exclude privileged paths (**Settings → Elevation → Exclude from search**). [Sift](docs/SIFT.md) streams archive member/content search in pausable rounds with a compact scrolling header.
- **Check space:** Read-only, route-specific capacity estimates in the Extract dialog for ordinary extraction and Molt, with a compact refresh button beside **Choose another folder**. See [Check space](docs/CHECK-SPACE.md).
- **Privileged access:** Optional **Nightzuku**, **Shizuku** (`IPrivilegedFS` v13), and passive **Root** (Magisk / KernelSU / APatch) engines in **Settings → Elevation**, with automatic SAF fallback, independent no-follow directory cursors, bounded provider snapshots, and strict replacement checks.
- **Large screens & input:** Permanent drawer and two-pane Settings (`>= 840 dp`), two-column file list on tablets/desktop/Chromebooks, and hardware keyboard shortcuts (`Ctrl+F`, `Ctrl+A`, `Ctrl+C/X/V`, `Ctrl+Z`, `Alt+Left`, `Esc`).

## Low-space extraction (Molt, Beta)

Disabled by default; enable under **Settings → Archive settings → Beta** on Android 9+ to extract supported archives in place with verified batch tail truncation, resumable journaling, foreground execution, and pause/resume in **Processes**.

- **Supported families:** Single-volume `ZIP`/`ZIP64`/`CBZ`, raw split `ZIP`/`7z`, conventional disk-relative `ZIP` (`.z01`..`.zip`), native numbered `RAR5` volume sets, single-volume `RAR 4/5/7`, `7z` (incl. `Copy`, `LZMA`/`LZMA2`, `DEFLATE`, `Deflate64`, `BZIP2`, `PPMd7`, `Zstd`, `Brotli`, `BCJ2`, AES), `TAR` & compressed `TAR`, and standalone `.gz`/`.bz2`/`.xz`/`.zst`/`.lz4`.
- [Multi-disk ZIP limits](docs/ISOLATED_ZIP_INSPECTION.md#molt-and-conventional-zip-sets) include larger first batches for directories spanning volumes.
- **Safety:** Always keep a backup. Each verified cut permanently shortens the source. Passwords are checked before the first cut and are never saved in the journal.
- **Details & limits:** See the [Wiki guide](https://github.com/sysrv64/KArchiver/wiki/Low-Space-ZIP-Extract) and technical specs ([TAR cuts](docs/MOLT-TAR-BLOCKS.md), [XZ projections](docs/MOLT-XZ-PROJECTIONS.md), [Zstd frames](docs/MOLT-ZSTD-BLOCKS.md), [LZMA2 restart](docs/MOLT-LZMA2-RESTART.md)).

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
- [Storage, Tablets, Android Desktop & Chromebooks](https://github.com/sysrv64/KArchiver/wiki/Storage-and-Chromebooks)
- [Keyboard Shortcuts](https://github.com/sysrv64/KArchiver/wiki/Keyboard-Shortcuts)
- [Building & Testing from Source](https://github.com/sysrv64/KArchiver/wiki/Building-and-Testing)
- [Troubleshooting & Logs](https://github.com/sysrv64/KArchiver/wiki/Troubleshooting)

See [SECURITY.md](SECURITY.md) for security guarantees and release verification instructions. For the planned F-Droid submission and source-only build, see [F-Droid preparation](docs/FDROID.md). The app is not listed there yet.

## Acknowledgements

KArchiver is independently implemented, with inspiration and design references from [Tomato](https://github.com/nsh07/Tomato) (Material 3 Expressive UI), [Voyager](https://github.com/AlanHuang99/Voyager) (design), [HatchZip](https://github.com/xevrion/hatchzip) (in-place extraction workflow), and [Local1stDotApp/XFiles](https://github.com/Local1stDotApp/XFiles) (passive Root checks, numeric metadata, Binder lifecycle). See [NOTICE](NOTICE) for full attributions.

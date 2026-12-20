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

- **Archive formats:** Create, extract, browse, and test `ZIP` (including split `.z01`/`.zip.001`), `7Z` (via `zesven` with `7zAES:19` and optional header encryption), `RAR` (native read and write via `rars`), and `TAR` (`tar`, `tar.gz`, `tar.bz2`, `tar.xz`, `tar.zst`). Read, extract, browse, test, and edit `tar.lz4`; read, extract, browse, and test single-stream compressed files (`gz`, `bz2`, `xz`, `zst`, `lz4`). In-place add, rename, and delete for `ZIP`, `7Z`, and the full `TAR` family (including `tar.lz4`).
- **File management:** Multi-volume storage browser (Internal, SD card, USB OTG, and legacy Chromebook `My files` at `/mnt/chromeos/MyFiles`), list and adaptive grid views, global sorting and type filter for Browser and Trash, with newest-first chronological defaults in Recents and History, multi-select with drag-select, copy/cut/paste with conflict resolution, Undo/Redo, bulk Favorites, Trash, and MediaStore scanning after extraction.
- **Search:** Filter by name, extension, date, size, and type, plus `content:` inside text files and `archive:` inside archive entries.
- **ZIP space estimate:** Check the destination before extracting an eligible local, single-volume ZIP. The estimate includes a reserve and does not write files, reserve space, or start extraction.
- **Privileged access:** Optional Nightzuku, Shizuku (`IPrivilegedFS` v5), and persistent-shell Root (Magisk / KernelSU / APatch) engines for restricted paths, with automatic SAF fallback.
- **Input and large screens:** Permanent navigation drawer and two-pane Settings on screens `>= 840 dp`, two-column file list on tablets, Android Desktop / Googlebook OS, and Chromebooks, and hardware keyboard shortcuts (`Ctrl+F`, `Ctrl+A`, `Ctrl+C/X/V`, `Ctrl+Z`, `Alt+Left`, `Esc`).

## Low-space ZIP extract (Beta)

Built into both debug and release builds (**disabled by default**). Enable it in **Settings → Archive settings → Beta** after accepting the beta warning to extract an eligible local ZIP one file at a time without staging a full archive copy. The archive stays intact unless you separately confirm a cut after the output has been reopened and verified. A cut cannot be undone. Use a disposable copy and close any other app that could modify the archive or outputs.

Requires Android 9+ and supports flat STORE/DEFLATE ZIPs up to 4,096 entries and ~2 GiB per archive/file (16 GiB total decoded output). See the [development changelog](CHANGELOG.md) for scope and limitations.

## Screenshots

<p align="center">
  <img src="screenshots/01_browser.webp" width="23%" alt="File Browser">
  <img src="screenshots/03_drawer.webp" width="23%" alt="Navigation Drawer">
  <img src="screenshots/04_compress_dialog.webp" width="23%" alt="Compress Dialog">
  <img src="screenshots/02_settings.webp" width="23%" alt="Settings">
</p>

## Documentation

Detailed guides live in the [Wiki](https://github.com/sysrv64/KArchiver/wiki):

- [Supported Formats & Compression](https://github.com/sysrv64/KArchiver/wiki/Supported-Formats)
- [Nightzuku, Shizuku & Root Access](https://github.com/sysrv64/KArchiver/wiki/Shizuku-and-Root)
- [Storage, Tablets, Android Desktop (Googlebook OS / HSUM) & Chromebooks](https://github.com/sysrv64/KArchiver/wiki/Storage-and-Chromebooks)
- [Keyboard Shortcuts](https://github.com/sysrv64/KArchiver/wiki/Keyboard-Shortcuts)
- [Building & Testing from Source](https://github.com/sysrv64/KArchiver/wiki/Building-and-Testing)
- [Troubleshooting & Logs](https://github.com/sysrv64/KArchiver/wiki/Troubleshooting)

See [SECURITY.md](SECURITY.md) for security guarantees and release verification instructions.

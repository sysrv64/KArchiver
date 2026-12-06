## What's New in v1.6-beta

### Archive Core (Rust)
- Upgraded core crates: `rars 0.13.2` (native RAR read and write enabled out of the box), `zip 9.9.0` (`zlib-rs` + `zeroize`), `sevenz-rust2 0.27.0`, `lzma-rust2 0.26.0`, `flate2` (`zlib-rs`), and `zstd` (`zstdmt`).
- Switched archive I/O and streaming copies across all backends to 256 KiB buffers with multi-threaded ZSTD and parallel RAR support.
- Added 7z **Encrypt file list** (header encryption, enabled by default) and inline wrong-password retry dialogs across extract, preview, explorer, and verify.
- Added MediaStore scanning for newly created extraction directories and archives.

### UI, UX & Adaptive Layout
- Migrated all icons to Material Symbols Rounded (Filled/Outlined) with M3 Expressive micro-animations and swipe-to-dismiss snackbars.
- Added Undo / Redo for reversible file operations (including delete) and bulk Favorites with a 3-way menu for mixed selections.
- Added Pull-to-Refresh to Recents and an MD3E folder info card above Pull-to-Refresh in the browser.
- Added optional thematic folder icons, bounded safe APK/APKS/APKM/XAPK app icons, single-item default archive naming, and persistent top bar tint on long-press.
- Redesigned Settings into grouped M3E sections and a minimalist About screen.
- Added full Tablet and Chromebook (ChromeOS ARCVM `user 10`) support: permanent navigation drawer, two-pane Settings, two-column file list, `/mnt/chromeos/MyFiles` detection, and hardware keyboard shortcuts.

### Elevation & Reliability
- Hardened Shizuku (`IPrivilegedFS` v3 with auto-rebind retry and paginated listing) and Root (persistent interactive shell, Magisk/KernelSU/APatch discovery).
- Added dark-aware adaptive launcher icon and monochrome notification icon.
- Migrated documentation from `QA.md` to the [Wiki](https://github.com/sysrv64/KArchiver/wiki) and added `SECURITY.md`.

### Verification
Verify the downloaded APK with `SHA256SUMS.txt` and GitHub Build Provenance Attestation:
```bash
sha256sum -c SHA256SUMS.txt
gh attestation verify KArchiver-1.6-beta-release.apk --repo sysrv64/KArchiver
```

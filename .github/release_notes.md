## What's New in v2026.12.5-beta

> **Important Beta Notice:** KArchiver is still under active development. Always keep a backup of sensitive or irreplaceable data before performing archive or file operations. The developer is not responsible for any data loss.

### Changes Since v2026.12.4-beta
- **Molt 0.16.0 expansion & recovery hardening (`karchiver_rs` 0.16.0):**
  - Expanded verified progressive extraction and journaled recovery across raw split ZIP/7z sets (including distributed folders and mixed-device anchor/non-anchor forecasts), native numbered RAR5 volume sets, conventional disk-relative ZIP sets (`name.z01`..`name.zip`), and standalone multi-stream `.gz`/`.bz2`/`.xz`/`.zst`/`.lz4` profiles.
  - Added verified internal compressed TAR boundary cuts (GZIP, BZIP2, XZ, Zstandard), solid 7z Brotli group reclamation, and bounded LZMA2 dictionary restart / tail-sealing profiles.
  - Hardened journal binding across framework path aliases, concurrent read-only pending status checks, symbolic-link anchor rejection, ambiguous numbered 7z/RAR volume rejection, leading `./` ZIP member names, clearer path-refusal guidance, and durable output rechecks before cuts.
  - Added cached ZIP central-directory browsing/selection and avoided redundant source-walk path/inode lookups; fixed complete multi-frame LZ4 reads.
- **Check space improvements:**
  - Separated read-only ordinary extraction capacity estimates from Molt plans with independent routing and refresh.
  - Added authorized Shizuku, Nightzuku, and Root staging budget probes and foreground recheck on return.
  - Moved the **Check again** action into a compact refresh icon button right beside **Choose another folder** to align the dialog footer and free vertical space.
- **Adaptive Dual Mode:**
  - Added adaptive two-pane folder browsing with isolated pane navigation, smooth resize travel, and edge folding in both orientations.
  - Refined the divider into a clean centered rounded handle without decorative dots or fold arrows, aligned folder titles cleanly without redundant arrows, anchored a rounded-top bottom fold tab with a theme-aware bottom fade/shadow, and smoothly hid the dock behind Selection, Clipboard, and FAB tools.
  - Moved filter chips back inside the active scrolling list so they scroll away naturally just like single-pane mode.
- **Global Compact Mode:**
  - Added optional **Compact Mode** with consistent denser rows, grid cards, and smaller filter chips (`28 dp` min height, `labelSmall`, `15 dp` icons) across Browser, Dual Mode, Home, Recents, History, and Trash while still growing cleanly for large system font scales.
- **Sift streaming search & Elevation updates (`IPrivilegedFS` v13):**
  - Streamed Sift search results in pausable rounds with a compact connected scrolling header, automatic dismissal of expired completed runs, narrow-pane layout fixes, and preserved selection during partial updates.
  - Added **Settings → Elevation → Exclude from search** to skip privileged Root, Shizuku, and Nightzuku paths (and `Android/data`, `Android/obb`, and system roots) during search.
  - Upgraded privileged metadata to no-follow directory measurement cursors with bounded provider snapshots, decoupled pull-to-refresh gestures from background measurement, and hardened SAF read routing while rejecting unapproved privileged replacement.
- **Browser, Glimpse & UI polish:**
  - Added optional scroll anchor preservation across folder navigation.
  - Rendered bounded SVG thumbnails through the explicit Glimpse decoder and preserved incoming archive actions across preview navigation.
  - Always dimmed the background behind the open `+` create menu and removed the redundant toggle from Appearance settings.
  - Fixed drawer settings divider spacing, dialog stability, selection/dock motion, and Android 18 preview (SDK 3802, 16 KiB pages) test stability.
- **`karchiver-text` (`karchiver-tools`):**
  - Bounded preview and syntax rendering resources for large files (`PreviewResourceBoundsTest`) and stabilized folder list height during navigation in `FolderPickerDialog`.
- **Docs, notices & screenshots:**
  - Added `NOTICE` acknowledgements (Tomato, Voyager, HatchZip, XFiles), synced README, CHANGELOG, docs, and Wiki with `karchiver_rs` `0.16.0` and `IPrivilegedFS` v13, and refreshed showcase screenshots.

### Verification
Verify the downloaded release APK with `SHA256SUMS.txt` and GitHub Build Provenance Attestation:
```bash
sha256sum -c SHA256SUMS.txt
gh attestation verify KArchiver-2026.12.5-beta-release.apk --repo sysrv64/KArchiver
```

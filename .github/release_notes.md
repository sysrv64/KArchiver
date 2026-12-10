## What's New in v2026.12.2-beta (Hotfix)

> **Important Hotfix — Recommended for All Users:** Fixes an issue in `v2026.12.1-beta` where choosing **KArchiver Text** from Android's system chooser (when "KArchiver Text by default" is off) immediately closed the editor instead of opening the file. Also includes all major security, UI/UX, and archive core improvements from `v2026.12.1-beta`.

### Hotfix Changes (since v2026.12.1-beta)
- **Fixed KArchiver Text failing to open from Android chooser:** Added single-use, URI-bound `OwnProviderLaunchRegistry` handoff so selecting **KArchiver Text** from the system chooser when tapping text files in the Browser or inside archives opens directly into `KArchiverTextActivity` (preserving local editability and in-archive editing) while keeping unregistered internal `FileProvider` URIs strictly rejected.
- **Cleaner system chooser:** Excluded duplicate `KArchiver` (`MainActivity`) entries when launching Android's system chooser for files inside KArchiver.
- **Fixed staged cache file viewing & custom theme colors:** Allowed read-only (`SAF_READ_ONLY`) opening of staged incoming/cache files in `KArchiverTextBackend` (keeping private app data strictly denied), fixed custom `seedColor` decoding in `KArchiverTextTheme`, and hardened `karchiver-text` R8 keep rules.
- **Emulator-verified regression tests:** Added `KArchiverTextInstrumentedTest` covering chooser handoff, unregistered URI rejection, direct launch with custom `seedColor`, ZIP archive entry editing, and staged cache read-only access.

### Highlights Included from v2026.12.1-beta
- **Security & Archive Core (Rust):** Migrated 7Z backend to pure-Rust `zesven 3.2` enforcing `7zAES:19` on create/edit with no silent KDF downgrade and snackbar notices; updated `tar 0.4.46`, `zstd 0.14.5`, `serde_json 1.0.157`, `flate2 1.1.11` (`zlib-rs` + `runtime_detection`), and `lzma-rust2 0.25`.
- **UI/UX & Desktop:** Integrated Material 3 Expressive `karchiver-text` editor with rounded swipeable snackbars, Googlebook OS / Android 17 Desktop & HSUM support, Nightzuku + `IPrivilegedFS` v5, and hardened storage/elevation flows.

### Verification
Verify the downloaded release APK with `SHA256SUMS.txt` and GitHub Build Provenance Attestation:
```bash
sha256sum -c SHA256SUMS.txt
gh attestation verify KArchiver-2026.12.2-beta-release.apk --repo sysrv64/KArchiver
```

# Security

## Supported Versions

Only the latest CalVer release on `main` / `dev` (currently `2026.12.x-beta`) receives security fixes and dependency updates. Older builds are not backported.

## Threat Model & Guarantees

### Offline Execution, Permissions & Backup Isolation
- KArchiver declares no `INTERNET` permission in `AndroidManifest.xml`.
- No telemetry, analytics, crash uploaders, or remote update checkers exist in the codebase.
- `POST_NOTIFICATIONS` (alongside `FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_DATA_SYNC`) is declared solely to display local foreground progress notifications for active archive and file transfer operations.
- `android:allowBackup="false"` is enforced alongside explicit `backup_rules.xml` (`fullBackupContent`) and `data_extraction_rules.xml` (`dataExtractionRules`) excluding Room databases, DataStore preferences, and internal files from cloud backup and device transfer.

### Isolated archive workers

On Android 10+ the default app runs archive browsing, member reads, Verify, Sift, standard extraction and supported edits in private, single-use isolated processes. Inputs are read-only. Writes go to anonymous scratch space. The app validates output paths and conflict approvals after the worker exits. No worker failure enables a less restricted parser retry. A second worker verifies edited archives before replacement. This limits parser privileges while leaving content authenticity and concurrent external modifications outside the guarantee.

Android 8–9, archive creation, APK icon loading, Check Space and destructive Molt operations have separate boundaries. See [Android security boundaries](docs/ANDROID-SECURITY-BOUNDARIES.md) and [resource limits](docs/ISOLATED_ZIP_INSPECTION.md).

### Archive Extraction & Compression Hardening (`rust/src/`)
All archive extraction, compression, verification, and in-place editing strictly require the native Rust core (`libkarchiver_rs.so`) with no JVM/Java fallback extractor, ensuring that every supported format (`ZIP`, `7Z`, `RAR`, `TAR` family, single-stream) passes through a shared Rust validation layer before writing to disk. (Read-only `java.util.zip.ZipFile` is used solely inside `ApkIconLoader` with strict entry-size caps to extract preview thumbnails from `.apks`/`.apkm`/`.xapk` app bundles.)
- **Path traversal (Zip Slip):** Rejects `..` components, leading `/` or `\`, Windows drive prefixes, NUL bytes, and empty paths.
- **Symlink & hardlink escape:** Rejects absolute, drive-prefixed, or escaping symlink targets, walks target components against the destination filesystem to block chained symlinks and `..` traversal across non-directory/symlink components, verifies every ancestor directory via `symlink_metadata` so an archive cannot extract a symlink and then write through it, and rejects TAR hardlinks (and fallback copies) targeting symlinks.
- **Resource limits (Zip Bombs):** Enforces configurable `max_entries`, `max_entry_size`, `max_total_size`, `max_compression_ratio`, and `read_budget` limits across every backend (`ZIP`, `7Z`, `RAR`, `TAR` family, and single-stream) during both streaming extraction and archive verification, plus fail-fast entry/size bounds during source directory traversal.
- **Strong encryption & KDF policy:** 7Z archives use pure-Rust `zesven 3.2` enforcing `7zAES:19` (524,288 SHA-256 rounds) with fresh random 16-byte salt and IV values. Pre-flight and post-open header inspection enforces a strict fail-closed policy: archives using the `0x3F` (63) no-KDF / raw-password-key sentinel are explicitly rejected with a typed `Security` error without modifying the archive; archives declaring excessive KDF powers (`31..=62`) are rejected with a `LimitExceeded` error; legacy weak-KDF archives (`0..=18`) remain readable with a proactive user warning and are automatically upgraded to `7zAES:19` on edit; stronger work factors (`20..=30`) are preserved across content blocks and encrypted headers. RAR5 creation honors `encrypt_header`, and password-protected ZIP operations use `zeroize` with volatile wiping for JNI password buffers.
- **Panic safety:** Malformed, truncated, or corrupted archives return typed errors across JNI rather than unwinding across FFI boundaries.

### Privileged Access Boundaries (Nightzuku, Shizuku & Root)
- Elevated access is disabled by default (`elevationMode = "off"`).
- System path browsing above external storage is disabled by default (`systemBrowsing = false`).
- Nightzuku and Shizuku (`IPrivilegedFS` v13) require permission and a UserService running as the expected shell (2000) or root (0) UID. Nightzuku also checks the UserService capability. Each new Root shell must report UID 0 before it receives file operations.
- After a lost reply, the transports may retry a read once. Binder retries require the same manager and UID, plus the same session ID for Nightzuku. Writes are never automatically replayed by the transport. Check the destination before retrying a failed write manually.

## Release Integrity & Verification

Official releases published through GitHub Actions are **immutable releases** signed with the project release keystore and accompanied by:
1. `SHA256SUMS.txt` — SHA-256 digests of the release APK.
2. GitHub Build Provenance Attestation (`actions/attest-build-provenance`) linked to the exact commit and workflow run.

Verify a downloaded APK locally before installing:

```bash
sha256sum -c SHA256SUMS.txt
gh attestation verify KArchiver-*.apk --repo sysrv64/KArchiver
```

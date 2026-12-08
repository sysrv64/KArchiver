# Security

## Supported Versions

Only the latest release on `main` / `dev` (currently `1.6-beta`) receives fixes and dependency updates. Older builds are not backported.

## Threat Model & Guarantees

### Offline Execution & Permissions
- KArchiver declares no `INTERNET` permission in `AndroidManifest.xml`.
- No telemetry, analytics, crash uploaders, or remote update checkers exist in the codebase.
- `POST_NOTIFICATIONS` (alongside `FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_DATA_SYNC`) is declared solely to display local foreground progress notifications for active archive and file transfer operations.

### Archive Extraction Hardening (`rust/src/io_util.rs`)
All archive operations strictly require the native Rust core (`libkarchiver_rs.so`) with no JVM/Java fallback extractor, ensuring that every supported format (`ZIP`, `7Z`, `RAR`, `TAR` family, single-stream) passes through a shared Rust validation layer before writing to disk:
- **Path traversal (Zip Slip):** Rejects `..` components, leading `/` or `\`, Windows drive prefixes, NUL bytes, and empty paths.
- **Symlink & hardlink escape:** Rejects absolute, drive-prefixed, or escaping symlink targets, walks target components against the destination filesystem to block chained symlinks and `..` traversal across non-directory/symlink components, verifies every ancestor directory via `symlink_metadata` so an archive cannot extract a symlink and then write through it, and rejects TAR hardlinks (and fallback copies) targeting symlinks.
- **Resource limits (Zip Bombs):** Enforces configurable `max_entries`, `max_entry_size`, `max_total_size`, `max_compression_ratio`, and `read_budget` limits across every backend (`ZIP`, `7Z`, `RAR`, `TAR` family, and single-stream) during both streaming extraction and archive verification, plus fail-fast entry/size bounds during source directory traversal.
- **Memory & log hygiene:** Password-protected ZIP operations use `zeroize` (and volatile wiping for JNI password buffers) to clear sensitive key material after use, AES-256 ZIP edits verify password validity before modifying an archive, 7z archive creation encrypts file headers by default when a password is set, and native warning logs rotate at 1 MiB.
- **Panic safety:** Malformed, truncated, or corrupted archives return typed errors across JNI rather than unwinding across FFI boundaries.

### Privileged Access Boundaries (Nightzuku, Shizuku & Root)
- Elevated access is disabled by default (`elevationMode = "off"`).
- System path browsing above external storage is disabled by default (`systemBrowsing = false`).
- Nightzuku and Shizuku (`IPrivilegedFS` v5) operate strictly within their granted ADB/UID capability set; root operations are invoked only when explicitly enabled by the user and approved by their root manager.

## Release Integrity & Verification

Official releases published through GitHub Actions are **immutable releases** signed with the project release keystore and accompanied by:
1. `SHA256SUMS.txt` — SHA-256 digests of the release APK.
2. GitHub Build Provenance Attestation (`actions/attest-build-provenance`) linked to the exact commit and workflow run.

Verify a downloaded APK locally before installing:

```bash
sha256sum -c SHA256SUMS.txt
gh attestation verify KArchiver-*.apk --repo sysrv64/KArchiver
```

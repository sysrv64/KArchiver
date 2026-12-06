# Security

## Supported Versions

Only the latest release on `main` / `dev` (currently `1.6-beta`) receives fixes and dependency updates. Older builds are not backported.

## Threat Model & Guarantees

### Offline Execution
- KArchiver declares no `INTERNET` permission in `AndroidManifest.xml`.
- No telemetry, analytics, crash uploaders, or remote update checkers exist in the codebase.

### Archive Extraction Hardening (`rust/src/io_util.rs`)
Every archive format (`ZIP`, `7Z`, `RAR`, `TAR` family, single-stream) passes through a shared Rust validation layer before writing to disk:
- **Path traversal (Zip Slip):** Rejects `..` components, leading `/` or `\`, Windows drive prefixes, NUL bytes, and empty paths.
- **Symlink escape:** Rejects absolute or escaping symlink targets and verifies every ancestor directory via `symlink_metadata` so an archive cannot extract a symlink and then write through it.
- **Resource limits (Zip Bombs):** Enforces configurable `max_entries`, `max_total_size`, and `max_compression_ratio` budgets during streaming extraction.
- **Memory hygiene:** Password-protected ZIP operations use `zeroize` to clear sensitive key material after use; 7z archive creation encrypts file headers by default when a password is set.
- **Panic safety:** Malformed, truncated, or corrupted archives return typed errors across JNI rather than unwinding across FFI boundaries.

### Privileged Access Boundaries (Shizuku & Root)
- Elevated access is disabled by default (`elevationMode = "off"`).
- System path browsing above external storage is disabled by default (`systemBrowsing = false`).
- Shizuku operates strictly within its granted ADB/UID capability set; root operations are invoked only when explicitly enabled by the user and approved by their root manager.

## Release Integrity & Verification

Official releases published through GitHub Actions are **immutable releases** signed with the project release keystore and accompanied by:
1. `SHA256SUMS.txt` — SHA-256 digests of the release APK.
2. GitHub Build Provenance Attestation (`actions/attest-build-provenance`) linked to the exact commit and workflow run.

Verify a downloaded APK locally before installing:

```bash
sha256sum -c SHA256SUMS.txt
gh attestation verify KArchiver-*.apk --repo sysrv64/KArchiver
```

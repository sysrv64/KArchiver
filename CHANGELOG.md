# Changelog

## Unreleased (dev)

- **Cached document imports.** Reject a provider stream that stalls or does not match its advertised length. Limit staging size, create the output without replacing an existing file, and remove only an incomplete output created for the current import. Long names stay within the filesystem's UTF-8 component limit.
- **ZIP space estimate.** The extraction dialog can check available space for a supported local, single-volume ZIP. The estimate includes a reserve, does not credit deleting the archive, and does not change files or start extraction. Unsupported or ambiguous locations do not get an estimate. Build with `-Pkarchiver.bridgeSpaceCheck=false` to hide the action.
- **Low-space ZIP extract (Beta).** Included in normal debug and release builds, disabled by default behind a Settings → Archive settings → Beta toggle with a confirmation alert. Verifies one published member before asking whether to permanently shrink the original ZIP. Uses no full archive staging copy, but needs room for the next output and its journal.

### Low-space ZIP extract limits

Requires Android 9+. Supports single-volume, flat STORE/DEFLATE ZIPs with up to 4,096 members, ~2 GiB each for the archive and individual files (within signed 32-bit offsets), and 16 GiB total decoded output. Passwords, folders inside the ZIP, split volumes, cloud and SD-card providers are outside this mode. The feature does not provide an exclusive lock, guarantee when space will be returned, or guarantee recovery after power loss. Use disposable copies and keep the app data and document grants intact until the job ends.

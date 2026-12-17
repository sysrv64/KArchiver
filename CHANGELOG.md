# Changelog

## Unreleased (dev)

- **Cached document imports.** Reject a provider stream that stalls or does not match its advertised length. Limit staging size, create the output without replacing an existing file, and remove only an incomplete output created for the current import. Long names stay within the filesystem's UTF-8 component limit.
- **ZIP space estimate.** The extraction dialog can check available space for a supported local, single-volume ZIP. The estimate includes a reserve, does not credit deleting the archive, and does not change files or start extraction. Unsupported or ambiguous locations do not get an estimate. Build with `-Pkarchiver.bridgeSpaceCheck=false` to hide the action.
- **Bridge Lab 19.** An opt-in, separately installed debug preview for existing ZIPs in internal Downloads. It verifies one published member before asking whether to shorten the original. It uses no full archive staging copy, but needs room for the next output and its journal. The guarded route is off by default and is not available in release builds.

### Bridge Lab 19 limits

Only admitted single-volume, flat STORE/DEFLATE ZIPs are supported: at most 128 members, 1 GiB each for the archive and total decoded output, and 512 MiB per member. Passwords, folders inside the ZIP, split volumes, cloud and SD-card providers are outside this mode. The preview does not provide an exclusive lock, guarantee when space will be returned, or guarantee recovery after power loss. Use disposable copies and keep the app data and document grants intact until the job ends.

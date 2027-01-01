# Check space

Open **Extract → Check space** and select the actual output folder. The check is advisory: it neither reserves storage, creates extraction output, copies the archive nor authorizes destructive Molt work.

On Android 10+ [standard isolated extraction](ISOLATED_ZIP_INSPECTION.md)
first stores the selected payload in an anonymous private cache file. The
ordinary destination quote alone cannot establish that this cache has enough
space, especially for removable storage. The app checks cache capacity again
at extraction time and releases transferred scratch ranges as it writes.

## Two different estimates

| Ordinary extraction | Molt |
| --- | --- |
| Read-only layout and logical payload lengths; a complete newly allocated output tree | Existing verified Molt plan, including the supported restart, projected reclaim, WAL and copy-fallback costs |
| Source remains allocated throughout the operation; no source-reclaim credit | Credit follows the actual eligible source/output storage and recovery profile |
| Can be estimated on a different destination volume | Reclaim eligibility and output constraints remain exactly those of Molt |

For ordinary extraction the planner charges every file rounded to a filesystem allocation unit, an allocation per pathname (including implicit directories and the output root), 1 MiB fixed overhead and a 64 MiB reserve. This is a conservative estimate, not a promise that space or inodes will remain available. No space from existing output files is counted as reclaim. It checks an empty or new output leaf, or a directly visible folder whose bounded top-level listing can be proved disjoint from the archive. Conflicting, inaccessible or ambiguous targets do not receive a full quote.

The read-only ordinary scan uses bounded ZIP/ZIP64, TAR, 7z and supported RAR layout checks. Wrapped TAR codecs (gzip, bzip2, XZ, Zstandard and LZ4) are streamed to verify the TAR layout without a complete decoded scratch file; single-stream codecs count decoded bytes, not the compressed container length. Certain layouts supported by normal extraction may still exceed the checker's bounded metadata/decode profile and return unknown. Explicit cross-directory multipart layouts and classic split ZIP are not priced as ordinary extraction when the actual worker cannot prove the same layout. The independent Molt plan can still describe its supported profiles.

RAR5/7 compressed or special profiles may require temporary native decoder scratch whose size cannot be established from the bounded layout check. The checker can show their declared output size without presenting it as a full required-space quote.

## Access and storage

- For accessible paths the check reads filesystem available (not total-free) space and validates the named source and destination. It does not combine free space from different filesystems.
- An already-authorized Shizuku or Nightzuku user service can report the actual target's available blocks, allocation size and identity via a read-only `IPrivilegedFS` v13 transaction. Source metadata uses a verified read-only, seekable descriptor when that route is supported. Existing scopes and actor restrictions still apply.
- Root can query a protected destination through an already-authenticated, live UID-0 shell without starting `su`, requesting access, or writing anything. A protected source can be inspected through an authorized matching UID-0 descriptor when available. A pure Root shell without a safe seekable source handle cannot provide the decoded layout; it can show a verified logical compressed source length and capacity observations, never an invented decoded-size or extraction-fit estimate.
- If protected output is staged in the app cache, the quote charges the whole staging tree and publication tree. If the source can require a fallback copy, its compressed bytes and staging allocation are charged too. Actual distinct removable non-emulated storage and internal cache can have separate requirements only when Android volume/mount observations corroborate independence. Different device numbers alone do not prove separate capacity in Android FUSE or broker namespaces; when in doubt, the combined demand must fit both observations. Free byte counts are never added.
- Provider-backed or forced SAF paths whose extraction/staging capacity cannot be proved return an unknown ordinary estimate rather than borrowing the app's path budget. Molt's authorized source-descriptor rules remain independent.

An old quote is not reused as permission for a later extraction. The UI binds values to current path, actor, volume, source identity and relevant timestamps; it refreshes capacity during a short lease and clears stale results. A new scan is necessary after changing the archive, target, password, access route or task state. Unsupported profiles, loss of access, source/target changes and missing budgets give explicit unknown results. Always allow for concurrent filesystem activity, quotas and filesystem metadata allocation.

See [Molt in the README](../README.md#low-space-extraction-beta) for the separate destructive extraction and journal restrictions.

# Android archive security boundaries

## Access and data ownership

- Existing ordinary, SAF and explicitly authorized elevated access routes
  remain separate. A refused privileged staging operation is final for that
  route. Staging accepts a verified regular source with a known length and
  requires an explicit byte budget, a private application cache destination
  and a new destination name. No root-owned output publication is needed.
- External handoffs from protected locations use an individual share request
  directory. The read-only provider has no root-path or general private data
  mapping. The remaining primary external-storage root enables zero-copy
  sharing of ordinary, potentially large files: only explicitly selected
  individual file URIs receive read grants, not directory or prefix grants.
  At open/query, the provider rechecks the storage scope and private request
  boundary, then pins non-link directory/file descriptors and verifies that
  the named regular file matches the opened descriptor. Metadata uses that
  descriptor too, while MIME lookup is extension-only. The grant remains a
  standard path-scoped Android grant: a later regular file at the same allowed
  path may be shared through that URI while the grant is valid. This is not a
  content snapshot or protection against another writer changing the bytes.
  Incoming content grants are matched to the independently readable named
  file's identity, or handled by the bounded cache-copy path.
- Archive credentials have explicit mutable owners; temporary JNI buffers
  are cleared in finally blocks. Sensitive in-app windows are marked secure
  only for the lifetime of the relevant composition.
- Java/Android input methods and third-party codecs may retain copies of
  credentials; no arbitrary JVM String or process memory erasure is promised.
  External recipient applications control their own displays and retention.

## Archive workers and transaction ownership

On API 29+ the default app binds a private single-use isolated UID for
catalogs, member reads, Verify, Sift, standard extraction and supported
edits. The application opens authorized regular read-only descriptors for
the complete input set. A write request adds an unlinked scratch descriptor.
The worker has no destination path, storage broker or recovery journal.

The parent treats worker responses as untrusted. It waits for worker death
before consuming scratch, checks the manifest against the user's selection
and approved replacements, and publishes files individually. An edit uses a
second read-only worker for integrity verification before replacement.
Failures never trigger a retry in the main parser. Isolation limits the
decoder's authority. It cannot guarantee that a compromised decoder returns
authentic content. See [limits and supported routes](ISOLATED_ZIP_INSPECTION.md).

## Ordinary extraction output publication

The Linux/Android native writer pins a single destination-root descriptor.
Directory creation and output leaves use descriptor-relative operations and
reject symlink traversal; existing directory permissions are not relaxed.
Each pending file is created exclusively with a restrictive initial mode.
Metadata is applied to the already-open writer descriptor, and its final
size, modification time and identity are compared before descriptor-relative
publication. These checks are not content authentication or an atomic
same-file-content guarantee.
The same output boundary serves the Android 8–9 engine and the API 29+
owner-side isolated extraction publication. Fixed Android system-managed
storage aliases are resolved at root admission; archive-controlled path
components are never canonicalized through a symlink.

New destination files require atomic no-replacement publication:
`RENAME_NOREPLACE`, or a same-directory hardlink on a filesystem that lacks
that primitive. If both are unsupported, publication fails instead of
overwriting an unapproved destination. This requires positive device testing
on emulated shared storage, removable storage and supported legacy kernels.

The root pathname is checked against the pinned root before each descendant
operation and publication. A changed parent or stage identity is rejected.
This is not a filesystem-wide lock: another writer can still move a directory,
change data in an existing file, or race an approved replacement. Cleanup
will not follow a changed path; a stage in an externally moved child directory
may require manual cleanup. Previously committed files remain committed.
SAF/elevated transports and Molt journals retain their own existing boundaries.

Android 8–9 retain the ordinary engine. Compression, Check Space and the
destructive Molt transaction remain separate. Molt owns its journal,
durability checks and recovery. An isolated listing cannot authorize
truncation. See [Molt native boundary](MOLT-NATIVE-BOUNDARY.md).

## Release verification

See [CI security](CI_SECURITY.md) for exact compiled APK permission policy,
coverage and signing boundaries. Host tests do not establish OEM kernel,
Android FUSE, root implementation or SAF provider behavior. Device release
gates remain mandatory for a stable release; no source review or benchmark
is a substitute.

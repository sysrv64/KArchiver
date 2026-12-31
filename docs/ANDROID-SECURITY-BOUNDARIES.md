# Android archive security boundaries

This review is based on KArchiver dev `5bdae419` and the official
[HatchZip](https://github.com/xevrion/hatchzip/tree/191a866204323033233152018d23fb57a23f244f)
main revision. HatchZip is MIT OR Apache-2.0; its architecture is a
reference, not copied implementation. The projects support different
formats, access actors and recovery models.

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

## Native migration

HatchZip's Android driver transfers a descriptor to an owning Rust handle.
This is useful, but its foreground service is not a separate isolated UID.
A Rust library loaded by an Android process has that process's authority.

KArchiver already pins source identity, verifies granted access and keeps
private recovery state. Moving the complete destructive Molt transaction
owner would require proof of format, multi-volume, journal/recovery,
cancellation and durability parity. The current work moves bounded binary
metadata and checked read-only allocation probes first. See
[Molt native boundary](MOLT-NATIVE-BOUNDARY.md). No archive format is
deliberately removed and the original destructive transaction remains in
place.

A future isolated read-only worker should receive only already-authorized
read descriptors, bounded structured requests and bounded results; it
must not receive privileged transport, destination paths or the recovery
journal. A supported operation selected for isolated execution must not
silently downgrade to a less restricted parser after a crash or timeout.
Before enabling a new worker on production devices, test binder death,
cancellation, unsupported/multi-volume routing, real provider descriptors,
and ordinary preview parity. Full extraction and Molt mutations are separate
migration milestones.

## Release verification

See [CI security](CI_SECURITY.md) for exact compiled APK permission policy,
coverage and signing boundaries. Host tests do not establish OEM kernel,
Android FUSE, root implementation or SAF provider behavior. Device release
gates remain mandatory for a stable release; no source review or benchmark
is a substitute.

# Descriptor-only Android archive inspection

This service performs read-only archive **catalog inspection** in a dedicated,
nonexported Android isolated-UID process. It reuses the archive engine's existing
native readers; it is not a second archive engine or a destructive task service.

## Activation and device testing

Follow the [beta acceptance and rollout matrix](ISOLATED_INSPECTION_BETA_ACCEPTANCE.md) before changing the default.

The feature is **off by default until device parity is verified**. Both debug
and release can explicitly compile the matching native feature from source.
The normal release, F-Droid and synthetic Test Mode are unchanged with the
feature off. Prebuilt native libraries cannot be used with this opt-in.
The legacy property `karchiver.isolatedZipInspection` is accepted as an alias;
the new name is `karchiver.isolatedArchiveInspection`.

Use a disposable debug package on a connected API 29+ emulator or device:

```sh
./gradlew :app:connectedDebugAndroidTest \
  -Pkarchiver.releaseGate=true \
  -Pkarchiver.isolatedArchiveInspection=true \
  -Pandroid.testInstrumentationRunnerArguments.package=com.kerneldroid.karchiver.data.isolation
```

To build a release candidate with isolation explicitly enabled after validating
device behavior:

```sh
./gradlew :app:assembleRelease -Pkarchiver.isolatedArchiveInspection=true
```

The release-gate configuration is intentionally debug-only and has a separate
application ID, so it cannot replace an installed release. API 26–28 retain the
ordinary implementation because unique `bindIsolatedService` instances are not
available on those versions. The protection claim applies only on API 29+ with
the feature enabled.

## Storage and operation scope

| Input or operation | With archive isolation enabled on API 29+ |
|---|---|
| Local ordinary readable single-file archive | Read-only pinned descriptor, isolated catalog |
| Existing authorized SAF seekable regular FD | Same descriptor path; respect preferred SAF storage |
| Authorized Shizuku/Nightzuku regular FD | Same descriptor path; existing permission/session checks |
| Authorized root storage without FD transport | Existing bounded private byte staging, then isolated catalog; remove the stage |
| Virtual/nonregular/nonseekable provider (e.g. pipe) | Explicit unsupported; no parser fallback |
| Named split ZIP/7z/RAR or recognized classic companion | Explicit unsupported; requires a future verified descriptor-vector reader |
| Ordinary ZIP/ZIP64, 7z, RAR, TAR family, single-stream formats | Existing format-specific catalog reader within enforced resource budgets |
| Password-protected archives | Existing reader's password semantics, typed password-needed/wrong-password results |
| Standard or Molt Preview / ArchiveExplorer | Shared read-only catalog; no duplicated engine |
| Standard overwrite/conflict scan, extraction, verification, archive editing, search, Check Space and Molt WAL/preflight | Existing specialized operation-owned paths, outside this sandbox |

No parser retry in the main process follows a selected worker's failure,
cancel, timeout, malformed reply, resource limit, unsupported format, or source
change. Another authorized storage route can be tried **only before a parser
has received the source**, if acquiring the original descriptor was impossible.
The feature off preserves the existing path/multipart dispatch.

Molt's format-specific `LowSpacePlan` and Check Space are not constructed
from generic `PreviewListing`. Neither an isolated reply nor ordinary visual
metadata proves allocation, verified retained prefixes, cut offsets, source
identity, destination durability or WAL state. Standard overwrite decisions
also retain their existing operation-owned conflict scan, not an advisory
worker reply. Destructive extraction and recovery repeat their own checks.
A future specialized read-only Molt parser boundary can share the same IPC
architecture but must have a distinct typed contract; it cannot replace these
proofs or move the mutation owner.

## IPC/resource design

The worker is single-use and receives a read-only ordinary file descriptor,
a bounded basename hint and a bounded mutable UTF-8 credential buffer.
A versioned, bounded binary catalog is written by native code into anonymous
SharedMemory, rather than allocating a JSON string or copying archive bytes
over Binder. The request/result has a 30-second total deadline, one active request and
at most one waiting request. Further requests return a retryable busy
message without falling back to the main parser. The caller distinguishes
its own deadline, binding unavailability and worker interruption. The
watchdog starts at binding; a completed or abandoned exchange retires its
worker and ignores late callbacks. Transient errors have localized messages
and an explicit same-route retry, not an automatic parser downgrade.
The Android worker unmaps its writable view and uses read-only mapping
protection before sending the result. A small Binder callback transports
status, length and the shared-memory handle. The receiver validates the
actual caller UID and copies only the bounded written bytes into a private
snapshot before decoding. SharedMemory protection does not revoke pre-existing
mappings, so the snapshot and validation remain necessary even for an isolated
worker. A compromised worker may still falsify metadata; this is not an
authentication guarantee. No arbitrary write handles, privileged service
Binder, full archive pathname or destination path cross this boundary.

The catalog is capped at 16,384 entries, 16 MiB serialized result and bounded
individual UTF-8 names. The native adapters apply tighter parser-specific
metadata/header, decoder workspace and read budgets (256 MiB physical reads,
512 MiB TAR decoded scan, 8 MiB metadata/header budget where applicable).
For an encrypted ZIP supplied with a password, one selected encrypted
member must reach its authenticated end. Its 128 MiB plaintext verification
budget and supported encrypted store/deflate/bzip2 codec bounds may refuse
a legitimate very large member rather than accept a partially checked
password. Encrypted-header 7z/RAR require a password; data-only encryption
can still expose metadata, and metadata inspection does not authenticate
every member of any archive. Ambiguous ZIP catalogs (including duplicate
names) are refused. The strict mode does not perform integrity verification.
The ordinary non-isolated mode remains available when the feature is
disabled; no automatic downgrade is permitted after a worker failure.
ZIP64 sizes/offsets are supported within the catalog budget, not arbitrarily
large ZIP64 entry counts.

The fixed mapping reserves a bounded virtual region (16 MiB), touched pages
depend on actual output. The single in-flight transaction and bounded result
avoid Binder size limits and pipe backpressure. Small catalogs may not benefit
from SharedMemory overhead; no latency or battery improvement is claimed
without device measurements. The worker and caller wipe owned password
byte arrays on all paths; Android's Binder internal copies and caller-owned
UI text cannot promise immediate erasure. The password never appears in the
worker reply or logs.

The isolated UID has no application data or elevation privileges, and
application startup skips settings, caches, task/log/elevation initialization.
Descriptor identity comparison detects ordinary concurrent changes but does
not authenticate immutable file contents. Timeout, unbind and cancellation
terminate only the isolated worker. No new Android permission is requested.

## Validation gates

Host tests exercise wire bounds, typed failures, source routing and native
format/credential fixtures. The physical Android isolation boundary needs
instrumentation on API 29 and current Android; record latency, peak RSS and
worker termination on real hardware. Test password-required/wrong/correct,
ZIP64, every supported TAR and single-stream codec, RAR and 7z headers, a
large bounded catalog, altered source, cancellation/rebind, actual SAF and
authorized broker descriptors, and the explicit split/nonseekable refusal.
Compare preview entries and data with the existing reader. Separately verify
Standard conflict handling and Molt plan/check space/run/recovery in the same
opt-in build; do not substitute preview equivalence for those destructive
operation tests.

This is an opt-in beta foundation, not a claim of device-tested full
archive isolation. Read-only preview coverage is provided independently of the
much broader extraction/security boundary.

# Descriptor-only Android archive inspection

This service performs read-only archive **catalog inspection, bounded member decoding, integrity verification and Sift archive search** in a dedicated,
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
| Local ordinary readable single-file archive | Read-only pinned descriptor, isolated read operations |
| Existing authorized SAF seekable regular FD | Same descriptor path; respect preferred SAF storage |
| Authorized Shizuku/Nightzuku regular FD | Same descriptor path; existing permission/session checks |
| Authorized root storage without FD transport | Existing bounded private byte staging, then isolated read; remove the stage |
| Virtual/nonregular/nonseekable provider (e.g. pipe) | Explicit unsupported; no parser fallback |
| Named split ZIP/7z/RAR or recognized classic companion | Explicit unsupported; requires a future verified descriptor-vector reader |
| Ordinary ZIP/ZIP64, 7z, RAR, TAR family, single-stream formats | Existing format-specific readers within enforced resource budgets |
| Password-protected archives | Existing reader's password semantics, typed password-needed/wrong-password results |
| Standard or Molt Preview / ArchiveExplorer | Shared read-only catalog; no duplicated engine |
| KArchiver Text opening an archive member | Isolated member decode; existing 2 MiB text entry budget; save remains operation-owned |
| ArchiveExplorer Open / Open with / Share | Isolated member decode; parent publishes selected bytes to a fresh private share request |
| Verify archive | Isolated full integrity reader within operation budgets; report validated by parent |
| Sift archive content/member search | Existing Sift reader in the isolated worker; bounded report and one pinned source per query |
| Standard overwrite/conflict scan, extraction to a user destination, tree copy, compression, archive editing, ordinary non-archive search, Check Space and Molt WAL/preflight | Existing specialized operation-owned paths, outside this sandbox |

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
Even a successful isolated Verify result is an advisory integrity report, not
authorization to publish output, overwrite another file, or continue a WAL.
A future specialized read-only Molt parser boundary can share the same IPC
architecture but must have a distinct typed contract; it cannot replace these
proofs or move the mutation owner.

## IPC/resource design

The worker is single-use and receives a read-only ordinary file descriptor,
a bounded basename hint and a bounded mutable UTF-8 credential buffer.
One operation is selected per worker: catalog, exact member read, Verify, or Sift.
A versioned binary catalog, bounded raw member bytes, or a bounded UTF-8
verification/search report is returned in anonymous SharedMemory; no archive
contents are transported inline via Binder. Empty member results are a
successful zero-length response, not a missing-data failure. The selected
member is an archive-internal identifier, never a filesystem output path. The request/result has a 30-second total deadline, one active request and
at most one waiting request. Further requests return a retryable busy
message without falling back to the main parser. The caller distinguishes
its own deadline, binding unavailability and worker interruption. The
worker watchdog starts at its first binding independently of the main looper
and never extends its lifetime on another request. The client asks the worker
to retire after copying the result, before decoding the copy. Death of the
client callback also retires the worker. One worker admits only one request
and publishes at most one terminal response. Before the next parser receives
a descriptor, its admission waits for the preceding dispatched worker's
Binder death (or observed dead Binder) and for any admitted callback copy to
release its mapping. A 1.5-second retirement wait returns BUSY if incomplete;
the retirement fence remains in place for subsequent retry. Disconnecting or
unbinding alone is not proof of retirement. Transient errors have localized messages
and an explicit same-route retry, not an automatic parser downgrade.
The Android worker unmaps its writable view and uses read-only mapping
protection before sending the result. A small Binder callback transports
status, length and the shared-memory handle. The receiver validates the
actual caller UID and copies only the bounded written bytes into a private
snapshot before decoding. Abandoned or duplicate private copies are cleared;
decoded metadata/report copies are cleared on the IO dispatcher. A successful
raw member result is transferred to its caller, which owns those bytes.
SharedMemory protection does not revoke pre-existing mappings, so the snapshot
and validation remain necessary even for an isolated worker. A compromised worker may still falsify metadata; this is not an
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
names) are refused. Catalog inspection alone is not integrity verification.

## Member and Verify budgets

The read/Verify adapters reuse the existing native decoders for the 14
single-file format families. A shared native source ledger enforces a hard
256 MiB budget per request for bytes returned by positional descriptor reads,
including signature detection, preflight, probes, decoder reads and re-reads.
Independent cursors share the ledger; they never move the borrowed descriptor
offset. Exact EOF at the budget is valid; additional required bytes are not.
A decoder cannot turn a refused read into success. The initial extent bounds
reads, and a premature EOF is a typed failure rather than a shorter archive.
This is not a bound on storage-device read amplification, decoder CPU or
combined process memory. Separate decoded budgets apply: 128 MiB decoded
per member, 256 MiB decoded total (plus bounded TAR framing allowance),
and the existing bounded metadata/workspace policies. Member output is
limited to the requested bound and 16 MiB; the text editor requests at most
2 MiB. The verification result is limited to 1 MiB, with bounded failure
details and an explicit omission indication where necessary. The parent
validates the complete report schema and its consistency; missing fields
never become a successful empty report. ZIP Zstd and encrypted ZIP LZMA
operations are explicitly unsupported under this read-side policy; catalog
support is unchanged. Unencrypted ZIP LZMA uses a bounded dictionary. Integrity verification uses
format-native checksums where present; uncompressed TAR offers structural
and size verification rather than a payload checksum. No statement of
cryptographic authenticity is made.
Untrusted or unsupported archive interpretations receive typed failures,
not an in-process retry.

An isolated external handoff supports at most 32 selected regular files,
16 MiB per file and 64 MiB total, with a 90-second batch deadline. The same
authorized source descriptor remains pinned through the batch. The app
creates only the selected relative paths in its own fresh private share
request, using create-only outputs; the worker receives neither a writable
descriptor nor a destination. The app grants no URI before the whole batch
succeeds, removes partial outputs on failure, and uses the existing Molt
publication guard. Root-only input staging for these new operations is
limited to 512 MiB and the available-space reserve. This is not the
unrestricted extraction engine; large or split archives may legitimately
require the feature-off implementation.
The ordinary non-isolated mode remains available when the feature is
disabled; no automatic downgrade is permitted after a worker failure.
ZIP64 sizes/offsets are supported within the catalog budget, not arbitrarily
large ZIP64 entry counts.

The maximum mapping reserves a bounded virtual region (16 MiB); member
reads use the requested capacity (at least one byte for a zero-length result),
and Verify uses 1 MiB. Catalog and Sift use at most 16 MiB; touched pages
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
not authenticate immutable file contents. Positional reads preserve the
descriptor cursor and a pinned initial extent, not an immutable snapshot of
data written in place. Timeout, unbind and cancellation
terminate only the isolated worker. No new Android permission is requested.

## Isolated Sift search

The normal Sift query syntax, filtering and decoder implementation are reused.
The app sends only a bounded request (256 KiB UTF-8) and a read-only pinned
archive FD, never a pathname to open or a writable handle. The separate
native entry point checks the descriptor and uses the existing scanner with
no path cache or companion discovery. Split/virtual inputs remain unsupported.
The caller holds the same descriptor over metadata and content passes, and
checks identity before returning the combined result; a physical source
change cannot be silently treated as an authoritative search result.

An isolated search request retains at most 16,384 entries, 1 MiB of index
names and 16 content terms; it limits decoded payload to 64 MiB and shares
the exact 256 MiB source-read ledger with the initial format admission and
decoder. Metadata and content passes remain separately bounded requests.
The JNI result goes directly into the bounded shared-memory mapping.
The app validates every report field, including cardinality, name lengths,
visibility, requested index/match counts and decoded-byte accounting, using
the existing nonrecursive JSON scanner. Partial/unsupported results and
worker failures are surfaced as skipped/limited searches rather than
confirmed no-match results; there is no parser fallback. No search passwords
are forwarded; encrypted members preserve Sift's skip semantics.

Only one background isolated Sift query is admitted at a time, leaving room
in the shared one-active/one-waiter queue for foreground reads. Additional
searches wait before acquiring descriptors. The metadata cache remains
enabled for ordinary mode but is not populated or reused across isolated
queries. Root-only files needing temporary staging are not scanned by Sift;
ordinary authorized seekable SAF/elevated FDs are accepted. The old standalone
archive-content JNI API and ordinary file-content search remain outside this
boundary. An isolated search match is advisory, never permission to open or
modify a member.

## Validation gates

Host tests exercise wire bounds, typed failures, source routing and native
format/credential fixtures. The physical Android isolation boundary needs
instrumentation on API 29 and current Android; record latency, combined app + worker PSS (not summed RSS) and
worker termination on real hardware. Test password-required/wrong/correct,
ZIP64, every supported TAR and single-stream codec, RAR and 7z headers, a
large bounded catalog, altered source, cancellation/rebind, actual SAF and
authorized broker descriptors, and the explicit split/nonseekable refusal.
Compare preview entries and data with the existing reader. Separately verify
Standard conflict handling and Molt plan/check space/run/recovery in the same
opt-in build; do not substitute preview equivalence for those destructive
operation tests.

This is an opt-in read-side beta foundation, not a claim of device-tested
full archive isolation. Read-side coverage is separate from the much broader
transactional extraction/security boundary.

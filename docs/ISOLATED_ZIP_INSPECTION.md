# Android archive isolation

A nonexported service runs archive decoding and rewriting in a one-shot
Android isolated UID. The application opens inputs, validates the worker's
response and publishes the result. The worker receives no destination path,
directory handle, permission grant or privileged service connection.

## Activation and device testing

Live builds use isolation by default on Android 10 (API 29) and later.
Release and F-Droid builds require it. Android 8–9 use the ordinary engine
because they lack unique `bindIsolatedService` instances. Synthetic Test Mode
has no live archive tasks. For a diagnostic debug comparison only, set
`-Pkarchiver.isolatedArchiveInspection=false`. The legacy property
`karchiver.isolatedZipInspection` remains an alias. Conflicting flags fail
configuration. No release variant is available with isolation disabled.

Run the [device checks](ISOLATED_INSPECTION_BETA_ACCEPTANCE.md) with the
disposable application ID on an API 29+ emulator or device.

```sh
./gradlew :app:connectedDebugAndroidTest \
  -Pkarchiver.releaseGate=true \
  -Pandroid.testInstrumentationRunnerArguments.package=com.kerneldroid.karchiver.data.isolation
```

## Storage and operation scope

| Input or operation | With archive isolation enabled on API 29+ |
|---|---|
| Local ordinary readable single-file archive | Read-only pinned descriptor for decoding and rewriting |
| Existing authorized SAF seekable regular FD | Same descriptor path; respect preferred SAF storage |
| Authorized Shizuku/Nightzuku regular FD | Same descriptor path; existing permission/session checks |
| Authorized root storage without FD transport | Existing bounded private byte staging, then isolated read; remove the stage |
| Virtual/nonregular/nonseekable provider (e.g. pipe) | Explicit unsupported; no parser fallback |
| Split ZIP, 7z and RAR | Ordered descriptor set for catalog, member reading, Verify, Sift and extraction |
| Ordinary ZIP/ZIP64, 7z, RAR, TAR family, single-stream formats | Existing format-specific readers within enforced resource budgets |
| Password-protected archives | Existing reader's password semantics, typed password-needed/wrong-password results |
| Standard or Molt Preview / ArchiveExplorer | Shared read-only catalog; no duplicated engine |
| KArchiver Text opening an archive member | Isolated read and save with a 2 MiB text entry budget |
| ArchiveExplorer Open / Open with / Share | Isolated member decode; parent publishes selected bytes to a fresh private share request |
| Verify archive | Isolated full integrity reader within operation budgets; report validated by parent |
| Sift archive content/member search | Existing Sift reader in the isolated worker; bounded report and one pinned source per query |
| Standard extraction and conflict scan | Isolated catalog and decoder, owner-side destination checks and publication |
| Local ZIP/CBZ, 7z and unencrypted TAR family edits | Isolated rewrite, independent isolated verification, owner-side replacement |
| Tree copy, compression, ordinary non-archive search, Check Space and Molt WAL/preflight | Existing specialized paths outside this sandbox |

No parser retry in the main process follows a selected worker's failure,
cancel, timeout, malformed reply, resource limit, unsupported format, or source
change. Another authorized storage route can be tried **only before a parser
has received the source**, if acquiring the original descriptor was impossible.

Molt's format-specific `LowSpacePlan` and Check Space are not constructed
from generic `PreviewListing`. Neither an isolated reply nor ordinary visual
metadata proves allocation, verified retained prefixes, cut offsets, source
identity, destination durability or WAL state. Destructive extraction and
recovery repeat their own checks.

## Multipart input

The app discovers siblings by basename and orders the set before dispatch.
Explicit split names may be opened from a middle part. Classic anchors use
first-part probes. The set must be contiguous, with unique part numbers and
distinct regular files. At most 192 inputs cross Binder. Local names and
pinned descriptor identities are checked again after processing. A storage
provider must expose the needed sibling listing and seekable descriptors.
Root-only staging of multiple parts is unsupported.

Raw ZIP and 7z splits use positional reads across a concatenated stream.
Conventional PKZIP sets with a split marker (`.z01` through `.zip`) can
store offsets relative to individual disks. The worker validates the last
disk, ZIP64 locator, central records, entry counts and disk-relative local
offsets. It creates a bounded single-disk directory in memory, sharing the
original payload descriptors. Each central record must fit one disk. A
directory may span several disks. ZIP64 extensible end sectors are refused.
The usual strict ZIP verifier still checks the resulting view. Only the
specific one-record discrepancy in the last-disk count produced by Unix
Info-ZIP 3.0 is accepted when its directory spans disks and the total matches.

RAR keeps separate readers for `.partNN.rar` and `.rar` with `.r00`
companions. All cursors and parts share the read budget. Editing a split set
or RAR is unsupported. A single replacement cannot commit several files
atomically.

### Molt and conventional ZIP sets

Molt independently locks and validates the source set. It accepts up to 192
parts and a 512 KiB central directory including the footer and comment.
The physical replacement must fit the last disk without growing any part.
When the directory spans disks, Molt computes how many entries must be
published before that first cut can fit. Ordinary batches remain capped at
64. The mandatory group can grow to 4,096 entries, subject to a 1.5 MiB
output-proof budget, a 4 MiB journal state limit and actual free space.
The estimate includes staging markers and credits no reclaimed bytes before
the whole group is durable. Pause can therefore take longer during the
first publication. Recovery revalidates volume identities, output proofs
and before/after windows. Completed sets keep a valid empty remainder.

## Extraction and editing

For a write operation the app opens a private scratch file and unlinks it
before dispatch. The worker gets only that writable descriptor and read-only
inputs. Android sets a per-process file size limit based on available cache
space with 16 MiB reserved plus a 4 MiB transfer window. The parent waits for Binder death and completion
of the response copy before consuming the scratch file. Failure or cancellation
during decoding discards the unpublished bytes.

Extraction streams selected regular files in manifest order. The parent checks
normalized paths, duplicates, file/directory conflicts, selected prefixes,
sizes and the full scratch extent before writing files. It rejects links and
source overwrites. Only top-level names explicitly approved in the conflict
dialog can authorize replacement. Local output uses a temporary file per
destination. SAF and elevated output use a private staged tree and the existing
authorized storage transport. Existing directories are merged. A later failure
during publication can leave earlier files in place.

Editing supports rename, deletion, additions, entry metadata and text updates
within each format's writer capabilities. Inputs include the original archive
and at most 127 regular files. A fresh read-only worker verifies the synced
temporary archive in the original directory. The owner rechecks the candidate
and original identities before renaming the candidate over the original.
Verification checks format integrity. It cannot authenticate the requested
change or exclude all concurrent modifications.

Requests carry bounded JSON (up to 196,605 UTF-8 bytes) for operation parameters.
Extraction returns a manifest up to 16 MiB and 65,536 entries. Editing returns
a length and optional 7z KDF notice in at most 256 bytes. Ordinary transactions
use up to 8 GiB per decoded file and 64 GiB total, subject to stricter codec,
time and free-space limits. Explicit relaxed extraction retains path checks,
the entry cap, a 256 GiB per-entry limit and a 1 TiB total ceiling.

The full decoded selection or replacement archive must fit in private cache.
After worker death and validation, the app transfers the payload from the end
in windows of at most 4 MiB, truncating only the anonymous scratch file.
On shared storage this avoids budgeting a second complete payload during
transfer. On separate volumes each must accommodate its own copy. Filesystem
allocation, quotas, delayed reclamation and metadata can still require extra
space. SAF and elevated publication can require a separate staged tree.
The original archive stays intact until the final edit rename.

## IPC/resource design

The worker receives read-only input descriptors, a bounded basename hint
and a bounded mutable UTF-8 credential buffer. Each binding admits one
operation. Only extraction and editing accept scratch space.
A versioned binary catalog, bounded raw member bytes, or a bounded UTF-8
verification/search report is returned in anonymous SharedMemory; no archive
contents are transported inline via Binder. Empty member results are a
successful zero-length response, not a missing-data failure. The selected
member is an archive-internal identifier. The deadline includes queue time.
Catalog, member and search requests have 30 seconds. Extraction, rewriting
and Verify (including the fresh edit check) each have 300 seconds. The queue
has one active request and at most one waiting request. Further requests
return a retryable busy message without falling back to the main parser. The caller distinguishes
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

## Resource limits by operation

Read budgets count actual bytes returned to the decoder, including repeated
reads, format probes and reads across volume boundaries. They do not cap the
file's length or reserve the corresponding amount of RAM. For example, a ZIP
catalog can be read by seeking to the central directory of a much larger file.
A TAR catalog may need to scan every byte.

| Request | Source reads | Decoded work | Response |
|---|---|---|---|
| Catalog | 4 GiB | Up to 8 GiB for streamed authentication, TAR framing has its own allowance | 16 MiB, 65,536 entries |
| Member | 4 GiB | Up to 8 GiB including solid history | Caller limit up to 16 MiB |
| Verify, including edit check | 64 GiB | 8 GiB per entry, 64 GiB total | 1 MiB report |
| Standard extraction | 64 GiB | 8 GiB per entry, 64 GiB total | 16 MiB manifest plus scratch |
| Background Sift | 256 MiB | 64 MiB | 16 MiB |

These are upper bounds. Processing may stop earlier on a deadline, compression
ratio, metadata, dictionary, decoder workspace, framing or free-space limit.
The isolated reader pins the initial extent and treats premature EOF or a
refused read as an error. Its independent cursors preserve the borrowed
descriptor's offset. The text editor requests at most 2 MiB of member data.

For ZIP catalog inspection with a password, the selected encrypted member
must reach EOF and match its declared size. The worker accepts encrypted
store, deflate and bzip2 for that check. It refuses ambiguous catalogs and
unsupported codecs. Encrypted-header 7z and RAR require a password. Data-only
encryption can leave metadata visible. Catalog access does not verify every
member. Verify checks format-native checksums when present. Newly created
standalone Zstandard streams and ordinary Zstandard TAR creation and editing
include the standard frame content checksum (four bytes per frame). Older streams
without this optional field remain readable; these checksums detect accidental
corruption, not authenticity. Uncompressed TAR provides structural and size
checks only. The parent validates the complete
report schema, including bounded failure diagnostics, before reporting success.

An isolated external handoff supports at most 32 selected regular files,
16 MiB per file and 64 MiB total, with a 90-second batch deadline. The same
authorized source set remains pinned through the batch. The app
creates only the selected relative paths in its own fresh private share
request, using create-only outputs; the worker receives neither a writable
descriptor nor a destination. The app grants no URI before the whole batch
succeeds, removes partial outputs on failure, and uses the existing Molt
publication guard. Root-only staging for member reading and handoff is capped at 4 GiB.
Verify and standard extraction allow up to 64 GiB of root-only input staging.
Both respect available space and the cache reserve. ZIP64 sizes and offsets
are supported within the 65,536-entry limit and the 8 MiB ZIP central
directory budget. Sift has its own 16,384-entry and 4 MiB directory limits.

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
archive descriptor set, never a pathname to open or a writable handle. The worker checks all descriptors and uses the existing scanner with
no path cache or companion discovery. Virtual inputs remain unsupported.
The caller holds the same set over metadata and content passes, and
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

## Validation

See the [device acceptance matrix](ISOLATED_INSPECTION_BETA_ACCEPTANCE.md)
for measured results, remaining checks and reproduction commands. The host
ZIP64 test covers both the 65,536-entry boundary and rejection of entry
65,537. Separate tests cover scratch consumption across window boundaries,
unapproved replacements, aliases, missing parts and source preservation.

New standalone Zstandard and TAR.ZST streams at compression levels 21–22
retain their requested compression level but limit the encoder's back-reference
window to 32 MiB, matching the stricter existing Sift/Molt reader boundary.
This may reduce compression ratio for content with longer-distance repetitions;
no reader window is increased and existing archives are not rewritten.

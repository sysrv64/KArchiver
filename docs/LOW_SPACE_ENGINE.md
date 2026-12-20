# Low-space extraction

Low-space extraction is an opt-in alternative to normal extraction. It modifies
the selected source; a successful operation may leave it empty or remove it,
depending on the caller's options. Ordinary extraction remains the right choice
when the original must stay intact or when the input is unsupported.

## Android route

The Extract dialog uses the Kotlin engine and its resumable journal. It
does not switch to the native engine automatically, and a partial run is not
retried through another engine. Input and output must share the same
filesystem/device in the selected storage view: reclaimed space on one volume
cannot fund another. All output creation and publication run as the app.

### Shizuku, Root and document providers

On Android 11 or later, low-space can borrow an authorized, seekable read/write
descriptor for the **selected existing archive** from Shizuku. The privileged
process opens, identifies and hands off that file without creating or
truncating it; the unprivileged app still parses, extracts, journals and
verifies. Recovery reopens the exact source under the recorded Shizuku UID
and requires the same device/inode and destination. Binder loss or revoked
permission stops the transaction rather than substituting another actor.

| App mode | Protected source behavior |
| --- | --- |
| Shizuku, service UID 2000 or 0 | Uses the existing authorized UserService; permissions and SELinux still apply. |
| Root | Uses the same already-authorized Shizuku broker **only when its actual service UID is 0**. The standalone `su` transport does not provide a pinned descriptor and is not used for low-space writes. |
| SAF, unsupported provider, or system/private storage | Normal extraction only. No fallback to ordinary extraction after starting a low-space job. |

The privileged source allowlist covers regular, single-link ZIP, CBZ or TAR
files under the current user's canonical emulated `Android/data` or
`Android/obb` app folder. The output must be a directly writable, non-protected
directory on the same volume, such as public Downloads. No new Android
permission is requested; enable the existing access mode and authorize
Shizuku first. Elevated jobs keep the valid empty remainder rather than
deleting the source. No archive data is parsed in the privileged process.
The filesystem and SELinux policy may still deny a particular operation.

| Input | Android low-space route |
| --- | --- |
| Single-volume ZIP / ZIP64, stored or deflated | Eligible when preflight accepts the layout, destination and storage. |
| Uncompressed TAR | Eligible for the supported regular-file and directory profile. |
| Compressed TAR, multi-volume, solid 7z/RAR | Use normal extraction; no incremental space reclamation. |

For ZIP encryption, support depends on the scheme and the validation possible
with the supplied password; an encrypted archive is not evidence of support for
all ZIP methods. Links, conflicting paths, and unsupported layouts are not
silently substituted.

The estimate walks entries in physical tail order, accounts for allocated
output blocks, and uses live available space before writing. Publication tries
an atomic no-replace rename, then a hard link, and finally uses an exclusive
copy when required. The offer shows the separate copy-fallback estimate; on
filesystems that need that path, another allocation for the current file may
be required. It never uses a check followed by an overwrite-capable rename.

Active low-space extraction is listed in **Processes**, with byte progress
when the total is known. Tap **Minimize** to leave the extraction dialog and
open that tab without stopping the app-process job.
The row's Pause action requests a safe boundary and remains active until the
worker acknowledges it. This is not an Android foreground-service guarantee;
if Android stops the app, reopen the archive and use the recovery workflow.

Pause stops at a safe boundary once publication begins. The verified outputs
are journaled before cutting the source. Resume binds the archive and the
recorded output directory; an interrupted job must not be directed to the
current picker selection. If an unreadable or abandoned journal blocks work,
the dialog can move a copy of it into private quarantine before clearing the
active marker, with confirmation. That action does not change the archive or
its outputs. To recover a quarantined job, reopen the same source archive,
select the saved journal with its recorded destination, and restore it to
the active slot. This step verifies the evidence without writing to the
archive or outputs and leaves the quarantined copy intact. Resume is a
separate action. A corrupt or unverifiable journal is not activated; a
different inode or storage identity is not accepted by guessing. Before
truncation, **Restore original archive** can put back the old trailer: it
verifies the original length, surviving tail and reconstructible archive
layout, syncs the restored bytes, then clears the active journal. It does not
touch extracted files. After truncation that rollback is refused; it cannot
reconstruct bytes that were already released.

After remount/reboot, a provider may report a different file identity. If
identity cannot be verified, recovery refuses to guess. Do not use the only
copy of an archive for device smoke tests.

## Native implementation and tests

The Rust module is not selected by the Android dialog in this revision. Its
single-volume ZIP path retains the parsed index across batches instead of
reopening a source whose ZIP tail has already been removed. Planning accounts
for all outputs allocated in a batch before crediting reclaimed blocks. Small
entries may share a batch; larger entries do not unnecessarily wait for another
large allocation. A successful retained ZIP remainder is a standard empty ZIP; an empty retained TAR contains its two end blocks. Native calls without a journal preserve the original rather than doing an untracked cut.

Native ZIP recovery has a separately stored original central-directory tail.
It must not be inferred that every interruption leaves a conventional ZIP
readable in place. Compressed TAR decoding does not punch holes in consumed
input: decoder read-ahead is not durable extraction progress. Supported
source-preserving decoding is separate from reclamation.

The split reader and DEFLATE window/index utilities are not proof of split
extraction, decoder restart, or parity with another extractor. Host tests do
not establish filesystem behavior on Android, power-loss durability, or
OEM/provider compatibility.

## Focused verification

From the repository root:

- `cd rust && cargo test --locked --test lowspace`
- `./gradlew :app:testDebugUnitTest --tests '*LowSpaceZipEngineTest'`

Device smoke test, using a disposable archive: extract a nested ZIP via the
inline low-space card, verify the output and its paths, and interrupt and
resume with the same destination. Compare both the output bytes and the
remaining source. Do not test recovery against the only copy of an archive.

For privileged testing, use a disposable ZIP with nested files in an accessible
app-owned test folder under emulated `Android/data` or `Android/obb`; choose
public Downloads on that volume. Check that the source shrinks, the output
hashes match, and the remainder opens. Repeat with Shizuku UID 2000 and
root-started Shizuku UID 0. Interrupt an operation and verify that a different
UID is refused on Resume, while the original authorized actor can continue.
The standalone Root shell and a protected output folder are not part of this
test route.

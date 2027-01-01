# Isolated archive preview: beta acceptance and rollout

Status: **opt-in beta foundation**. Do not turn on the feature by default
merely because a host build, JNI compilation, or unit test passed. This
checklist covers ordinary preview, member reading, private handoff, Verify and Sift archive search; it is not an
extraction or security certification. See [the design and current limits](ISOLATED_ZIP_INSPECTION.md).

## Build and test on disposable devices

Use a clean checkout with the pinned submodule, Android SDK/NDK, Kotlin/Gradle
and Rust toolchains. Build the matching JNI feature from source; do not mix
prebuilt native libraries with this configuration. Use the isolated debug app
ID, rather than overwriting a user's installed KArchiver.

```sh
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest \
  -Pkarchiver.releaseGate=true \
  -Pkarchiver.testMode=false \
  -Pkarchiver.isolatedArchiveInspection=true
```

Alternatively, once the workflow exists on the repository's default branch,
manually run the **Isolated archive preview beta** GitHub Actions workflow.
GitHub requires a manual-dispatch workflow to exist on the default branch;
if it is only present on dev, use the local source-build command above.
It builds the disposable debug APK and matching instrumentation APK from native source and runs the selected host tests. It does not install on a device, publish a release, or access release-signing credentials. A green workflow is not device acceptance.

Select an authorized, disposable emulator or test phone. With the device
explicitly selected, run the positive fixture classes using the project's
Android instrumentation runner. For a checkout with exactly one authorized
device, Gradle can run the classes directly:

```sh
./gradlew :app:connectedDebugAndroidTest \
  -Pkarchiver.releaseGate=true \
  -Pkarchiver.testMode=false \
  -Pkarchiver.isolatedArchiveInspection=true \
  -Pandroid.testInstrumentationRunnerArguments.class=com.kerneldroid.karchiver.data.isolation.IsolatedArchiveFormatParityInstrumentedTest,com.kerneldroid.karchiver.data.isolation.IsolatedArchiveBetaAcceptanceInstrumentedTest,com.kerneldroid.karchiver.data.isolation.IsolatedArchiveReadAcceptanceInstrumentedTest,com.kerneldroid.karchiver.data.isolation.IsolatedSiftAcceptanceInstrumentedTest
```

The additional beta class uses only ordinary generated fixtures in the
test app's private cache: nested folders, empty content, non-ASCII filenames,
and a 2,048-entry ZIP (approximately 4 MiB of uncompressed payload). It
compares each isolated listing with the existing catalog, opens it again,
checks ordinary client cancellation followed by reopen, and compares
SHA-256, length and modification time. The cancellation check proves an
observed cancelled caller and successful reuse; it does **not** itself
measure the exact instant at which the operating system terminates a worker.

The read acceptance class checks both descriptor and repository paths for
ordinary ZIP members (nested UTF-8 filename, binary content and a zero-byte
member), a correct-password encrypted ZIP, and Verify report parity with
the existing JNI implementation on ZIP, 7z, TAR and TAR.GZ. It compares
original file SHA-256, length and modification time after use. These
ordinary fixtures are app-private and generated locally.

The Sift acceptance class checks a direct descriptor result, a two-pass
member-regex/content query, hidden-member filtering, and regular ZIP, TAR and
7z search fixtures through the application scanner. It checks source hashes
before and after; no device-runtime result is inferred from compilation.
The additional cancellation smoke case starts a background content-only query,
cancels its caller, runs catalog and Verify and repeats the query on the same
ordinary archive; it checks the caller's nonzero FD offset and source digest.
It does not prove the exact instant of native dispatch or worker death.
Record any BUSY response during retirement as such, retry only explicitly,
and confirm that a subsequent ordinary operation succeeds; never treat BUSY
as successful search. For a solid 7z, compare selected-member retention to
normal full solid-block decoding; retain the original checksum checks and
measure retained bytes separately from decoded bytes and combined PSS.

Do not count skipped tests as a pass. Do not interpret host compilation as
a device test. On API 26–28 the ordinary preview implementation remains in
use; beta isolation is available only on API 29+.

## Acceptance matrix

| Device/runtime | Required evidence |
| --- | --- |
| API 29, arm64 | All four positive fixture classes pass; normal lifecycle and navigation |
| Current Android, arm64 physical device | All four classes pass; ordinary SAF preview and repeated open/close behavior |
| Current Android, x86_64 emulator | All four classes pass using the matching JNI ABI |
| API 26–28 | Ordinary preview continues to work, with no isolated-feature claim |
| Feature-off build | Preview behavior remains compatible with the existing implementation |
| Representative OEM hardware | Preview and Back/reopen do not leave a stale loading screen; localized transient messages offer explicit same-path retry |

For each supported single-file family, compare the displayed listing
(metadata, names, count, ordering, encrypted state) with an opt-out build
using the **same locally generated, ordinary archive**. Include empty
directories, nested directories, ordinary encrypted fixtures, and a larger
catalog. Record the actual version, ABI, API, device, test class, case count,
result, elapsed time, and whether the source digest remained unchanged.
Also test opening a text member, opening a supported image or other
small file with an external app, and sharing selected ordinary files.
The read-acceptance class includes a bounded private handoff with a nested
and empty member. Confirm actual chooser/share behavior on the device,
including return/back navigation and cleanup. Confirm that an authorized
recipient can open a successfully shared ordinary file after the worker
has retired; a cancelled or failed operation must not grant a partial URI. Record these separately from
ordinary extraction of a tree to a user-selected destination.

Record normal user cancellation/reopen separately. Where ordinary use surfaces a transient failure, confirm the user-visible localized message and explicit retry preserve the same path and that Back still returns correctly. Record whether retry succeeds or remains unavailable, without interpreting retry as a main-process fallback. Measure several cold and
warm preview openings before making performance claims; compare combined app + worker PSS, not app-only memory or summed RSS; if memory or timing
measurements are unavailable, mark them as unavailable rather than estimating.

Also exercise ordinary app-specific storage and an authorized, seekable
Storage Access Framework document using the normal picker. Root, Shizuku,
Nightzuku, and provider-specific permission behavior need separate authorized
testing; local-file fixture success is not evidence for those routes. The
existing operation-specific verification, extraction, editing, ordinary non-archive search, Check
Space and Molt recovery suites must pass independently in the opt-in build.
A preview or isolated Verify report cannot authorize extraction or mutation. An isolated preview result is advisory metadata, not proof that extraction
can safely proceed.

## Release decision

1. Keep the normal release flag off until the matrix above has recorded
   actual device results.
2. Build an explicitly marked opt-in beta from source. Report the feature
   state and supported API range in the beta notes.
3. Collect ordinary-use reports: format, device/API/ABI, preview outcome,
   cancellation/reopen behavior and elapsed time. Do not request private
   archive contents or passwords. Prefer reproducible synthetic examples.
4. Compare the opt-in and opt-out builds before choosing a default. A missing,
   skipped or blocked check leaves the affected acceptance entry incomplete.
5. If ordinary preview, navigation, or lifecycle regresses, stop expansion
   and publish the next build with the flag off while preserving the normal
   engine and on-disk user data. Do not silently retry a selected isolated
   request using the main-process parser.
6. The eventual stable release also requires independent archive-operation,
   release-signing/R8, supported-device, and regression checks.

A suggested beta-report template is provided below (fill only observed data).

```text
Commit / version:
Build feature state:
Device / API / ABI:
Native source build verified:
Positive fixture results (pass/fail/skip):
Normal local and SAF preview:
Localized transient message and same-path retry (if observed):
Large catalog / cancellation / reopen:
Archive source hash unchanged:
Preview timings (sample count, median, range):
Memory measurements (method or unavailable):
Member bytes, Verify and Sift parity (format / pass / fail / skip):
Independent operation checks:
Remaining blockers:
Decision: PASS / FAIL / INCOMPLETE
```

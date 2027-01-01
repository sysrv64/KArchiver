# Isolated archive operations on Android devices

The default live build uses [archive isolation](ISOLATED_ZIP_INSPECTION.md)
on API 29+. This checklist covers preview, member reads, handoff, Verify,
Sift, ordinary extraction, edits and multipart inputs.

## Running the tests

Use a clean checkout with the pinned submodule and Android and Rust
toolchains. The release-gate debug package has its own application ID.
With one authorized disposable device connected, run the following command.

```sh
./gradlew :app:connectedDebugAndroidTest \
  -Pkarchiver.releaseGate=true \
  -Pandroid.testInstrumentationRunnerArguments.package=com.kerneldroid.karchiver.data.isolation
```

The manual **Isolated archive operations** workflow builds the two APKs
and runs host tests. Device instrumentation is a separate step. Check the
runner output for failures and skips.

## Emulator result

All **27 tests** in the isolation package passed with default settings on
Android 17 (API 37, x86_64). The runner reported 73.583 seconds and no
skips. Android process events showed distinct isolated UIDs and worker
exits. This run covered local app storage. API 29, physical arm64, SAF and
elevated storage still need separate checks.

The instrumentation suite covers the following cases.

- Compare catalogs and extracted bytes across 14 formats. Check repeated
  opens, Unicode paths, empty members, encrypted entries, source digests,
  cancellation and rebind.
- Read selected ZIP members, hand off a private batch and compare Verify
  reports with the ordinary ZIP, 7z, TAR and TAR.GZ readers.
- Search ZIP, TAR and 7z fixtures, including a two-pass query, hidden
  entries, cancellation and cursor preservation.
- Extract a 17 MiB payload and select the last member from a 20,000-entry
  ZIP. Refuse unsafe names and unapproved overwrites.
- Open raw ZIP and 7z splits and a real 38-part RAR from a middle volume.
  Check the extracted content and reject missing parts. Only the test APK
  includes the RAR fixture.
- Edit ZIP metadata, add nested directories and save encrypted text.
  Check overlapping edits and preservation of the original on password
  failure. Verify and edit a ZIP with 258 MiB of decoded data.
- List and verify a sparse TAR with a 1 GiB first entry, then read and
  extract only the tail member. This exercises the read budget without
  measuring physical disk throughput.

## Acceptance matrix

| Device/runtime | Required evidence |
| --- | --- |
| API 29, arm64 | All isolation fixture classes pass; normal lifecycle and navigation |
| Current Android, arm64 physical device | All isolation classes pass; ordinary SAF preview and repeated open/close behavior |
| Current Android, x86_64 emulator | All isolation classes pass using the matching JNI ABI |
| API 26–28 | Ordinary preview continues to work, with no isolated-feature claim |
| Diagnostic debug build with isolation disabled | Preview behavior remains compatible with the existing implementation |
| Representative OEM hardware | Preview and Back/reopen do not leave a stale loading screen; localized transient messages offer explicit same-path retry |

For each device, record the build, API, ABI, storage route, test counts,
elapsed time and skipped checks. Use generated fixtures. Keep passwords
and private data out of reports. Measure combined app and worker PSS
before making memory claims.

Check the external chooser, share cleanup, cancellation and explicit retry.
A failed request must grant no partial URI. Confirm that one selected
recipient can still open a successful handoff after the worker exits.
Check seekable SAF documents, rejected pipes, Root, Shizuku and Nightzuku
independently. Include incomplete volumes and source changes during use.

Release signing, R8, Check Space and destructive Molt recovery have their
own release checks. A listing or Verify result cannot authorize mutation.

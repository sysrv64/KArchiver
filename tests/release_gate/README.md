# KArchiver stable-release gate

This is a separate, opt-in developer test runner. It runs a real Android
instrumentation APK against the live KArchiver debug code and Rust JNI archive
backend (not the synthetic Test Mode). It also runs the host fuzz release
profile introduced in the fuzzing commit.

## Requirements and execution

* Python 3.10+; an SDK with adb, aapt and apksigner.
* For automatic build: the project's pinned JDK/Android SDK/NDK, Gradle wrapper,
  Rust Android toolchains and initialized submodule, as in the normal app build.
* A fully booted, unlocked, authorized emulator or real device, API 29+ for
  the complete native-window UI gate; API 28 runs the archive phase but reports
  the complete gate INCOMPLETE. arm64-v8a or x86_64, at least 128 MiB free
  app-specific external space.
  Keep real animation scales positive for the dialog stability tests.
  Swipe Spaces exercises the same full-screen browser on compact and wide viewports.
* The host fuzz campaign has its own prerequisites in tests/fuzz/README.md.
  On hosts without those prerequisites, the combined gate is INCOMPLETE.

From the repository root (the evidence path **must not exist**):

```sh
python3 tests/release_gate/run.py --serial emulator-5554 --out build/gate-emulator
```

For a connected real device, first select the device using `adb devices -l`.
Explicitly consent to installation of the isolated test application:

```sh
python3 tests/release_gate/run.py --serial DEVICE_SERIAL --allow-physical --out build/gate-phone
```

If there is only one device, the serial may be omitted. With multiple devices,
the script refuses to guess. ADB commands are bound to the selected serial and
current Android user. It identifies a confirmed emulator through the system
property, not the serial prefix alone. Keep the device unlocked and avoid
interacting with its UI during tests.

To build APKs separately, or to share them with a second test host:

```sh
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest -Pkarchiver.releaseGate=true -Pkarchiver.testMode=false
python3 tests/release_gate/run.py --serial emulator-5554 --out build/gate-prebuilt \
  --app-apk app/build/outputs/apk/debug/app-debug.apk \
  --test-apk app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
```

For **a disposable API 30+ emulator only**, optionally include the five
incoming/archive-sheet full-app UI cases:

```sh
python3 tests/release_gate/run.py --serial emulator-5554 --disposable-emulator-ui --out build/gate-extra-emulator
```

This separate coverage tier additionally sets and then resets the all-files
app-op for the newly installed isolated app UID only. Its fixtures live in the
test app's own external files directory; it is refused on physical devices even
if --allow-physical is also provided. All-files access is never granted by the
default tier. The separate emulator tier includes actual provider archive
preview/re-entry, external archive option return, verify and Check Space
background/foreground tests. Use it only with a disposable AVD without personal
files.

The property creates the debug-only package
`com.kerneldroid.karchiver.releasegate` and its instrumentation package
`com.kerneldroid.karchiver.releasegate.test`. Normal debug/release variants
remain unchanged; combining the property with synthetic Test Mode is forbidden.
The runner validates package identities, the instrumentation manifest target,
signatures, matching APK signer sets and a real Rust JNI native library for the
device ABI before installing. It refuses to replace an existing gate package
in any Android user profile. The ordinary production app is never installed,
cleared, upgraded, force-stopped or uninstalled. No root, privilege bypass,
global setting changes, default-tier all-files permission grant, device filling, reboot,
or device-wide logcat dump is performed. Fresh installs made by this run are
removed only for the selected Android user, and cleanup uncertainty blocks PASS.

Adjust `--seed` for deterministic fixture bytes, `--suite-timeout`,
`--build-timeout`, and `--fuzz-timeout` (seconds). Host commands have wall-time
and output budgets. `--no-fuzz` or `--archive-only` are useful diagnostics,
but cannot produce a full stable-release PASS.

## What this runs

The exact allowlisted JUnit method identities (not an arbitrary "all tests")
are in run.py. The archive phase runs 25 methods and the UI phase runs 14 methods; the
explicit disposable-emulator tier adds 5 methods.
The gate checks each expected identity, start/completion, status, final runner
code and total; transport exit zero, empty output or one successful test cannot
pass. An assertion failure or explicit app crash is FAIL; a skip, missing
method, unsupported device, interruption or blocked prerequisite is INCOMPLETE.
A test timeout/transport failure keeps its partial log. Both fail and incomplete
are nonzero exits, and the host fuzz phase is separately required.

| Phase | Assertions |
|---|---|
| Real archive backend on Android | Writable ZIP, 7z, RAR, TAR and supported compressed TAR variants; native list/verify/extract, archive edits, descriptor I/O, exact SHA-256 tree and empty directories |
| Independent format oracle | Java-created stored ZIP fixtures extracted by JNI; Java ZIP reader validates native output; filter extracts only selected members |
| Edge names and bounded outputs | Unicode, whitespace, dot-hidden and zero-length files, empty directories, nested long names within filesystem limits; no unexpected paths/nodes |
| Rejection and publication | Invalid/truncated archives, existing destination preservation, bounded path validation, duplicate ZIP names (strict rejection by destructive Molt; deterministic ordinary handling), absent split volume and restored split set, wrong/correct passwords |
| Molt | Read-only estimates under synthetic zero available bytes, bounded entry limit; actual pause between cut batches, reopen journal, resume and exact tree; source retained when required and removed only after success |
| Android filesystem and service | FUSE handling of supported symlink cases, ZIP CRC, descriptor reads; copy/rename/search, foreground service compress/extract queue and cancellation |
| UI | Real Compose/Android dialog window bounds, Check Space result/retry/back, nested folder picker, loading preview back, Swipe Spaces navigation, search and shared clipboard, ordinary/deep search exclusion, cancelled browser initialization |
| Host fuzz | Separate integrated release-profile campaign and machine-readable report |

The selected tests operate on generated fixtures in unique app-private or
app-specific external directories; no arbitrary files supplied from a user
device are extracted, moved, filled or erased. Intentionally excluded from the
default gate: volume-root trash reconciliation, ordinary shared-storage UI
tests that require broad permission (the optional emulator tier covers the
incoming-sheet cases with app-specific fixtures), screenshot/demo-mode tests, OEM root
and Shizuku/Nightzuku privileged flows, destructive actual ENOSPC, system-wide
settings changes, and externally sourced corpora. The synthetic zero-free
space check is an estimate test, **not actual device exhaustion**. A cohesive
stable decision still requires appropriate device/ABI/API/OEM coverage,
privileged and SAF testing on a disposable test setup, release signing/R8
verification, and manual use where instrumentation cannot reproduce an OEM
behavior. A PASS certifies only this defined gate on this particular device and
host fuzz campaign, never universal correctness. No device test result is
inferred from host compilation.

## Evidence and exit status

* `report.json`: overall status, phase statuses, device/API/ABI, animation scales,
  APK IDs, SHA-256, signer digests, seed and elapsed phase durations.
* `archive-tests.json`, `ui-tests.json`: every observed method verdict.
* `*-instrumentation.log`, `build.log` (if built), `adb/`: bounded raw reports.
* `app-logcat.txt`: best-effort isolated-app-UID logs when a device phase fails;
  no unfiltered logcat collection or clearing. Inspect before sharing.
* `fuzz/report.json` and fuzz artifact paths from the integrated runner.

Exit **0 = PASS**, **1 = FAIL**, **2 = INCOMPLETE**. The strict release gate
requires every required phase to pass, with no skipped device cases. The
default UI suite is intentionally not equivalent to a full manual UX run
on every OEM; run this on multiple representative devices. Failed/missing
checks must not be converted to successful results.

Run host-only harness protocol, isolation and timeout tests using:

```sh
python3 -m unittest discover -s tests/release_gate -v
```

Host tests use a mock ADB transport, synthetic APK metadata/signers and local
bounded subprocesses. They do not install anything on real devices.

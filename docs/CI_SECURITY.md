# Build and release trust boundaries

The ordinary build and pull-request jobs are read-only. Build jobs create
unsigned production APKs, run tests and lint, and check compiled manifests.
The build explicitly stages the freshly built native ABI libraries with
`-Pkarchiver.prebuiltNative=true`; Gradle does not register the skipped Cargo
generated-source provider in that mode. Each prebuilt ABI requires only the
nonempty `libkarchiver_rs.so` and a one-ABI debug build advertises only that
ABI. F-Droid always builds native code from source. A one-ABI prebuilt
configuration cannot produce a release. Cargo-ndk also emits the standalone
zesven cdylib because the crate declares both `cdylib` and `rlib`; KArchiver
uses its Rust rlib, linked into the core. The app excludes only this incidental
`libzesven.so` in both build modes and preserves native libraries from Android
dependencies. CI inspects the resulting app APKs for the expected core ABI(s)
and absence of the redundant library. It uses readelf on all packaged native
objects to reject a new dynamic dependency on the excluded library.
The build and emulator jobs enable `isolated-zip-inspection` in Cargo and
check the worker and publication JNI exports in each staged library. Release
variants require archive isolation. The compiled manifest check rejects a
missing, duplicate, exported or non-isolated archive worker. It also checks
that live APKs enable the worker. The disposable debug workflow exercises
the default setting without a feature override.
Release candidates are not restored from a shared runner build cache, and Gradle
does not receive the release signing key or a write-capable GitHub token.

Official branch builds can produce a signed candidate when signing secrets are
configured. The isolated signer checks the package, version, permissions, ZIP
alignment and unsigned state before signing with Android Build Tools 37.0.0.
It does not execute Gradle, Cargo, APK content or a pull-request checkout.
Signing credentials exist only in the signing step; the temporary key file is
deleted on exit. A separate attestation job cannot create releases, and the
publication job has no signing key or OIDC permission.

For a release tag or explicit publication, the signer consumes the
**independently compared unsigned GitHub APK** from the F-Droid verification
job. Publication requires successful build, unsigned comparison, signature and
attestation checks, and the Android instrumentation job. Manual publication
cannot use skip-test flags. A release without credentials fails rather than
silently skipping signing. The tag must point to the built commit when it
already exists. Repository rules should also protect release branches and
tags; workflow conditions are not a substitute for administrator protection.

Screenshot emulator jobs are read-only. The optional screenshot commit job
validates the eight expected WebP outputs and is the only screenshot job with
repository write permission. Its checkout does not persist Git credentials.

## Android APK permission policy

`.github/scripts/check-apk-permissions.py` uses AAPT2 on the compiled manifest
instead of trusting an incomplete source manifest. It requires the exact app
package, requested permission set, legacy maximum API levels and declared
signature-protected AndroidX dynamic-receiver permission. The policy includes
the Nightzuku/Shizuku permissions injected by the published SDK. Extra or missing
permissions, unknown permission records and unreviewed permission attributes
fail the build. Internet access is not permitted.

The check runs for debug, unsigned release, signed candidate, both unsigned
F-Droid verification builds, and debug APKs built for the screenshot emulator.
The instrumentation APK has a separate test application ID and is not treated
as a production package. The local checker also accepts explicit `--variant
testmode` and `--variant releasegate` for their distinct application IDs.

```sh
python3 .github/scripts/check-apk-permissions.py \
    --aapt2 "$ANDROID_HOME/build-tools/37.0.0/aapt2" \
    app/build/outputs/apk/debug/app-debug.apk
```

A new application permission or changed SDK bound requires a deliberate policy
and test update. This is a permission-drift gate, not a complete Android
component, dependency or runtime security audit.

## Coverage and lint

CI publishes Rust LCOV reports from instrumented **host** tests and JaCoCo
reports from the ordinary Android JVM unit-test suite. A separate targeted
JNI regression gate uses an explicitly built Linux host library (not either
Android ABI library). Inability to load the requested library fails that gate.
The no-native error contract is also checked in a separate JVM invocation. These reports do not measure Android JNI
execution, instrumentation/device tests, or archive performance. They are
not a release-quality percentage target; obtain a baseline before defining
useful per-module thresholds.

```sh
(cd rust && cargo build --locked --lib)
./gradlew :app:createDebugUnitTestCoverageReport -Pkarchiver.unitCoverage=true
./gradlew :app:testDebugUnitTest "-Pkarchiver.hostNativeDir=$PWD/rust/target/debug" \
  --tests '*MoltNativeMetadataTest' --tests '*MoltXzProjectionTest' \
  --tests '*MoltPartialAllocationTest' --tests '*MoltPartialGzipTest' \
  --tests '*MoltPartialGzipCrashTest' --tests '*MoltPartialFrameTest' \
  --tests '*CheckSpaceNativeRoundTripTest'
cd rust
rustup component add llvm-tools-preview
cargo install cargo-llvm-cov --version =0.9.4 --locked
cargo llvm-cov --locked --lcov --output-path coverage.lcov -- --skip benchmark_all_core_formats
```

Android unit coverage is opt-in outside CI; it does not instrument production
APKs. The notification permission check is an error and posting paths explicitly
test the runtime grant. Three existing Compose localization/plural diagnostics
are reported as warnings instead of being hidden during their separate cleanup.
They remain visible in the uploaded lint report.

## Metadata automation

No `pull_request_target` workflow is used for triage or project synchronization.
PR triage is automatic only for same-repository submissions from trusted
contributors; fork PRs can be reviewed with an existing maintainer
`@github-actions` comment command. The bot processes a default-branch checkout
and comment requests are gated to maintainers, with its own live API permission
check. Its agent is comment-only; comment-driven workflow dispatch is disabled.

Project synchronization and conventional PR labels are reconciled on the default
branch twice an hour (subject to GitHub scheduling) and manually through
`workflow_dispatch`. Issue creation still triggers synchronization. The sweep
covers open fork PRs without running any of their checkout or code and does not
change the status of existing project items. It queries GitHub metadata with
separately scoped credentials.

These gates are not a claim of hosted CI execution, device validation, or F-Droid
approval.

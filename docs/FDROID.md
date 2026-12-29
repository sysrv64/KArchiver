# F-Droid preparation

KArchiver is not yet listed by F-Droid. This is a maintainer-side preparation
and an unsigned, source-only build path. No inclusion request has been filed.
Keep the existing package ID. Do not claim acceptance or reproducibility
before F-Droid's own review and an independently compared build.

## Source and licensing

The installable application is GPL-3.0-only. The Rust archive core retains
Apache-2.0; Apache-2.0 is compatible with GPLv3. Third-party components keep
their original notices. The F-Droid metadata field describes the overall
installable binary, not every source-file license.

The independently hosted `karchiver-tools` submodule needs its own public
GPL-3.0-only grant. Apply its separate licensing patch to that repository,
publish the commit there, then update and commit the KArchiver submodule
gitlink to that publicly accessible commit. Do not point the public project at
an unpublished local object. Verify the pinned revision in a fresh recursive
clone.

The Nightzuku 13.2.5 client/provider and their aidl/shared dependencies are
available from Maven Central under MIT, with source at
https://github.com/kerneldroid/nightzuku-api. The official Material Symbols
assets are Apache-2.0 (see NOTICE). The app uses public Google Maven and
Maven Central; local Nightzuku artifacts are available only with the explicit
developer-only `-Pkarchiver.localNightzuku=true` switch, which F-Droid mode
rejects. No Google Play Services, Firebase, analytics, proprietary SDKs, or
runtime network permission are intentionally used. The optional elevation
providers are not mandatory for normal file management.

## Build an unsigned release

Use a disposable Linux checkout, OpenJDK 21, Android SDK command-line tools
with accepted licenses, and Git. Use the versions pinned in the project
(Gradle wrapper, AGP, Kotlin, Rust, SDK 37.2, build-tools 37.0.0, NDK
28.2.13676358, cargo-ndk). Do not fall back to a different SDK or substitute
native binaries downloaded from a release. F-Droid's toolchain availability
still needs to be checked when submitting.

```sh
git clone --recurse-submodules https://github.com/sysrv64/KArchiver.git
cd KArchiver
git checkout --detach <full-release-commit>
git submodule update --init --recursive
python3 fdroid/metadata.py --check
# On Debian or equivalent, provide rustup, a C compiler and pkg-config.
bash fdroid/setup-toolchain.sh
./gradlew :app:assembleRelease -Pkarchiver.fdroid=true --no-daemon
```

The build uses the same live application code as regular releases; it ignores
developer signing credentials and local dependency overrides in F-Droid mode.
The source-only Cargo task builds both JNI architectures with Cargo.lock and
places native libraries in Gradle's generated-source directory. No signature
or prebuilt .so is required. Expected output:
`app/build/outputs/apk/release/app-release-unsigned.apk`.

Use `apkanalyzer manifest permissions` on the actual APK (including merged
dependency manifests), inspect its native libraries (arm64-v8a and x86_64),
and verify that it does not contain a signing block. Run upstream tests in an
unmodified checkout. The official F-Droid recipe removes only archive fixtures
under test resources and Rust tests/data; these are not production libraries.
The scanner flags .zip, .gz and .bin files even when they are regression
fixtures. Do not globally disable the scanner or allowlist the source tree.

## Continuous verification on GitHub

The existing signed GitHub release remains unchanged. On release tags and
manual publishing requests, `.github/workflows/build.yml` also calls
`fdroid-check.yml` as a separate, read-only verification job. The reusable
workflow can be dispatched manually on a source revision before submitting.
It requires the publicly licensed and pinned Tools submodule.

Two clean runners independently build the same production package from source
with identical pinned SDK, NDK, Rust and Gradle; one uses ordinary GitHub mode
and one uses F-Droid mode. Neither receives signing credentials or a cached
build output. The resulting unsigned APKs are retained as CI artifacts for
seven days, not attached to GitHub Releases. The comparison checks the
SHA-256 of the actual APK bytes and diagnoses differences without modifying
either APK. It also checks package ID, version, exact native ABIs and the
absence of signing blocks. A mismatch fails this separate verification;
the existing publishing workflow does not depend on its completion.

This is a useful independent-build gate on GitHub, not a substitute for
F-Droid's own scanner, buildserver and signed-APK comparison. Before
declaring reproducibility, compare the real upstream signed release to the
official F-Droid build using their recommended tools and public signer.

## Generate review metadata

Store descriptions, screenshots, icon and changelog in
`fastlane/metadata/android/en-US/`. The screenshots are conversions of the
existing emulator showcase images. To create the separate fdroiddata metadata:

```sh
python3 fdroid/metadata.py --ref HEAD > /tmp/com.kerneldroid.karchiver.yml
```

The generated draft is intentionally disabled, with update checks disabled
until the stable release naming and availability have been verified. It uses
current fdroiddata categories and canonical build-field order, and always records an immutable
Git commit, version and actual NDK. It includes submodule checkout, source-only
native build setup, and deletion of test-only binary archives for the F-Droid
build. No source is edited by this command. Do not add it to fdroiddata or
open a merge request until the maintainer is ready.

For a test, copy the generated file into a local fdroiddata
`metadata/com.kerneldroid.karchiver.yml`, keep the local test checkout isolated,
then use the official tooling (`fdroid lint`, `fdroid rewritemeta`,
`fdroid scanner`, `fdroid build --test`). The candidate is disabled:
temporarily enable its build only in the local review checkout after checking
the blockers below; do not use scanner bypass options.

## Before publication

- [ ] Public, reachable immutable release commit and version tag matching
  the APK version/code; public pinned, licensed tools submodule.
- [ ] Confirm source and asset license provenance; inspect all resolved
  transitive Gradle/Cargo dependencies and the merged release manifest. The
  source preflight is intentionally not a substitute for the official scanner.
- [ ] Confirm the SDK, NDK, Gradle and Rust versions are supported by the
  current F-Droid buildserver, install them from approved public sources, and
  build the unmodified production app from source on a clean builder.
- [ ] Determine eligibility under the current inclusion policy, including
  its public-development history requirement (six months unless an exception
  applies). Do not assume stars or downloads automatically meet it.
- [ ] Establish reproducibility **before choosing the distribution signature**.
  Build twice from the exact release commit with independent clean workspaces
  and the pinned tools; match Rust target/cargo home/build paths or normalize
  paths where needed, then compare APK contents and use F-Droid's actual
  verification tooling. Native output, build IDs, compiler versions and host
  paths can differ. Do not add `Binaries` or `AllowedAPKSigningKeys` based
  on an untested artifact, fake checksum or a private signing key.
- [ ] If upstream reproducible signing is verified, reviewers can configure
  `Binaries` and the verified public SHA-256 certificate fingerprint so
  existing GitHub installs can update. Otherwise F-Droid will sign with
  a different key; users cannot update an APK signed with the other key in
  place. Never distribute signing keys.
- [ ] Run real scanner/lint/build; test actual APK behavior and optional
  permissions. Ordinary operation does not require root; elevation and APK
  installs are user-selected. Do not add `RequiresRoot` or an Anti-Feature
  without the relevant evidence. Keep the Molt beta safety warning visible.
- [ ] Only after a tagged stable release and review, remove the draft
  disable reason and consider `AutoUpdateMode: Version`. Restrict automatic
  update checks to stable version tags; never auto-publish arbitrary dev
  branch commits. For the inclusion MR use the full commit SHA, not the tag.

## Lessons from actual fdroiddata reviews

- [KeyTab !50822](https://gitlab.com/fdroid/fdroiddata/-/merge_requests/50822):
  an optional AGP dependency-information block in the APK signature caused the
  APK check to fail. Both APK and bundle dependency-information embedding are
  now disabled in KArchiver, including upstream GitHub builds. This does not
  disable APK cryptographic signing.
- [LEVYRA !50350](https://gitlab.com/fdroid/fdroiddata/-/merge_requests/50350):
  four unused prebuilt native libraries in a separate source tree still
  triggered the scanner. KArchiver's F-Droid mode generates native code
  from the locked Rust source, and excludes developer-staged JNI files.
- [FitBuddy !43406](https://gitlab.com/fdroid/fdroiddata/-/merge_requests/43406/commits):
  unused proprietary dependencies still failed scanning, and minification
  introduced a launch crash specific to the distribution flavor. Scan the
  actual resolved dependencies and test the minified build, not just debug.
- [XNotes #3947](https://gitlab.com/fdroid/fdroiddata/-/work_items/3947):
  a baseline profile produced a reproducibility mismatch. Compare independent
  clean APK builds before modifying any profile or signing settings; do not
  remove optimizations speculatively.
- [Oubliettes !50944](https://gitlab.com/fdroid/fdroiddata/-/merge_requests/50944/reports):
  the release recipe must point at an immutable full commit hash and report
  all pipeline warnings. Our metadata generator pins an exact revision and
  intentionally emits a local disabled draft, not a submission-ready MR.

Additional project-specific examples:
- [Hatch !59614](https://gitlab.com/fdroid/fdroiddata/-/merge_requests/59614):
  its first pipeline failed build, schema, canonical metadata and update checks.
  The successful revision fixed metadata ordering, removed test-only archives,
  and disabled the unverified update rule. Keep our review draft's update
  checks disabled until a stable tag pattern is validated. The MR was later
  closed for incomplete submission template and maintenance history, not
  because the corrected pipeline failed. Check the current inclusion policy,
  not a particular reviewer's age threshold.
- [XFiles !58477](https://gitlab.com/fdroid/fdroiddata/-/merge_requests/58477):
  the initial APK build passed, but canonical metadata failed until a final
  newline was added. The F-Droid variant also leaves out the non-free
  Junrar dependency. KArchiver's locked RAR dependency is rars 0.13.3,
  licensed Apache-2.0, not Junrar or UnRAR. Full dependency and builder
  verification is still required. Reviewers also flagged test-archive scanner
  warnings, the generated NDK path, and Markdown in store descriptions.
  Keep store text plain or supported HTML; list only real features, and test
  optional elevation and notifications on actual devices.

References:
- [Inclusion policy](https://f-droid.org/docs/Inclusion_Policy/)
- [Submitting guide](https://f-droid.org/docs/Submitting_to_F-Droid_Quick_Start_Guide/)
- [Build metadata reference](https://f-droid.org/docs/Build_Metadata_Reference/)
- [Build instructions](https://f-droid.org/docs/Building_Applications/)
- [Store listing assets](https://f-droid.org/docs/All_About_Descriptions_Graphics_and_Screenshots/)
- [Reproducible builds](https://f-droid.org/docs/Reproducible_Builds/)
- [GPLv3 compatibility](https://www.gnu.org/licenses/quick-guide-gplv3.html)
- [Example source-built Android/Rust recipe](https://gitlab.com/fdroid/fdroiddata/-/blob/master/metadata/com.stegpony.android.yml)
- [Example reviewer feedback: release tag/commit alignment](https://gitlab.com/fdroid/fdroiddata/-/merge_requests/51962)

# Native archive quality campaigns

This opt-in harness tests this repository's native engine using synthetic inputs generated locally. It does not download archives from users, test other apps, or mutate installed applications. Run on a disposable Linux development/CI machine, not on a phone or in a folder containing user data.

## Requirements

Python 3.11+, Rustup, C/C++ build tools; the fuzz toolchain is independent from production Rust. Install the pinned tools:

```sh
rustup toolchain install nightly-2026-12-28 --profile minimal --component rust-src
cargo +nightly-2026-12-28 install cargo-fuzz --version 0.13.2 --locked
```

The fuzz lock includes exactly the production crate dependency versions plus fuzz infrastructure. The runner rejects a mismatched production lock or a lock rewritten during the run. The compiler uses cargo-fuzz's default AddressSanitizer, debug assertions and overflow checking; no sanitizer findings are discounted.

```sh
python3 tests/fuzz/run.py --profile smoke --output build/fuzz-smoke
python3 tests/fuzz/run.py --profile release --output build/fuzz-release
python3 -m unittest discover -s tests/fuzz -v
```

For replay of a failed synthetic input produced by this harness, use the matching target and that run’s retained file with the [standard cargo-fuzz reproduction command](https://rust-fuzz.github.io/book/cargo-fuzz/tutorial.html). Keep the original seed and dependency-lock digest with the run report. Reproduction is local only.

Use a new output directory for each run. Default reproducible seed: 20261229 (`--seed`). The output has actual execution counts, limits, tool version, source revision, generated seed digests, logs, and a JSON machine verdict. `PASS` means all three targets reached their profile's minimum executions, without a failing exit or failure artifact. `FAIL` means a test failed; `INCOMPLETE` means requirements or time budget were not met. The release profile is not a promise every possible archive was tested.

| Target | What it actually tests | Smoke | Release |
|---|---|---:|---:|
| `pure_contracts` | format identification, relative filename normalization, CRC streaming and byte-search invariants checked against an independent oracle | 500 | 100,000 |
| `archive_roundtrip` | 14 supported native encoder formats, ordinary generated input content, nested/empty/Unicode files, verification and exact extracted tree and bytes | 60 | 3,000 |
| `archive_read` | read-only listing, verification, Sift and Molt inspection of locally generated corpus and coverage-guided variations; input bytes must remain unchanged | 150 | 25,000 |

All round-trip formats have explicit seed selectors. The separate reader corpus has independently generated ZIP, TAR, gzip, bzip2 and xz variants plus checked-in RAR test data; 7z, Zstd and LZ4 decoders are covered by generated round trips, but do not have independent seed archives in the reader corpus. Mutated reader inputs are never extracted or reclaimed. Disk operations are limited to per-case temporary directories; outputs are bounded by native `Limits` values, per-input runtime, input length and libFuzzer RSS cap. For stronger isolation and OS-level disk/process limits, run in an ephemeral CI worker or dedicated development VM. Do not direct campaigns at third-party services or real personal files. Android FUSE, JNI interaction and user workflows require the separate Android release-gate suite.

The workflow `.github/workflows/fuzz.yml` runs smoke on relevant pull requests and exposes a manual release campaign. A smoke result alone cannot qualify a release.

References: [Rust Fuzz Book](https://rust-fuzz.github.io/book/cargo-fuzz.html), [cargo-fuzz](https://github.com/rust-fuzz/cargo-fuzz).

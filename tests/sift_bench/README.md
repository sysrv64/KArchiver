# Sift host benchmark

Compare the baseline and the candidate against the **same** disposable corpus. This measures real Kotlin parser, traversal, match logic, cache, JNI and Rust codecs. Host adapters implement direct filesystem listing and the old JSON-to-objects mapping, not Android SAF, elevated access, Compose, device flash or UI latency. No Android SDK, emulator, networking or production data is needed once dependencies are installed.

## Reproduce

Prerequisites: Rust pinned by the repository, Python 3.9+, Info-ZIP's `zip`, JDK 21, Kotlin JVM compiler on a Java classpath. Put the following Maven jars in `$JARS` with the artifact name only (for example `kotlin-stdlib.jar`): `org.jetbrains.kotlin:{kotlin-compiler,kotlin-stdlib,kotlin-build-tools-api,kotlin-script-runtime}:2.4.21`, `org.jetbrains.kotlin:kotlin-reflect:1.6.10`, `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.8.0`, `org.jetbrains:annotations:24.1.0`, `org.json:json:20250517`, `junit:junit:4.13.2`, `org.hamcrest:hamcrest-core:1.3`. These are only host harness dependencies.

Use a clean baseline checkout at `9122b84d3a92391750ab2989c7b5808bd6904999` and the patched checkout. Run from the latter:

```sh
H="$PWD/tests/sift_bench"
BASE=/path/to/original
NEXT="$PWD"
W=$(mktemp -d)
for v in base next; do
  if [ "$v" = base ]; then repo="$BASE"; mode=baseline; else repo="$NEXT"; mode=candidate; fi
  "$H/build.sh" "$repo" "$mode" "$W/target-$v" "$W/driver-$v"
  "$H/host/build.sh" "$repo" "$JARS" "$W/$v.jar"
done
python3 "$H/fixtures.py" "$W/corpus" "$W/driver-base"
python3 "$H/measure.py" "$W/corpus" "$W/base.jar" "$JARS" "$W/target-base/release" "$W/driver-base" \
  --compare "$W/next.jar" "$W/target-next/release" "$W/driver-next"
java --add-opens java.base/java.io=ALL-UNNAMED -Djava.library.path="$W/target-next/release" \
  -cp "$W/next.jar:$JARS/*" com.kerneldroid.karchiver.data.search.JniProbeKt "$W/corpus"
java -cp "$W/next.jar:$JARS/*" org.junit.runner.JUnitCore \
  com.kerneldroid.karchiver.data.search.FileSearchTest com.kerneldroid.karchiver.data.search.ContentSearchTest \
  com.kerneldroid.karchiver.data.search.SiftQueryTest com.kerneldroid.karchiver.data.search.SiftArchiveScannerTest
```

Linux is required for the descriptor-leak check. Each query runs in four fresh processes per variant, with alternating A/B order: first lookup of the target after eight warm-up operations on a separate ZIP, then six repeated lookups in the same process. Medians are reported in milliseconds; this is an empty **application** index, not eviction of kernel page cache. `first_hits` / `warm_hits` count matching **outer archives**. Cancellation is measured separately in the native driver: request after 1 ms, time until the native call returns, median of calls still in flight; `NA` means the request already finished. The original engine has no Sift-specific token, so the baseline cannot interrupt that outstanding call. Never interpret that baseline latency as successful cancellation.

Archives contain the same 768 small texts (two different entries hold the two terms), a 2 MiB binary, a binary with a text suffix and a 2,000,000-byte oversized text. Per-entry cap: 256 KiB; candidate decoded budget: 16 MiB. Also test a separate passworded ZIP and a truncated ZIP. Payload generation is seeded; container timestamps and the passworded ZIP's randomized encryption header can vary between regenerations. Matching the second term alone is not sufficient for a hit. The appendix driver provides `content`, `names` and `cancel` modes for isolating backend costs; it does not emulate Kotlin cache hits.

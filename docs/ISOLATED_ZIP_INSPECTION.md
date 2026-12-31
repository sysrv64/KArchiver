# Experimental Android ZIP inspection sandbox

This optional patch is a testable, narrow step toward moving archive parsing
behind an Android isolation boundary. It is **not a production security
claim** and does not change Molt, archive creation, extraction, passwords,
editing, verification, content search, or other format dispatchers.

## Opt-in and test

Use the disposable live-code debug application so the installed release is
not replaced:

```sh
./gradlew :app:connectedDebugAndroidTest \
  -Pkarchiver.releaseGate=true \
  -Pkarchiver.isolatedZipInspection=true \
  -Pandroid.testInstrumentationRunnerArguments.class=com.kerneldroid.karchiver.data.isolation.IsolatedZipInspectionInstrumentedTest
```

The property is false by default. The isolated service is absent from the
release manifest and disabled in ordinary debug builds. The extra native
ZIP-only JNI entry is compiled only with the opted-in Cargo feature.
Release variants are disabled in an opted-in configuration.

The first route supports password-free metadata preview of local, already
accessible regular single-file classic ZIP archives (API 29 or later),
limited to 16,384 entries and a 2 MiB central directory. The app preselects
this scope by bounded, fixed-field end-record inspection and a bounded
classic split-sibling check. ZIP64, split, large catalogs, password requests,
non-ZIP and alternate storage routes retain their existing dispatcher.
This is intentionally not broad malicious-archive protection: unsupported
inputs are not isolated yet.

The selected route opens one read-only descriptor, binds a nonexported
isolated-UID service with a unique instance, transfers only that descriptor
and a write-only response pipe, and calls the existing native ZIP catalog
backend without any path resolver or input spooling. Application startup
does not initialize settings, elevation, logs, tasks or caches in the isolated
process. The worker and caller check the descriptor and detect concurrent
size/mtime/ctime changes, an advisory check rather than content immutability.

The pipe carries a versioned, bounded typed metadata response (16 MiB,
bounded entry and name counts). Binder does not carry archive data, paths,
passwords, or arbitrary file operations. The parent validates the response
and never consumes unbounded worker JSON. Cancellation, timeout, worker
death, malformed responses and selected-route errors fail closed, without
retrying the selected input in the main process. A worker watchdog and
unbind terminate the dedicated isolated process.

## Promotion requirements

The JVM unit tests cover admission and wire framing with synthetic data.
The actual API 29+ instrumentation fixture checks descriptor transfer into
an OS-isolated service, matching ordinary and isolated preview output,
repeat worker creation, intact source bytes, and split routing. It must run
successfully on stock Android API 29 and a current Android API (including
OEM devices) before any default activation. Actual Android isolation cannot
be verified by Kotlin/JVM tests, a host native build or manifest inspection.
Record startup latency, cancellation and process death behavior on devices
before enabling this route by default; extend format/descriptor parity with
similarly strict bounds before widening the protected scope.

# Storage Access Framework: optional provider regressions

Use a disposable checkout of KArchiver and a matching sibling karchiver-tools.
The tests use a temporary directory, a synthetic DocumentsProvider and the
Android framework shadows in Robolectric 4.18.1. No device, network provider,
user documents or expanded permissions are involved. The first test exercises
create/query/read/write/rename/delete without application code. The adapter
only translates the legacy query contract used by the resolver shadow.

To keep the normal build free of Robolectric dependencies, run this from the
root of the disposable copy only:

```sh
set -eu
dest=app/src/test/java/com/kerneldroid/karchiver/data/storage
mkdir -p "$dest"
cp tests/provider/SafWorkflowUiTest.kt "$dest"/
cat >> app/build.gradle.kts <<'KTS'

android.testOptions.unitTests.isIncludeAndroidResources = true
dependencies { testImplementation("org.robolectric:robolectric:4.18.1") }
tasks.withType<Test>().configureEach {
    maxHeapSize = "512m"
    System.getProperty("robolectric.dependency.dir")?.let {
        systemProperty("robolectric.dependency.dir", it)
    }
}
KTS
./gradlew -Pkarchiver.tools.dir=../karchiver-tools/karchiver-text \
  :app:testDebugUnitTest --tests '*SafWorkflowUiTest*'
```

Use an **absolute** path to the Tools module if your Gradle project layout
differs. Online runs can download the Android test runtime, or supply
`-Drobolectric.dependency.dir=/absolute/path/to/jars` with pre-cached
instrumented Android SDK 35 and 37 JARs. Expected: 12 cases at each API,
24 in total. Real content providers may handle delay, rename, concurrent
changes, and permissions differently. The separate on-device
`StorageProviderInstrumentedTest` is still recommended.

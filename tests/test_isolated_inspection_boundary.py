"""Guard the configuration and operation boundary; actual IPC requires Android."""
from pathlib import Path
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / "app"
MAIN = APP / "src" / "main"
BASE = MAIN / "java" / "com" / "kerneldroid" / "karchiver"
ANDROID = "{http://schemas.android.com/apk/res/android}"


class IsolatedInspectionBoundaryTest(unittest.TestCase):
    def test_service_is_private_and_isolated(self):
        root = ET.parse(MAIN / "AndroidManifest.xml").getroot()
        service = next(
            service for service in root.findall("application/service")
            if service.get(ANDROID + "name") == ".data.isolation.IsolatedZipInspectionService"
        )
        self.assertEqual(service.get(ANDROID + "exported"), "false")
        self.assertEqual(service.get(ANDROID + "isolatedProcess"), "true")
        self.assertEqual(service.get(ANDROID + "enabled"), "${isolatedZipInspectionEnabled}")

    def test_feature_default_and_matching_native_source(self):
        build = (APP / "build.gradle.kts").read_text()
        self.assertIn("val isolatedZipInspection = isolatedArchiveProperty ?: legacyIsolationProperty ?: !testMode", build)
        self.assertIn('listOf("--features", "isolated-zip-inspection")', build)
        self.assertIn('manifestPlaceholders["isolatedZipInspectionEnabled"] = isolatedZipInspection.toString()', build)
        self.assertIn('buildConfigField("boolean", "ISOLATED_ZIP_INSPECTION", isolatedZipInspection.toString())', build)
        release_variants = build.split('beforeVariants(selector().withBuildType("release"))', 1)[1].split('onVariants', 1)[0]
        self.assertIn("!isolatedZipInspection", release_variants)
        self.assertRegex(build, r'require\(!fdroidBuild \|\| \([^\n]*isolatedZipInspection')

    def test_prebuilt_native_ci_enables_worker(self):
        for filename in ("build.yml", "emulator.yml"):
            workflow = (ROOT / ".github" / "workflows" / filename).read_text()
            cargo_ndk = next(line for line in workflow.splitlines() if "cargo ndk -t " in line)
            self.assertIn("--features isolated-zip-inspection", cargo_ndk, filename)

    def test_display_result_not_used_for_extraction_conflict(self):
        operations = (BASE / "presentation" / "browser" / "BrowserArchiveActions.kt").read_text()
        self.assertNotIn("repository.previewArchive(", operations)
        self.assertEqual(operations.count("repository.previewArchiveForConflict("), 2)
        dispatch = (BASE / "data" / "ArchiveInspectEditOps.kt").read_text()
        self.assertIn("if (isolatedArchiveInspectionEnabled())", dispatch)
        self.assertIn("return@withContext runCatchingCancellable", dispatch)
        self.assertIn("inspectArchiveThroughAuthorizedRoute", dispatch)

    def test_beta_job_is_disposable_source_build(self):
        workflow = (ROOT / ".github" / "workflows" / "isolated-inspection-beta.yml").read_text()
        self.assertIn("workflow_dispatch:", workflow)
        self.assertIn("contents: read", workflow)
        self.assertIn("persist-credentials: false", workflow)
        self.assertIn("-Pkarchiver.releaseGate=true", workflow)
        self.assertNotIn("-Pkarchiver.isolatedArchiveInspection=", workflow)
        self.assertIn(":app:assembleDebugAndroidTest", workflow)
        self.assertNotIn("prebuiltNative=true", workflow)
        self.assertNotIn("assembleRelease", workflow)
        self.assertNotIn("secrets.", workflow)

    def test_read_operations_use_the_shared_authorized_route(self):
        route = (BASE / "data" / "ArchiveIsolationRoute.kt").read_text()
        self.assertIn("IsolatedZipInspector.readEntryDescriptor", route)
        self.assertIn("IsolatedZipInspector.verifyDescriptor", route)
        self.assertIn("withAuthorizedIsolatedArchive", route)
        dispatch = (BASE / "data" / "ArchiveInspectEditOps.kt").read_text()
        self.assertIn("verifyArchiveIsolated(archive, password, elevated, elevationMode)", dispatch)
        editor = (BASE / "data" / "KArchiverTextBackend.kt").read_text()
        self.assertIn("repository.readArchiveMemberIsolated(", editor)
        self.assertIn("editArchiveIsolated(canonArchive", editor)
        extract = (BASE / "data" / "ArchiveRepositoryOps.kt").read_text()
        self.assertIn("extractIsolated(archive, destDir", extract)
        self.assertIn("editArchiveIsolated(archive, password, taskId", dispatch)
        explorer = (BASE / "presentation" / "browser" / "ArchiveExplorerScreen.kt").read_text()
        self.assertIn("handoff && isolatedArchiveInspectionEnabled()", explorer)
        self.assertIn("vm.stageIsolatedHandoff(paths, dir)", explorer)

    def test_worker_has_only_fd_and_shared_memory_contract(self):
        aidl = (MAIN / "aidl" / "com" / "kerneldroid" / "karchiver" / "data" / "isolation"
                / "IIsolatedZipInspection.aidl").read_text()
        self.assertIn("oneway interface", aidl)
        self.assertIn("ParcelFileDescriptor[] inputs", aidl)
        self.assertIn("@nullable ParcelFileDescriptor scratch", aidl)
        self.assertNotIn("resultPipe", aidl)
        worker = (BASE / "data" / "isolation" / "IsolatedZipInspectionService.kt").read_text()
        self.assertIn("RustBridge.runArchiveWorker", worker)
        self.assertIn("ownerCalling()", worker)
        self.assertIn("lifetime.admit(now())", worker)
        self.assertIn("request.transaction != (scratch != null)", worker)
        self.assertIn("linkToDeath(clientDied, 0)", worker)
        self.assertIn("ZipInspectionDescriptor.readOnlyRegular(it)", worker)
        self.assertIn("ZipInspectionDescriptor.unchanged", worker)
        self.assertNotIn("listArchiveDetailed", worker)
        self.assertNotIn("parsePreviewJson", worker)
        self.assertIn("SharedMemory.unmap(mapping)", worker)
        self.assertIn("memory.setProtect(OsConstants.PROT_READ)", worker)


if __name__ == "__main__":
    unittest.main()

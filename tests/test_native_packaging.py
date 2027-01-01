"""Native APK packaging contract; APK and readelf fixtures use no Android SDK."""
from __future__ import annotations

import importlib.util
import tempfile
import unittest
import warnings
from pathlib import Path
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location(
    "check_native_packaging", ROOT / ".github/scripts/check-native-packaging.py"
)
assert spec and spec.loader
policy = importlib.util.module_from_spec(spec)
spec.loader.exec_module(policy)


class NativePackagingTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.apk = Path(self.temp.name) / "app.apk"

    def fixture(self, *extra, abis=policy.ABIS, omit_core_for=None, core_data=b"test-so"):
        with ZipFile(self.apk, "w") as archive:
            for abi in abis:
                if abi != omit_core_for:
                    archive.writestr(f"lib/{abi}/{policy.CORE}", core_data)
                archive.writestr(f"lib/{abi}/libandroidx.graphics.path.so", b"not-the-engine")
                archive.writestr(f"lib/{abi}/libdatastore_shared_counter.so", b"keep-me")
            for path in extra:
                with warnings.catch_warnings():
                    warnings.simplefilter("ignore", UserWarning)
                    archive.writestr(path, b"extra")

    def check(self, abis=policy.ABIS):
        with ZipFile(self.apk) as archive:
            return policy.native_inventory(archive, abis)

    def test_both_abis_need_only_core_and_keep_transitive_libraries(self):
        self.fixture()
        self.assertEqual(len(self.check()), 6)

    def test_single_abi_debug_needs_no_second_abi(self):
        self.fixture(abis={"x86_64"})
        self.assertEqual(len(self.check({"x86_64"})), 3)
        with self.assertRaisesRegex(ValueError, "Unexpected native ABIs"):
            self.check()

    def test_missing_core_rejected_even_with_other_native_dependencies(self):
        self.fixture(omit_core_for="arm64-v8a")
        with self.assertRaisesRegex(ValueError, "Missing KArchiver Rust core"):
            self.check()

    def test_unexpected_abi_rejected(self):
        self.fixture("lib/armeabi-v7a/libother.so")
        with self.assertRaisesRegex(ValueError, "Unexpected native ABIs"):
            self.check()

    def test_accidental_zesven_cdylib_rejected(self):
        self.fixture("lib/arm64-v8a/libzesven.so")
        with self.assertRaisesRegex(ValueError, "unused libzesven.so"):
            self.check()

    def test_empty_or_duplicate_native_payload_rejected(self):
        self.fixture(core_data=b"")
        with self.assertRaisesRegex(ValueError, "empty native"):
            self.check()
        self.fixture(f"lib/arm64-v8a/{policy.CORE}")
        with self.assertRaisesRegex(ValueError, "duplicate native"):
            self.check()

    def test_dynamic_dependency_on_excluded_cdylib_rejected(self):
        output = "0x0000000000000001 (NEEDED)             Shared library: [libzesven.so]"
        with self.assertRaisesRegex(ValueError, "dynamically requires excluded"):
            policy.check_linkage(output, "lib/arm64-v8a/libother.so")

    def test_dynamic_system_and_legitimate_dependency_names_allowed(self):
        policy.check_linkage(
            "0x0000000000000001 (NEEDED)             Shared library: [libc.so]\n"
            "0x0000000000000001 (NEEDED)             Shared library: [libother.so]",
            "lib/x86_64/libkarchiver_rs.so",
        )
        policy.check_linkage("There are no dynamic dependencies.", "library")

    def test_unrecognized_readelf_needed_record_fails(self):
        with self.assertRaisesRegex(ValueError, "Unrecognized readelf"):
            policy.check_linkage("(NEEDED) changed output format", "library")

    def test_gradle_prebuilt_admission_and_apk_exclusion_agree(self):
        script = (ROOT / "app/build.gradle.kts").read_text()
        prebuilt = script.split("val prebuiltAbis =", 1)[1].split("val releaseKeystore", 1)[0]
        self.assertIn(policy.CORE, prebuilt)
        self.assertNotIn(policy.UNUSED_CDYLIB, prebuilt)
        self.assertIn("abiFilters += if (prebuiltNative) prebuiltAbis", script)
        self.assertIn('excludes += "**/libzesven.so"', script)
        self.assertIn("prebuiltNative && prebuiltAbis.size != 2", script)

    def test_every_app_apk_workflow_checks_native_packaging(self):
        for name in ("build.yml", "emulator.yml", "fdroid-check.yml", "isolated-inspection-beta.yml"):
            with self.subTest(workflow=name):
                script = (ROOT / ".github/workflows" / name).read_text()
                self.assertIn("check-native-packaging.py", script)
                if name == "emulator.yml":
                    self.assertIn("check-native-packaging.py --abi x86_64", script)

"""Regression checks for the unsigned CI verification, using tiny synthetic ZIPs."""
from __future__ import annotations

import importlib.util
import io
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location("apk_compare", ROOT / "fdroid/compare-apks.py")
assert spec and spec.loader
apk_compare = importlib.util.module_from_spec(spec)
spec.loader.exec_module(apk_compare)


class UnsignedApkTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.a = Path(self.temp.name) / "a.apk"
        self.b = Path(self.temp.name) / "b.apk"

    @staticmethod
    def fixture(path, *, data=b"first", x86=True, signed=False, comment=b""):
        with ZipFile(path, "w") as apk:
            apk.writestr("AndroidManifest.xml", b"test-manifest")
            apk.writestr("classes.dex", data)
            apk.writestr("lib/arm64-v8a/libkarchiver_rs.so", b"fake-abi-a")
            if x86:
                apk.writestr("lib/x86_64/libkarchiver_rs.so", b"fake-abi-b")
            if signed:
                apk.writestr("META-INF/CERT.RSA", b"not-a-certificate")
            apk.comment = comment

    def test_identical_bytes_pass(self):
        self.fixture(self.a)
        self.b.write_bytes(self.a.read_bytes())
        with redirect_stdout(io.StringIO()):
            self.assertTrue(apk_compare.compare(self.a, self.b))

    def test_payload_change_fails(self):
        self.fixture(self.a)
        self.fixture(self.b, data=b"changed")
        with redirect_stdout(io.StringIO()) as result:
            self.assertFalse(apk_compare.compare(self.a, self.b))
        self.assertIn("classes.dex", result.getvalue())

    def test_zip_metadata_change_also_fails(self):
        self.fixture(self.a)
        self.fixture(self.b, comment=b"different metadata")
        with redirect_stdout(io.StringIO()) as result:
            self.assertFalse(apk_compare.compare(self.a, self.b))
        self.assertIn("ZIP layout", result.getvalue())

    def test_missing_native_abi_rejected(self):
        self.fixture(self.a, x86=False)
        with self.assertRaisesRegex(ValueError, "native ABIs"):
            apk_compare.inventory(self.a)

    def test_signature_rejected(self):
        self.fixture(self.a, signed=True)
        with self.assertRaisesRegex(ValueError, "v1 signature"):
            apk_compare.inventory(self.a)

    def test_release_job_submits_no_signing_credentials(self):
        checker = (ROOT / ".github/workflows/fdroid-check.yml").read_text()
        caller = (ROOT / ".github/workflows/build.yml").read_text()
        self.assertIn("mode: [github, fdroid]", checker)
        self.assertIn("--no-build-cache", checker)
        self.assertNotIn("secrets.", checker)
        self.assertNotIn("contents: write", checker)
        self.assertIn("uses: ./.github/workflows/fdroid-check.yml", caller)
        self.assertIn("inputs.publish_release == true", caller)

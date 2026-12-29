"""Keep the source-only review recipe aligned with the production package."""
import importlib.util
import pathlib
import subprocess
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location("fdroid_recipe", ROOT / "fdroid/metadata.py")
assert spec and spec.loader
recipe = importlib.util.module_from_spec(spec)
spec.loader.exec_module(recipe)


class FDroidTests(unittest.TestCase):
    def test_metadata_is_disabled_and_pins_revision(self):
        commit = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
        result = recipe.metadata("HEAD")
        self.assertIn(f"    commit: {commit}\n", result)
        self.assertIn("    disable:", result)
        self.assertIn("License: GPL-3.0-only", result)
        self.assertIn("    submodules: true", result)
        self.assertIn("      - karchiver.fdroid=true", result)
        self.assertIn("AutoUpdateMode: None", result)
        self.assertIn("UpdateCheckMode: None", result)
        self.assertIn("  - File Manager\n  - System\n", result)
        self.assertNotIn("File Management", result)
        self.assertTrue(result.endswith("\n"))
        self.assertFalse(result.endswith("\n\n"))
        self.assertLess(result.index("    rm:"), result.index("    prebuild:"))
        self.assertLess(result.index("    prebuild:"), result.index("    ndk:"))
        self.assertLess(result.index("    ndk:"), result.index("    gradleprops:"))
        self.assertNotIn("scanignore:", result)
        self.assertNotIn("Binaries:", result)
        self.assertNotIn("AllowedAPKSigningKeys:", result)

    def test_dependency_information_not_embedded_in_signed_packages(self):
        config = (ROOT / "app/build.gradle.kts").read_text()
        self.assertIn("dependenciesInfo {", config)
        self.assertIn("includeInApk = false", config)
        self.assertIn("includeInBundle = false", config)

    def test_metadata_assets(self):
        listing = ROOT / "fastlane/metadata/android/en-US"
        self.assertLessEqual(len((listing / "short_description.txt").read_text().strip()), 80)
        self.assertLessEqual(len((listing / "full_description.txt").read_text().strip()), 4000)
        self.assertEqual((listing / "title.txt").read_text().strip(), "KArchiver")
        self.assertEqual((listing / "images/icon.png").read_bytes()[:8], b"\x89PNG\r\n\x1a\n")
        for image in (listing / "images/phoneScreenshots").glob("*.jpg"):
            self.assertEqual(image.read_bytes()[:2], b"\xff\xd8")
        self.assertEqual(len(list((listing / "images/phoneScreenshots").glob("*.jpg"))), 8)

    def test_toolchain_setup_pins_expected_targets_and_rejects_wrong_ndk(self):
        import os
        import tempfile
        with tempfile.TemporaryDirectory() as directory:
            temp = pathlib.Path(directory)
            sdk, ndk = temp / "sdk", temp / "ndk"
            bin_dir = sdk / "cmdline-tools/latest/bin"
            bin_dir.mkdir(parents=True)
            ndk.mkdir()
            log = temp / "log"
            for name in ("sdkmanager", "rustup", "cargo"):
                tool = bin_dir / name
                tool.write_text('#!/bin/sh\nprintf "%s %s\\n" "$(basename "$0")" "$*" >> "$LOG"\n')
                tool.chmod(0o755)
            env = dict(os.environ, PATH=f"{bin_dir}:{os.environ['PATH']}",
                       CARGO_HOME=str(temp / "cargo-home"), LOG=str(log))
            script = ["bash", str(ROOT / "fdroid/setup-toolchain.sh"), str(sdk), str(ndk)]
            (ndk / "source.properties").write_text("Pkg.Revision = 28.2.13676358\n")
            subprocess.run(script, check=True, env=env, capture_output=True)
            commands = log.read_text()
            self.assertIn("platforms;android-37.2 build-tools;37.0.0", commands)
            self.assertIn("rustup toolchain install 1.100.1", commands)
            self.assertIn("--target aarch64-linux-android --target x86_64-linux-android", commands)
            self.assertIn("cargo +1.100.1 install cargo-ndk --version =4.1.2 --locked", commands)
            (ndk / "source.properties").write_text("Pkg.Revision = 27.0.0\n")
            log.unlink()
            failed = subprocess.run(script, env=env, capture_output=True, text=True)
            self.assertNotEqual(failed.returncode, 0)
            self.assertIn("Wrong NDK revision", failed.stderr)
            self.assertNotIn("cargo ", log.read_text())

#!/usr/bin/env python3
"""Verify AndroidManifest.xml capabilities, repository hygiene, and Rust Cargo.toml config.

Checks:
- AndroidManifest.xml: Googlebook (Googlebook OS / native Android 17 Desktop,
  android.hardware.type.pc) and legacy Chromebook (ChromeOS ARCVM, org.chromium.arc,
  /mnt/chromeos/MyFiles) touchscreen/type.pc features required="false",
  application resizeableActivity="true", exported MainActivity with MAIN/LAUNCHER,
  and FileProvider with valid @xml/file_paths resource.
- Tracked source and test files: zero leaked personal home directories or private
  LAN/overlay IP addresses.
- rust/Cargo.toml: release profile LTO enabled, zlib-rs, zstdmt, zeroize, and native
  rars write feature enabled.
"""

from __future__ import annotations

import re
import subprocess
import tomllib
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
MANIFEST_PATH = REPO_ROOT / "app" / "src" / "main" / "AndroidManifest.xml"
RES_DIR = REPO_ROOT / "app" / "src" / "main" / "res"
CARGO_TOML_PATH = REPO_ROOT / "rust" / "Cargo.toml"
ANDROID_NS = "{http://schemas.android.com/apk/res/android}"

# Patterns are assembled dynamically so this test file never false-positives on itself.
FORBIDDEN_PATTERNS: list[tuple[str, re.Pattern[str]]] = [
    ("Linux home path", re.compile(r"/" + r"home/[A-Za-z0-9._-]+")),
    ("macOS home path", re.compile(r"/" + r"Users/[A-Za-z0-9._-]+")),
    ("Windows home path", re.compile(r"[A-Za-z]:\\" + r"Users\\[A-Za-z0-9._-]+")),
    ("Private LAN IP (10.x.x.x)", re.compile(r"\b10" + r"\.(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)\.(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)\.(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)\b")),
    ("Private LAN IP (172.16-31.x.x)", re.compile(r"\b172" + r"\.(?:1[6-9]|2\d|3[01])\.(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)\.(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)\b")),
    ("Private LAN IP (192.168.x.x)", re.compile(r"\b192" + r"\.168\.(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)\.(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)\b")),
    ("CGNAT/overlay IP (100.64-127.x.x)", re.compile(r"\b100" + r"\.(?:6[4-9]|[7-9]\d|1[01]\d|12[0-7])\.(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)\.(?:25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)\b")),
]

SKIP_DIRS = {".git", ".gradle", ".kotlin", "build", "target", "__pycache__"}
BINARY_SUFFIXES = {
    ".png",
    ".webp",
    ".jpg",
    ".jpeg",
    ".ico",
    ".ttf",
    ".otf",
    ".jar",
    ".apk",
    ".so",
    ".rar",
    ".zip",
    ".7z",
    ".gz",
    ".xz",
    ".zst",
}


def iter_repo_text_files() -> list[Path]:
    """Return tracked repo files plus any files under tests/ for scanning."""
    files: set[Path] = set()
    try:
        out = subprocess.check_output(
            ["git", "-C", str(REPO_ROOT), "ls-files"],
            text=True,
            stderr=subprocess.DEVNULL,
        )
        for line in out.splitlines():
            p = REPO_ROOT / line
            if p.is_file():
                files.add(p)
    except (OSError, subprocess.SubprocessError):
        for p in REPO_ROOT.rglob("*"):
            if p.is_file() and not any(part in SKIP_DIRS for part in p.relative_to(REPO_ROOT).parts):
                files.add(p)

    tests_dir = REPO_ROOT / "tests"
    if tests_dir.is_dir():
        for p in tests_dir.rglob("*.py"):
            if p.is_file():
                files.add(p)

    return sorted(f for f in files if f.suffix.lower() not in BINARY_SUFFIXES)


def dependency_features(deps: dict, crate_name: str) -> set[str]:
    """Extract the feature list for a dependency entry in Cargo.toml."""
    spec = deps.get(crate_name)
    if isinstance(spec, dict):
        feats = spec.get("features", [])
        if isinstance(feats, list):
            return {str(f) for f in feats}
    return set()


class TestRepoHygiene(unittest.TestCase):
    def test_android_manifest_chromeos_and_components(self) -> None:
        self.assertTrue(MANIFEST_PATH.is_file(), "AndroidManifest.xml not found")
        root = ET.parse(MANIFEST_PATH).getroot()

        # Googlebook (Googlebook OS / native Android 17 Desktop, android.hardware.type.pc)
        # and legacy Chromebook (ChromeOS ARCVM, org.chromium.arc, /mnt/chromeos/MyFiles)
        # desktop compatibility uses-feature declarations
        features = {
            elem.attrib.get(f"{ANDROID_NS}name"): elem.attrib.get(f"{ANDROID_NS}required")
            for elem in root.findall("uses-feature")
        }
        self.assertEqual(
            features.get("android.hardware.touchscreen"),
            "false",
            'AndroidManifest.xml must declare android.hardware.touchscreen with android:required="false"',
        )
        self.assertEqual(
            features.get("android.hardware.type.pc"),
            "false",
            'AndroidManifest.xml must declare android.hardware.type.pc with android:required="false"',
        )

        # Application resizeableActivity="true"
        app = root.find("application")
        self.assertIsNotNone(app, "AndroidManifest.xml missing <application>")
        assert app is not None
        self.assertEqual(
            app.attrib.get(f"{ANDROID_NS}resizeableActivity"),
            "true",
            'AndroidManifest.xml <application> must set android:resizeableActivity="true"',
        )

        # Exported MainActivity with MAIN/LAUNCHER intent-filter
        activities = app.findall("activity")
        main_activities = [
            a
            for a in activities
            if a.attrib.get(f"{ANDROID_NS}name", "").endswith(".MainActivity")
            or a.attrib.get(f"{ANDROID_NS}name") == "MainActivity"
        ]
        self.assertEqual(len(main_activities), 1, "Expected exactly one MainActivity in AndroidManifest.xml")
        main_act = main_activities[0]
        self.assertEqual(
            main_act.attrib.get(f"{ANDROID_NS}exported"),
            "true",
            'MainActivity must have android:exported="true"',
        )
        has_launcher = any(
            any(act.attrib.get(f"{ANDROID_NS}name") == "android.intent.action.MAIN" for act in flt.findall("action"))
            and any(
                cat.attrib.get(f"{ANDROID_NS}name") == "android.intent.category.LAUNCHER"
                for cat in flt.findall("category")
            )
            for flt in main_act.findall("intent-filter")
        )
        self.assertTrue(has_launcher, "MainActivity must declare MAIN/LAUNCHER intent-filter")

        # FileProvider present, non-exported, granting URI permissions, with valid XML paths resource
        providers = app.findall("provider")
        file_providers = [
            p
            for p in providers
            if p.attrib.get(f"{ANDROID_NS}name") == ".data.ReadOnlyShareProvider"
        ]
        self.assertEqual(
            len(file_providers),
            1,
            "AndroidManifest.xml must declare read-only share FileProvider",
        )
        fp = file_providers[0]
        self.assertEqual(
            fp.attrib.get(f"{ANDROID_NS}exported"),
            "false",
            'FileProvider must set android:exported="false"',
        )
        self.assertEqual(
            fp.attrib.get(f"{ANDROID_NS}grantUriPermissions"),
            "true",
            'FileProvider must set android:grantUriPermissions="true"',
        )
        paths_meta = [
            m
            for m in fp.findall("meta-data")
            if m.attrib.get(f"{ANDROID_NS}name") == "android.support.FILE_PROVIDER_PATHS"
        ]
        self.assertEqual(len(paths_meta), 1, "FileProvider must declare FILE_PROVIDER_PATHS meta-data")
        res_ref = paths_meta[0].attrib.get(f"{ANDROID_NS}resource", "")
        self.assertTrue(res_ref.startswith("@xml/"), f"Unexpected FileProvider resource ref: {res_ref!r}")
        xml_path = RES_DIR / "xml" / f"{res_ref.removeprefix('@xml/')}.xml"
        self.assertTrue(xml_path.is_file(), f"Missing FileProvider paths resource: {xml_path.relative_to(REPO_ROOT)}")
        paths = ET.parse(xml_path).getroot()
        self.assertEqual(
            {(entry.tag, entry.attrib.get("name"), entry.attrib.get("path")) for entry in paths},
            {("external-path", "external", "."), ("cache-path", "share_out", "share-out/")},
            "FileProvider roots must be ordinary shared storage and explicitly staged outgoing files only",
        )

    def test_share_provider_handoff_does_not_grant_prefix_access(self) -> None:
        # Only inspect production sources that mint share-provider URIs. SAF
        # has its own incoming tree grants and is intentionally not constrained
        # by this handoff invariant.
        for source_dir in (REPO_ROOT / "app/src/main", REPO_ROOT / "app/src/live"):
            for path in source_dir.rglob("*"):
                if path.suffix not in {".kt", ".java"}:
                    continue
                source = path.read_text(encoding="utf-8")
                if "safeFileProviderUri" in source or "FileProvider.getUriForFile" in source:
                    self.assertNotIn(
                        "FLAG_GRANT_PREFIX_URI_PERMISSION",
                        source,
                        f"Share provider handoffs must grant an exact file URI: {path.relative_to(REPO_ROOT)}",
                    )

    def test_no_internet_permission_in_manifest(self) -> None:
        self.assertTrue(MANIFEST_PATH.is_file(), "AndroidManifest.xml not found")
        root = ET.parse(MANIFEST_PATH).getroot()
        permissions = {
            elem.attrib.get(f"{ANDROID_NS}name")
            for elem in root.findall("uses-permission")
        }
        self.assertNotIn(
            "android.permission.INTERNET",
            permissions,
            "AndroidManifest.xml must NOT declare android.permission.INTERNET (offline-first app)",
        )

    def test_no_personal_paths_or_lan_ips_in_tracked_files(self) -> None:
        files = iter_repo_text_files()
        self.assertGreater(len(files), 0, "No repository files discovered to scan")

        leaks: list[str] = []
        for path in files:
            try:
                content = path.read_text(encoding="utf-8")
            except UnicodeDecodeError:
                continue
            rel = path.relative_to(REPO_ROOT)
            for line_no, line in enumerate(content.splitlines(), start=1):
                for label, pattern in FORBIDDEN_PATTERNS:
                    for match in pattern.finditer(line):
                        leaks.append(f"{rel}:{line_no}: [{label}] {match.group(0)!r}")

        self.assertEqual(leaks, [], "Personal path or private IP leak detected:\n" + "\n".join(leaks))

    def test_rust_cargo_toml_release_and_features(self) -> None:
        self.assertTrue(CARGO_TOML_PATH.is_file(), "rust/Cargo.toml not found")
        with CARGO_TOML_PATH.open("rb") as fh:
            cargo = tomllib.load(fh)

        # Release LTO enabled
        release_profile = cargo.get("profile", {}).get("release", {})
        lto = release_profile.get("lto")
        self.assertIn(
            lto,
            (True, "fat", "thin"),
            f"rust/Cargo.toml [profile.release] must enable lto (got {lto!r})",
        )

        deps = cargo.get("dependencies", {})
        all_features = {feat for crate in deps for feat in dependency_features(deps, crate)}

        # zlib-rs enabled on flate2 (and deflate-flate2-zlib-rs on zip)
        self.assertIn(
            "zlib-rs",
            dependency_features(deps, "flate2"),
            "rust/Cargo.toml flate2 dependency must enable 'zlib-rs'",
        )
        self.assertIn(
            "deflate-flate2-zlib-rs",
            dependency_features(deps, "zip"),
            "rust/Cargo.toml zip dependency must enable 'deflate-flate2-zlib-rs'",
        )

        # zstdmt enabled on zstd
        self.assertIn(
            "zstdmt",
            dependency_features(deps, "zstd"),
            "rust/Cargo.toml zstd dependency must enable 'zstdmt'",
        )

        # zeroize enabled (either as dependency or feature, e.g. zip zeroize)
        has_zeroize = "zeroize" in deps or "zeroize" in all_features
        self.assertTrue(
            has_zeroize,
            "rust/Cargo.toml must enable 'zeroize' (as a dependency or crate feature)",
        )

        # Native rars write feature enabled
        self.assertIn(
            "write",
            dependency_features(deps, "rars"),
            "rust/Cargo.toml rars dependency must enable native 'write' feature",
        )


if __name__ == "__main__":
    unittest.main()

#!/usr/bin/env python3
"""Emit a disabled fdroiddata review candidate for the checked-out source."""
from __future__ import annotations

import argparse
import re
import subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
APP_ID = "com.kerneldroid.karchiver"


def git(*args: str, cwd: Path = ROOT) -> str:
    return subprocess.check_output(["git", *args], cwd=cwd, text=True).strip()


def one(pattern: str, text: str) -> str:
    matches = re.findall(pattern, text, re.MULTILINE)
    if len(matches) != 1:
        raise ValueError(f"Expected exactly one match: {pattern}")
    return matches[0]


def metadata(ref: str) -> str:
    # No moving branch or tag in the repository recipe.
    commit = git("rev-parse", "--verify", "--end-of-options", f"{ref}^{{commit}}")
    if not re.fullmatch(r"[0-9a-f]{40}", commit):
        raise ValueError("Expected an immutable Git SHA-1")
    gradle = git("show", f"{commit}:app/build.gradle.kts")
    app_id = one(r'^\s*applicationId\s*=\s*"([^"]+)"', gradle)
    if app_id != APP_ID:
        raise ValueError(f"Unexpected application ID: {app_id}")
    name = one(r'^\s*versionName\s*=\s*"([0-9][0-9A-Za-z.\-]*)"', gradle)
    code = int(one(r'^\s*versionCode\s*=\s*(\d+)\s*$', gradle))
    ndk = one(r'^\s*ndkVersion\s*=\s*"([0-9.]+)"', gradle)
    # The generated YAML is an explicitly disabled review draft, not a claim
    # of policy acceptance or reproducibility. No fake signing fingerprint.
    return fr"""# Review draft only. See docs/FDROID.md before enabling.
Categories:
  - File Management
License: GPL-3.0-only
AuthorName: kerneldroid / sysrv64
SourceCode: https://github.com/sysrv64/KArchiver
IssueTracker: https://github.com/sysrv64/KArchiver/issues
Changelog: https://github.com/sysrv64/KArchiver/blob/dev/CHANGELOG.md

RepoType: git
Repo: https://github.com/sysrv64/KArchiver.git

Builds:
  - versionName: '{name}'
    versionCode: {code}
    disable: Draft pending public release, license and F-Droid build review
    commit: {commit}
    subdir: app
    submodules: true
    sudo:
      - apt-get update
      - apt-get install -y rustup build-essential pkg-config
    gradle:
      - yes
    gradleprops:
      - karchiver.fdroid=true
    rm:
      - app/src/test/resources/molt
      - rust/tests/data
    prebuild:
      - bash ../fdroid/setup-toolchain.sh "$$SDK$$" "$$NDK$$"
    ndk: {ndk}

AutoUpdateMode: None
UpdateCheckMode: Tags ^v[0-9]{{4}}\.[0-9]{{1,2}}\.[0-9]+$
CurrentVersion: '{name}'
CurrentVersionCode: {code}
"""


def source_preflight() -> list[str]:
    problems = []
    if git("status", "--porcelain"):
        problems.append("Use a committed, clean checkout (including its submodule).")
    pin = git("ls-tree", "HEAD", "karchiver-tools").split()
    tools = ROOT / "karchiver-tools"
    if len(pin) < 3 or pin[0] != "160000":
        problems.append("No pinned tools gitlink.")
    elif not (tools / ".git").exists():
        problems.append("Initialize the pinned tools submodule.")
    elif git("rev-parse", "HEAD", cwd=tools) != pin[2]:
        problems.append("The tools checkout does not match the recorded gitlink.")
    if (tools / ".git").exists():
        licensed = (
            (tools / "LICENSE").is_file()
            and "GNU GENERAL PUBLIC LICENSE" in (tools / "LICENSE").read_text()
            and "GPL-3.0-only" in (tools / "README.md").read_text()
        )
        if not licensed:
            problems.append("Pin a publicly released tools revision with its explicit GPL-3.0-only grant.")
    for manifest in (
        ROOT / "app/src/main/AndroidManifest.xml",
        tools / "karchiver-text/src/main/AndroidManifest.xml",
    ):
        if manifest.is_file() and re.search(r'android:name\s*=\s*"android\.permission\.INTERNET"', manifest.read_text()):
            problems.append(f"Unexpected Internet permission in {manifest.relative_to(ROOT)}")
    # The official scanner runs later; do not treat this limited tracked-source
    # check as a complete dependency scan.
    for path in git("ls-files").splitlines():
        if Path(path).suffix.lower() in {".so", ".a", ".aar", ".apk", ".dex", ".class", ".jks", ".keystore"}:
            problems.append(f"Unexpected tracked compiled artifact or keystore: {path}")
    return problems


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--ref", default="HEAD", help="Source ref; output always records full commit ID")
    parser.add_argument("--check", action="store_true", help="Check working-tree source prerequisites; do not generate metadata")
    args = parser.parse_args()
    if args.check:
        problems = source_preflight()
        for problem in problems:
            print("BLOCKED:", problem)
        if problems:
            return 1
        print("PASS: source prerequisites (not F-Droid approval or build verification)")
        return 0
    print(metadata(args.ref), end="")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

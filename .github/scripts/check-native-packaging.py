#!/usr/bin/env python3
"""Validate APK ABI coverage and guard removal of the unused zesven cdylib."""
from __future__ import annotations

import argparse
import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path
from zipfile import BadZipFile, ZipFile, ZipInfo

ABIS = {"arm64-v8a", "x86_64"}
CORE = "libkarchiver_rs.so"
UNUSED_CDYLIB = "libzesven.so"
NEEDED = re.compile(r"\(NEEDED\)\s+Shared library:\s*\[([^\]]+)\]")


def native_inventory(apk: ZipFile, expected_abis: set[str]) -> list[ZipInfo]:
    # Do not impose a blanket library allowlist: AndroidX and other dependencies
    # contribute genuine native libraries of their own.
    native = [
        info for info in apk.infolist()
        if not info.is_dir() and info.filename.startswith("lib/")
        and info.filename.endswith(".so") and info.filename.count("/") == 2
    ]
    names = {info.filename for info in native}
    if len(names) != len(native):
        raise ValueError("APK contains duplicate native entries")
    actual_abis = {name.split("/")[1] for name in names}
    if actual_abis != expected_abis:
        raise ValueError(f"Unexpected native ABIs: {sorted(actual_abis)}; expected {sorted(expected_abis)}")
    for abi in expected_abis:
        if f"lib/{abi}/{CORE}" not in names:
            raise ValueError(f"Missing KArchiver Rust core: {abi}")
    if any(name.rsplit("/", 1)[1] == UNUSED_CDYLIB for name in names):
        raise ValueError(f"APK contains the unused {UNUSED_CDYLIB}")
    if any(info.file_size == 0 for info in native):
        raise ValueError("APK contains an empty native library")
    return native


def check_linkage(dynamic_section: str, entry: str) -> None:
    dependencies = NEEDED.findall(dynamic_section)
    if len(dependencies) != dynamic_section.count("(NEEDED)"):
        raise ValueError(f"Unrecognized readelf dependency record: {entry}")
    if UNUSED_CDYLIB in dependencies:
        raise ValueError(f"{entry} dynamically requires excluded {UNUSED_CDYLIB}")


def check_apk(path: Path, expected_abis: set[str], readelf: str) -> None:
    with ZipFile(path) as apk, tempfile.TemporaryDirectory() as temporary:
        native = native_inventory(apk, expected_abis)
        # Inspect the actual packaged objects, including dependency-contributed
        # libraries. Reusing one fixed temporary filename avoids extraction of
        # APK-controlled paths and keeps disk usage bounded to one library.
        library = Path(temporary) / "library.so"
        for entry in native:
            with apk.open(entry) as source, library.open("wb") as output:
                shutil.copyfileobj(source, output)
            result = subprocess.run(
                [readelf, "--dynamic", "--wide", str(library)], check=True,
                capture_output=True, text=True, env={**os.environ, "LC_ALL": "C"},
            )
            check_linkage(result.stdout, entry.filename)
    print(f"PASS: {path.name}: Rust core for {', '.join(sorted(expected_abis))}; no {UNUSED_CDYLIB} or dynamic dependency on it")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--abi", choices=sorted(ABIS), action="append",
                        help="Expected ABI (repeatable; defaults to both production ABIs)")
    parser.add_argument("--readelf", default="readelf", help="Path to GNU readelf")
    parser.add_argument("apks", type=Path, nargs="+")
    args = parser.parse_args()
    try:
        for apk in args.apks:
            check_apk(apk, set(args.abi) if args.abi else ABIS, args.readelf)
    except (OSError, ValueError, BadZipFile, RuntimeError, subprocess.CalledProcessError) as exc:
        print(f"Native packaging error: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

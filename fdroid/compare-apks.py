#!/usr/bin/env python3
"""Check unsigned production APKs and compare the actual bytes, not a normalized ZIP."""
from __future__ import annotations

import argparse
import hashlib
import sys
from pathlib import Path
from zipfile import BadZipFile, ZipFile

ABIS = {"arm64-v8a", "x86_64"}


def digest(path: Path) -> str:
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def inventory(path: Path) -> dict[str, tuple[int, int, str]]:
    with ZipFile(path) as apk:
        # APK Signature Scheme v2/v3 blocks end immediately before the ZIP
        # central directory. Reject their presence even if apksigner reports
        # an invalid signature, rather than interpreting that as unsigned.
        with path.open("rb") as stream:
            if apk.start_dir >= 16:
                stream.seek(apk.start_dir - 16)
                if stream.read(16) == b"APK Sig Block 42":
                    raise ValueError("APK has a signing block")
        entries = [info for info in apk.infolist() if not info.is_dir()]
        names = {info.filename for info in entries}
        if len(names) != len(entries):
            raise ValueError("APK contains duplicate ZIP entries")
        if "AndroidManifest.xml" not in names or "classes.dex" not in names:
            raise ValueError("APK has no manifest or primary DEX")
        actual_abis = {name.split("/")[1] for name in names
                       if name.startswith("lib/") and name.endswith(".so") and name.count("/") == 2}
        if actual_abis != ABIS:
            raise ValueError(f"Unexpected native ABIs: {sorted(actual_abis)}")
        for abi in ABIS:
            if f"lib/{abi}/libkarchiver_rs.so" not in names:
                raise ValueError(f"Missing KArchiver Rust core: {abi}")
        if any(n.upper().startswith("META-INF/") and n.upper().endswith((".RSA", ".DSA", ".EC", ".SF"))
               for n in names):
            raise ValueError("APK has a v1 signature")
        result = {}
        for info in entries:
            with apk.open(info) as stream:
                entry_hash = hashlib.file_digest(stream, "sha256").hexdigest()
            result[info.filename] = (info.file_size, info.compress_type, entry_hash)
        return result


def compare(first: Path, second: Path) -> bool:
    a, b = inventory(first), inventory(second)
    a_hash, b_hash = digest(first), digest(second)
    print(f"GitHub unsigned SHA256: {a_hash}")
    print(f"F-Droid unsigned SHA256: {b_hash}")
    if a_hash == b_hash:
        print("PASS: independent CI unsigned APKs are byte-identical")
        return True
    different = sorted(name for name in a.keys() | b.keys() if a.get(name) != b.get(name))
    for name in different[:60]:
        print(f"Different entry: {name!r}")
    if len(different) > 60:
        print(f"... and {len(different) - 60} more differing entries")
    if not different:
        print("Entry payloads match; ZIP layout/order/metadata or compression bytes differ.")
    print("FAIL: APK bytes differ. Do not claim reproducibility.")
    return False


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--validate", type=Path, help="Validate a single APK")
    parser.add_argument("apks", type=Path, nargs="*")
    args = parser.parse_args()
    try:
        if args.validate is not None and not args.apks:
            inventory(args.validate)
            print("PASS: APK ZIP, manifest, DEX and native ABI inventory")
            return 0
        if args.validate is None and len(args.apks) == 2:
            return 0 if compare(*args.apks) else 1
        parser.error("Supply --validate APK or two APKs to compare")
    except (OSError, ValueError, RuntimeError, BadZipFile) as exc:
        print(f"APK verification error: {exc}", file=sys.stderr)
        return 1
    return 2


if __name__ == "__main__":
    raise SystemExit(main())

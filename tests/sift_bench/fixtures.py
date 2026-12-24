#!/usr/bin/env python3
"""Bounded, deterministic, offline benchmark data. No user files."""
import argparse
import gzip
import hashlib
import io
from pathlib import Path
import random
import subprocess
import tarfile
import zipfile


def make(root, driver):
    root.mkdir(parents=True, exist_ok=False)
    src = root / "input"
    src.mkdir()
    rng = random.Random(9122)
    rows = {f"notes/row{i:04}.txt": ("Telemetry " + rng.randbytes(160).hex() + "\n").encode()
            for i in range(768)}
    rows["notes/row0766.txt"] += "second line: КИРИЛЛИЦА\n".encode()
    rows["notes/row0767.txt"] += b"second line: amber-ray\n"
    rows["media/sample.bin"] = rng.randbytes(2 << 20)
    rows["misc/nontext.txt"] = b"\0" + rng.randbytes(3071)
    rows["misc/oversize.txt"] = (rng.randbytes(500_000).hex() * 2).encode()
    for name, data in rows.items():
        p = src / name
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_bytes(data)
    with zipfile.ZipFile(root / "dataset.zip", "w") as archive:
        for name, data in rows.items():
            info = zipfile.ZipInfo(name, (2024, 1, 1, 0, 0, 0))
            archive.writestr(info, data, compress_type=zipfile.ZIP_DEFLATED, compresslevel=3)
    with tarfile.open(root / "dataset.tar", "w", format=tarfile.USTAR_FORMAT) as archive:
        for name, data in rows.items():
            info = tarfile.TarInfo(name)
            info.size = len(data)
            info.mtime = 1704067200
            archive.addfile(info, io.BytesIO(data))
    with open(root / "dataset.tar.gz", "wb") as out:
        out.write(gzip.compress((root / "dataset.tar").read_bytes(), mtime=0))
    subprocess.run([driver, "pack7z", src, root / "dataset.7z"], check=True)
    subprocess.run(["zip", "-X", "-q", "-P", "sift-test-only", str(root / "locked.zip"),
                    "notes/row0767.txt"], cwd=src, check=True)
    (root / "truncated.zip").write_bytes((root / "dataset.zip").read_bytes()[:120])
    for p in sorted(root.iterdir()):
        if p.is_file():
            print(f"{p.name}\t{p.stat().st_size}\t{hashlib.sha256(p.read_bytes()).hexdigest()}")


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("output", type=Path)
    ap.add_argument("driver", type=Path)
    args = ap.parse_args()
    make(args.output.resolve(), args.driver.resolve())

#!/usr/bin/env python3
"""Regenerate the small raw-LZMA2 solid restart fixtures with stock 7-Zip 26.06."""
import hashlib
from pathlib import Path
import subprocess
import sys
import tempfile

binary = str(Path(sys.argv[1]).resolve())
here = Path(__file__).resolve().parent
with tempfile.TemporaryDirectory() as tmp:
    root = Path(tmp)
    files = []
    for i in range(3):
        name = f"member{i}.bin"
        files.append(name)
        pattern = hashlib.shake_256(f"molt-lzma2-m{i}".encode()).digest(32768)
        (root/name).write_bytes(pattern*128)
    opts = ["-mx=1", "-ms=on", "-mhc=off", "-mtc=off", "-mta=off", "-mtm=off", "-mqs=off"]
    for name, method, threads in (
        ("lzma2-aligned.7z", "-m0=LZMA2:d=1m:c=4m", "-mmt=4"),
        ("lzma2-continuous.7z", "-m0=LZMA2:d=1m", "-mmt=1"),
    ):
        subprocess.run([binary, "a", name, method, threads, *opts, *files], cwd=root, check=True)
        subprocess.run([binary, "t", name], cwd=root, check=True)
        with (here/name).open("xb") as out:
            out.write((root/name).read_bytes())

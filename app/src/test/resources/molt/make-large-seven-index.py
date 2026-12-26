"""Official 7-Zip fixture whose decoded next header exceeds 1 MiB.

The large prefix has tiny, identical file contents. The independent tail uses
deterministic pseudo-random bytes so extracting it releases more than the
re-encoded large metadata needs. No external files are archived.
"""
import hashlib
import pathlib
import subprocess
import sys
import tempfile

DIRECTORY = "molt-long-" + "x" * 90

def name(i):
    suffix = "".join(hashlib.sha256(f"name:{i}:{j}".encode()).hexdigest()
                     for j in range(3))[:180]
    return f"item-{i:04d}-{suffix}.dat"

def content(i):
    if i < 2000:
        return b"Molt large header fixture\n" * 2
    return b"".join(hashlib.sha256(f"tail:{i}:{j}".encode()).digest() for j in range(24))

if __name__ == "__main__":
    exe, out = pathlib.Path(sys.argv[1]).resolve(), pathlib.Path(sys.argv[2]).resolve()
    if out.exists():
        raise FileExistsError(out)
    with tempfile.TemporaryDirectory() as d:
        root = pathlib.Path(d)
        folder = root / DIRECTORY
        folder.mkdir()
        for i in range(2400):
            (folder / name(i)).write_bytes(content(i))
        subprocess.run([
            str(exe), "a", "-t7z", "-mx=1", "-ms=2000f", "-mmt=1",
            "-mtc=off", "-mtm=off", "-mta=off", str(out), DIRECTORY
        ], cwd=root, check=True)
        subprocess.run([str(exe), "t", str(out)], check=True)

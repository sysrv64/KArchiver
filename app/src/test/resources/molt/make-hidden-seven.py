"""Generate a small original, genuinely filename-encrypted 7z using official 7-Zip.

AES uses randomized salt/IV so fixture bytes can differ; the payloads do not.
"""
import hashlib
import pathlib
import subprocess
import sys
import tempfile

PASSWORD = "Molt-hidden-test-λ"

if __name__ == "__main__":
    exe = pathlib.Path(sys.argv[1]).resolve()
    out = pathlib.Path(sys.argv[2]).resolve()
    if out.exists():
        raise FileExistsError(out)
    with tempfile.TemporaryDirectory() as d:
        root = pathlib.Path(d)
        for i in range(70):
            name = f"item-{i:02d}.txt"
            content = b"".join(hashlib.sha256(f"Molt hidden file {i}:{block}".encode()).digest() for block in range(64))
            (root / name).write_bytes(content)
        subprocess.run([
            str(exe), "a", "-t7z", "-mx=1", "-ms=64f", "-mmt=1", "-mhe=on",
            "-mtc=off", "-mtm=off", "-mta=off", f"-p{PASSWORD}", str(out),
            *sorted(p.name for p in root.iterdir()),
        ], cwd=root, check=True)
        subprocess.run([str(exe), "t", f"-p{PASSWORD}", str(out)], check=True)

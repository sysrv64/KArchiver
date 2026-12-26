"""Original two-file Store 7z recovery fixture (official 7zz)."""
import pathlib
import subprocess
import sys
import tempfile

exe = pathlib.Path(sys.argv[1]).resolve()
out = pathlib.Path(sys.argv[2]).resolve()
if out.exists():
    raise FileExistsError(out)
with tempfile.TemporaryDirectory() as d:
    root = pathlib.Path(d)
    (root / "first").write_bytes(b"first")
    (root / "second").write_bytes(b"second")
    subprocess.run([str(exe), "a", "-t7z", "-mx=0", "-ms=off", str(out), "first", "second"], cwd=root, check=True)
    subprocess.run([str(exe), "t", str(out)], check=True)

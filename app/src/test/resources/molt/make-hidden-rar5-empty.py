"""Original stock RAR7.30 -hp archive containing a zero-byte file/directory."""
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
    (root / "file.txt").write_bytes(b"hello\n")
    (root / "empty.txt").touch()
    (root / "empty-dir").mkdir()
    subprocess.run([str(exe), "a", "-r", "-ma5", "-m0", "-md1m", "-s-", "-qo-", "-rr-", "-ts-",
                    "-hpMolt-empty-test", str(out), "*"], cwd=root, check=True)
    subprocess.run([str(exe), "t", "-pMolt-empty-test", str(out)], check=True)

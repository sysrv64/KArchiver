"""Generate original encrypted CMT fixtures with official RAR6.24/7.30.

Pass version 4 or 5, then the matching RAR executable, then output path.
Both contain a private-looking *synthetic*, non-sensitive test comment,
a small regular file, an empty file and an empty directory.
"""
import pathlib
import subprocess
import sys
import tempfile

version = int(sys.argv[1])
if version not in (4, 5):
    raise ValueError(version)
exe = pathlib.Path(sys.argv[2]).resolve()
out = pathlib.Path(sys.argv[3]).resolve()
if out.exists():
    raise FileExistsError(out)
with tempfile.TemporaryDirectory() as d:
    root = pathlib.Path(d)
    src = root / "input"
    src.mkdir()
    (src / "file.txt").write_bytes(b"hello\n")
    (src / "empty.txt").touch()
    (src / "empty-dir").mkdir()
    comment = root / "comment.txt"
    comment.write_bytes(b"private comment only for test")
    opts = ["-qo-"] if version == 5 else []
    subprocess.run([str(exe), "a", f"-ma{version}", "-m0", "-md1m", "-s-", *opts,
                    "-rr-", "-ts-", "-r", "-hpMolt-comment-test", f"-z{comment}", str(out), "*"], cwd=src, check=True)
    subprocess.run([str(exe), "t", "-pMolt-comment-test", str(out)], check=True)

"""Generate original deterministic payloads with official RAR 6.24.

Legacy header/data encryption uses random salts; fixture bytes vary.
The public test password is not a user secret.
"""
import pathlib
import subprocess
import sys
import tempfile

PASSWORD = "Molt-RAR4-hidden-test"

if __name__ == "__main__":
    exe = pathlib.Path(sys.argv[1]).resolve()
    out = pathlib.Path(sys.argv[2]).resolve()
    mode = sys.argv[3] if len(sys.argv) > 3 else "65"
    count = 0 if mode in ("empty", "empty16") else 65 if mode == "solid" else int(mode)
    if out.exists():
        raise FileExistsError(out)
    with tempfile.TemporaryDirectory() as directory:
        root = pathlib.Path(directory)
        if mode == "empty16":
            (root / "companion.txt").write_bytes(b"Molt hidden compressed empty companion\n")
            (root / "empty.txt").touch()
            subprocess.run([str(exe), "a", "-ma4", "-m3", "-md1m", "-s-", "-rr-", "-ts-",
                            "-hpMolt-empty16-test", str(out), "*.txt"], cwd=root, check=True)
            subprocess.run([str(exe), "t", "-pMolt-empty16-test", str(out)], check=True)
            sys.exit(0)
        if mode == "empty":
            (root / "file.txt").write_bytes(b"hello\n")
            (root / "empty.txt").touch()
            (root / "empty-dir").mkdir()
            subprocess.run([str(exe), "a", "-r", "-ma4", "-m0", "-md1m", "-s-", "-rr-", "-ts-",
                            "-hpMolt-empty-test", str(out), "*"], cwd=root, check=True)
            subprocess.run([str(exe), "t", "-pMolt-empty-test", str(out)], check=True)
            sys.exit(0)
        for i in range(count):
            (root / f"legacy-{i:02d}.txt").write_bytes((f"Molt encrypted RAR4 member {i:02d}\n".encode()) * 37)
        subprocess.run([str(exe), "a", "-ma4", "-m3", "-md1m", "-s4" if mode == "solid" else "-s-", "-rr-", "-ts-",
                        f"-hp{PASSWORD}", str(out), "*.txt"], cwd=root, check=True)
        subprocess.run([str(exe), "t", f"-p{PASSWORD}", str(out)], check=True)

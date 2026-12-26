"""Original 70-file RAR5/7 hidden-header fixture using official RAR CLI.

The fixture uses a fixed public test password, independent RAR5 compressed
members (or 16-member solid groups with the optional solid argument),
and no quick-open/recovery records. Encryption uses random salts/IVs;
payloads and filenames are deterministic.
"""
import hashlib
import pathlib
import subprocess
import sys
import tempfile

PASSWORD = "Molt-RAR-hidden-test"

def content(i):
    return (f"Molt encrypted RAR member {i:02d}\n".encode()) * 47

if __name__ == "__main__":
    exe = pathlib.Path(sys.argv[1]).resolve()
    out = pathlib.Path(sys.argv[2]).resolve()
    mode = sys.argv[3] if len(sys.argv) > 3 else "independent"
    solid = mode == "solid"
    if out.exists():
        raise FileExistsError(out)
    with tempfile.TemporaryDirectory() as d:
        root = pathlib.Path(d)
        if mode == "large":
            (root / "a-small.txt").write_bytes(b"retained after big physical tail\n")
            block = hashlib.shake_256(b"Molt original deterministic large encrypted tail fixture").digest(1024 * 1024)
            with (root / "z-large.bin").open("wb") as destination:
                for _ in range(260):
                    destination.write(block)
            subprocess.run([str(exe), "a", "-ma5", "-m0", "-md1m", "-s-", "-qo-", "-rr-", "-ts-",
                            f"-hp{PASSWORD}", str(out), "a-small.txt", "z-large.bin"], cwd=root, check=True)
            subprocess.run([str(exe), "t", f"-p{PASSWORD}", str(out)], check=True)
            sys.exit(0)
        folder = root / ("budget" if mode == "high-work" else "hidden-folder")
        folder.mkdir()
        if mode == "high-work":
            for i in range(2200):
                (folder / f"d-{i:04d}").mkdir()
            (folder / "real.txt").write_text("Molt header KDF admission fixture\n")
            extra = ["-r", "-m0"]
        else:
            for i in range(70):
                (folder / f"item-{i:02d}.txt").write_bytes(content(i))
            extra = ["-m3"]
        subprocess.run([
            str(exe), "a", "-ma5", *extra, "-md1m", "-s=16f" if solid else "-s-", "-qo-", "-rr-",
            "-ts-", f"-hp{PASSWORD}", str(out), folder.name + "/"
        ], cwd=root, check=True)
        subprocess.run([str(exe), "t", f"-p{PASSWORD}", str(out)], check=True)

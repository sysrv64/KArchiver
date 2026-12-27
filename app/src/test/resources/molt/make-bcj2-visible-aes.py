"""Build the visible-name / four-stream encrypted BCJ2 interoperability fixture.

Run: python3 make-bcj2-visible-aes.py /path/to/7z OUTPUT.7z
Payload is deterministic, but the official writer chooses fresh AES IVs.
This generates test data only; it is not needed by the Android app or tests.
"""
import pathlib
import subprocess
import sys
import tempfile


def payload():
    size = 8 * 1024 * 1024 + 707
    result = bytearray([0x90]) * size
    state = 7069
    for i in range(64 * 1024):
        state = (state * 1664525 + 1013904223) & 0xffffffff
        result[i] = state >> 24
    for n, i in enumerate(range(64 * 1024, size - 6, 7)):
        result[i] = 0xe8 if n % 3 == 0 else 0xe9
        result[i + 1:i + 5] = ((0x29e381 - i - 5) & 0xffffffff).to_bytes(4, "little")
    return result


if __name__ == "__main__":
    exe, out = pathlib.Path(sys.argv[1]).resolve(), pathlib.Path(sys.argv[2]).resolve()
    if out.exists():
        raise FileExistsError(out)
    with tempfile.TemporaryDirectory() as temp:
        work = pathlib.Path(temp)
        (work / "nested").mkdir()
        (work / "nested" / "probe.bin").write_bytes(payload())
        subprocess.run([str(exe), "a", "-t7z", "-m0=BCJ2", "-m1=LZMA2:d=128k",
                        "-m2=LZMA2:d=64k", "-m3=LZMA2:d=64k", "-mb0:1",
                        "-mb0s1:2", "-mb0s2:3", "-mhe=off", "-mhc=off", "-mmt=1",
                        "-mtc=off", "-mtm=off", "-mta=off", "-pMolt-BCJ2-test",
                        str(out), "nested/probe.bin"], cwd=work, check=True)

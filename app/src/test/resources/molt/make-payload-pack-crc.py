"""Make a real 3-folder archive with optional packed CRCs on folders one/three.

7-Zip normally writes file/folder, not PackInfo checksums. Insert that optional
standard field in its plain index, recompute the two header CRCs, then check
with the official reader. All compressed bytes are left untouched.
"""
import pathlib
import struct
import subprocess
import sys
import tempfile
import zlib

def seven_number(data, start):
    value, mask = 0, 0x80
    first = data[start]
    for n in range(8):
        if not first & mask:
            return value | ((first & (mask - 1)) << (8 * n)), start + n + 1
        value |= data[start + 1 + n] << (8 * n)
        mask >>= 1
    return value, start + 9

if __name__ == "__main__":
    exe, out = pathlib.Path(sys.argv[1]).resolve(), pathlib.Path(sys.argv[2]).resolve()
    if out.exists():
        raise FileExistsError(out)
    with tempfile.TemporaryDirectory() as d:
        root = pathlib.Path(d)
        for i in range(3):
            (root / f"part-{i}.txt").write_bytes((f"part-{i}: content\n".encode()) * (95 + i))
        subprocess.run([str(exe), "a", "-t7z", "-mx=1", "-ms=off", "-mmt=1", "-mhc=off",
                        "-mtc=off", "-mtm=off", "-mta=off", str(out), *sorted(p.name for p in root.iterdir())],
                       cwd=root, check=True)
    frame = out.read_bytes()
    next_pos = 32 + struct.unpack_from("<Q", frame, 12)[0]
    hdr = frame[next_pos:]
    if hdr[:6] != bytes((1, 4, 6, 0, 3, 9)):
        raise ValueError("expected plain index with three inline packed sizes")
    pos, off, checks = 6, 32, []
    for _ in range(3):
        size, pos = seven_number(hdr, pos)
        checks.append(zlib.crc32(frame[off:off + size]))
        off += size
    if hdr[pos] != 0 or off != next_pos:
        raise ValueError("unexpected PackInfo layout")
    # CRC (0A), all-defined=false, bitmap 10100000, two little-endian CRCs.
    hdr = hdr[:pos] + bytes((10, 0, 0xA0)) + struct.pack("<II", checks[0], checks[2]) + hdr[pos:]
    start_fields = struct.pack("<QQI", next_pos - 32, len(hdr), zlib.crc32(hdr))
    out.write_bytes(frame[:8] + struct.pack("<I", zlib.crc32(start_fields)) + start_fields + frame[32:next_pos] + hdr)
    subprocess.run([str(exe), "t", str(out)], check=True)

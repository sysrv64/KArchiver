#!/usr/bin/env python3
"""Regenerate deterministic, single-stream block fixtures with stock bzip2."""
from pathlib import Path
import subprocess
import tarfile

here = Path(__file__).resolve().parent
for name, count, size, level in (("bit-blocks.tar.bz2", 14, 24576, 1),
                                 ("wide-bit-blocks.tar.bz2", 11, 250123, 9)):
    raw = bytearray()
    for index in range(count):
        x = index + 1
        pattern = bytearray()
        for _ in range(4096):
            x ^= (x << 13) & 0xffffffff
            x ^= x >> 17
            x ^= (x << 5) & 0xffffffff
            pattern.append(x & 255)
        member = tarfile.TarInfo(f"part-{index}.dat")
        member.size = size
        member.mode = 0o644
        raw.extend(member.tobuf(tarfile.USTAR_FORMAT))
        raw.extend((pattern * ((size + 4095) // 4096))[:size])
        raw.extend(bytes((-size) % 512))
    raw.extend(bytes(1024))
    packed = subprocess.run(["bzip2", f"-{level}c"], input=raw, capture_output=True, check=True).stdout
    assert subprocess.run(["bzip2", "-dc"], input=packed, capture_output=True, check=True).stdout == raw
    with (here / name).open("xb") as out:
        out.write(packed)

# One additional synthetic stream places a complete TAR record in each
# standard block. The previous two fixtures are stock one-pass compressor
# output; this fixture deliberately covers all eight boundary alignments.
import bz2
import hashlib
def bitstring(data):
    return "".join(f"{b:08b}" for b in data)
end_magic = f"{0x177245385090:048b}"
stream = bitstring(b"BZh1")
combined = 0
members = []
for i in range(9):
    for variant in range(512):
        data = hashlib.shake_256(f"molt-bit-residue-{i}:{variant}".encode()).digest(1024)
        m = tarfile.TarInfo(f"b{i}.dat")
        m.mode, m.size = 0o644, len(data)
        record = m.tobuf(tarfile.USTAR_FORMAT) + data
        if i == 8:
            record += bytes(1024)
        encoded = bitstring(bz2.compress(record, compresslevel=1))
        stop = encoded.rindex(end_magic)
        body = encoded[32:stop]
        crc = int(encoded[80:112], 2)
        assert int(encoded[stop+48:stop+80], 2) == crc
        if i < 8 and (len(stream) + len(body)) % 8 != i:
            continue
        stream += body
        combined = (((combined << 1) & 0xffffffff) | (combined >> 31)) ^ crc
        members.append(record)
        break
    else:
        raise RuntimeError("no block with requested residue")
stream += end_magic + f"{combined:032b}"
stream += "0" * (-len(stream) % 8)
packed = bytes(int(stream[i:i+8], 2) for i in range(0, len(stream), 8))
assert subprocess.run(["bzip2", "-dc"], input=packed, capture_output=True, check=True).stdout == b"".join(members)
with (here / "all-bit-offsets.tar.bz2").open("xb") as out:
    out.write(packed)

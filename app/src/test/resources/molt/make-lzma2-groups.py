#!/usr/bin/env python3
"""Independent solid fixtures: stock 7-Zip 26.06, Python stdlib; no Molt codec."""
from hashlib import sha256, shake_256
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import zlib

exe = str(Path(sys.argv[1]).resolve())
out = Path(__file__).resolve().parent
MiB = 1 << 20
# One stream, with deliberately nonzero Delta history and genuine x86 CALLs.
# The NOP pads keep the positive BCJ control off instructions straddling a cut.
def block(i):
    pattern = bytearray(shake_256(f"molt-lzma2-groups/v1/{i}".encode()).digest(16384))
    for j in range(16, len(pattern) - 16, 32):
        pattern[j:j+5] = b'\xe8' + struct.pack('<I', (0x200000 - j - 5) & 0xffffff)
    pattern[-16:] = b'\x90' * 16
    return bytes(pattern) * 64

data = b''.join(block(i) for i in range(12))

def points(archive):
    buf = archive.read_bytes()
    at, decoded, result = 32, 0, []
    while buf[at]:
        c = buf[at]
        result.append((decoded, c))
        n = int.from_bytes(buf[at+1:at+3], 'big') + 1
        if c in (1, 2):
            at += 3 + n
            decoded += n
        else:
            decoded += ((c & 31) << 16) + n
            at += (6 if c >= 192 else 5) + int.from_bytes(buf[at+3:at+5], 'big') + 1
    assert decoded == len(data)
    return result

def encode(root, name, options, names):
    subprocess.run([exe, 'a', '-t7z', '-mx=1', '-ms=on', '-mhc=off',
                    '-mtm=off', '-mtc=off', '-mta=off', '-mqs=off',
                    *options, name, *names], cwd=root, check=True, stdout=subprocess.DEVNULL)
    return root/name

for kind, options in [
    ('replay', ['-m0=LZMA2:d=1m', '-mmt=1']),
    ('delta', ['-m0=Delta:4', '-m1=LZMA2:d=1m:c=4m', '-mmt=4']),
    ('bcj', ['-m0=BCJ', '-m1=LZMA2:d=1m:c=4m', '-mmt=4']),
]:
    with tempfile.TemporaryDirectory() as temp:
        root = Path(temp)
        (root/'whole').write_bytes(data)
        whole = encode(root, 'whole.7z', options, ['whole'])
        ps = points(whole)
        if kind == 'replay':
            # Choose chunk starts whose dictionary is demonstrably NOT reset.
            boundaries = [n for n, c in ps if n and c != 1 and c < 224]
            split = [0, 100001, boundaries[1], boundaries[3], len(data)]
            # The Kotlin fixture preserves this archive's packed stream and
            # changes only the file index to exercise raw-carry profiles.
            # Report the independently computed lengths, CRCs and SHA-256s.
            for profile, a, b in (
                ('bridge', 17, 53),
                ('wide-bridge', 32 * 1024, 16 * 1024),
                ('mixed-bridge', 17, 16 * 1024),
                ('over-limit-bridge', 32 * 1024 + 1, 32 * 1024 + 1),
            ):
                shifted = [0, 100001, boundaries[1] + a, boundaries[3] + b, len(data)]
                for i, (begin, end) in enumerate(zip(shifted, shifted[1:])):
                    payload = data[begin:end]
                    print(profile, f'member{i}.bin', len(payload), zlib.crc32(payload), sha256(payload).hexdigest())
        else:
            split = [0, 100001, 4*MiB, 7*MiB + 17, 8*MiB, len(data)]
        names = []
        for i, (a, b) in enumerate(zip(split, split[1:])):
            payload = data[a:b]
            name = f"member{i}.bin"
            names.append(name)
            (root / name).write_bytes(payload)
            print(kind, name, len(payload), sha256(payload).hexdigest())
        archive = encode(root, f'lzma2-groups-{kind}.7z', options, names)
        assert points(archive) == ps
        subprocess.run([exe, 't', str(archive)], check=True, stdout=subprocess.DEVNULL)
        with (out/archive.name).open('xb') as f:
            f.write(archive.read_bytes())

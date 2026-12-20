#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
"""Exercise benign ZIPs from Python's ZIP writer using the same engine as the Android lab."""
from io import BytesIO
from pathlib import Path
import random
import struct
import subprocess
import tempfile
import zipfile

HERE = Path(__file__).resolve().parent
ENGINE = HERE.parent.parent / 'app/src/downloadsLab19/java/dev/samy/downloads'
PHYSICAL = ['café.txt', 'sample.bin', 'empty.txt']
PAYLOADS = {PHYSICAL[0]: b'weekly report\n' * 5000,
            PHYSICAL[1]: random.Random(1962).randbytes(66001),
            PHYSICAL[2]: b''}
STAMP = struct.pack('<HHBI', 0x5455, 5, 1, 1700000000)
OWNER = struct.pack('<HHBBBBB', 0x7875, 5, 1, 1, 42, 1, 42)


class StreamingWriter(BytesIO):
    """Unseekable ZIP output, as used by a producer streaming to a pipe."""
    def seek(self, *args):
        raise OSError('not seekable')


def make_zip(index_order, zip64_metadata, streamed):
    destination = StreamingWriter() if streamed else BytesIO()
    with zipfile.ZipFile(destination, 'w') as writer:
        for index, name in enumerate(PHYSICAL):
            info = zipfile.ZipInfo(name)
            info.compress_type = zipfile.ZIP_STORED if index == 1 else zipfile.ZIP_DEFLATED
            if zip64_metadata:
                info.extra = STAMP + OWNER if index % 2 == 0 else OWNER + STAMP
            with writer.open(info, 'w', force_zip64=zip64_metadata) as entry:
                entry.write(PAYLOADS[name])
        # zipfile emits its central records in filelist order, independently
        # of the original physical order. This creates an ordinary valid ZIP.
        writer.filelist[:] = [writer.getinfo(name) for name in index_order]
    return destination.getvalue()


def exercise(work, classes, case, index_order, zip64_metadata=False, streamed=False):
    work.mkdir()
    out = work/'out'
    out.mkdir()
    source = work/'archive.zip'
    original = make_zip(index_order, zip64_metadata, streamed)
    source.write_bytes(original)
    (work/'journal').mkdir()
    # An unrelated user's document must not be overwritten.
    (out/PHYSICAL[1]).write_bytes(b'original unrelated file')

    def run(action):
        p = subprocess.run(['java', '-cp', str(classes), 'dev.samy.downloads.Host', action],
                           cwd=work, capture_output=True, text=True)
        assert p.returncode == 0, (case, action, p.stderr)

    def verify(remaining):
        kept = set(PHYSICAL[:remaining])
        with zipfile.ZipFile(source) as residual:
            assert residual.namelist() == [n for n in index_order if n in kept]
            assert residual.testzip() is None
            for info in residual.infolist():
                assert residual.read(info) == PAYLOADS[info.filename]
                if zip64_metadata:
                    assert STAMP in info.extra and OWNER in info.extra
        assert (out/PHYSICAL[1]).read_bytes() == b'original unrelated file'
        for name in PHYSICAL[remaining:]:
            result, = out.glob('K19-*-' + name)
            assert result.read_bytes() == PAYLOADS[name]

    verify(len(PHYSICAL))
    run('select')
    for i in reversed(range(len(PHYSICAL))):
        before = source.read_bytes()
        run('publish')
        assert source.read_bytes() == before
        run('cut')
        verify(i)
    assert source.stat().st_size == 22
    print('PASS', case, flush=True)


if __name__ == '__main__':
    with tempfile.TemporaryDirectory() as tmp:
        base = Path(tmp)
        classes = base/'classes'
        classes.mkdir()
        subprocess.run(['javac', '-d', str(classes), str(HERE/'Host.java'),
                        *[str(ENGINE/(n+'.java')) for n in ('Bits', 'ZipIndex', 'DownloadJob')]],
                       check=True)
        orders = [PHYSICAL, [PHYSICAL[1], PHYSICAL[2], PHYSICAL[0]]]
        for idx, order in enumerate(orders):
            for wide in (False, True):
                for streaming in (False, True):
                    case = f'order-{idx}-zip64-{int(wide)}-stream-{int(streaming)}'
                    exercise(base/case, classes, case, order, wide, streaming)

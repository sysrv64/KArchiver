"""Independent host-only encoders for Molt's progressive standalone tests.

Uses CPython's bz2/lzma, stock zstd CLI and liblz4's documented frame API.
Return 77 only when an optional encoder is unavailable.
"""
import bz2
import ctypes as c
import ctypes.util
import lzma
from pathlib import Path
import shutil
import subprocess
import sys


def lz4(data, checked):
    name = ctypes.util.find_library("lz4")
    if not name:
        sys.exit(77)
    lib = c.CDLL(name)

    # Public LZ4F_frameInfo_t / LZ4F_preferences_t from lz4frame.h (v1.8.3+).
    class Info(c.Structure):
        _fields_ = [
            ("block_size", c.c_int), ("block_mode", c.c_int),
            ("content_checksum", c.c_int), ("frame_type", c.c_int),
            ("content_size", c.c_ulonglong), ("dict_id", c.c_uint),
            ("block_checksum", c.c_int),
        ]

    class Pref(c.Structure):
        _fields_ = [
            ("info", Info), ("level", c.c_int), ("auto_flush", c.c_uint),
            ("favor_dec_speed", c.c_uint), ("reserved", c.c_uint * 3),
        ]

    p = Pref()
    p.info.content_checksum = int(checked)
    p.info.content_size = len(data)
    bound = lib.LZ4F_compressFrameBound
    bound.argtypes = [c.c_size_t, c.POINTER(Pref)]
    bound.restype = c.c_size_t
    encode = lib.LZ4F_compressFrame
    encode.argtypes = [c.c_void_p, c.c_size_t, c.c_void_p, c.c_size_t, c.POINTER(Pref)]
    encode.restype = c.c_size_t
    size = bound(len(data), c.byref(p))
    result = c.create_string_buffer(size)
    written = encode(result, size, data, len(data), c.byref(p))
    if written > size:
        raise ValueError("LZ4F_compressFrame failed")
    return result.raw[:written]


def frame(kind, data, checked):
    if kind == "bz2":
        return bz2.compress(data, compresslevel=1)
    if kind == "xz":
        return lzma.compress(data, check=lzma.CHECK_CRC64 if checked else lzma.CHECK_NONE,
                             preset=1) + bytes(8)
    if kind == "zst":
        exe = shutil.which("zstd")
        if not exe:
            sys.exit(77)
        return subprocess.run([exe, "-q", "-3", "--check" if checked else "--no-check", "-c"],
                              input=data, stdout=subprocess.PIPE, check=True).stdout
    if kind == "lz4":
        return lz4(data, checked)
    raise ValueError(kind)


kind, profile, archive, *paths = sys.argv[1:]
with Path(archive).open("wb") as out:
    for path in paths:
        out.write(frame(kind, Path(path).read_bytes(), profile == "checked"))

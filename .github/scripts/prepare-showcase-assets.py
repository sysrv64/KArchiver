#!/usr/bin/env python3
"""Prepare showcase media and archive files for KArchiver UI screenshots."""

from __future__ import annotations

import argparse
import glob
import math
import shutil
import struct
import subprocess
import sys
import zipfile
import zlib
from pathlib import Path


def write_gradient_png(path: Path, width: int = 512, height: int = 512) -> None:
    rows = bytearray()
    cx, cy = width * 0.5, height * 0.5
    radius = min(width, height) * 0.28
    for y in range(height):
        rows.append(0)
        fy = y / max(1, height - 1)
        for x in range(width):
            fx = x / max(1, width - 1)
            r = int(103 * (1 - fx) + 0 * fx * 0.5 + 56 * fy * 0.5)
            g = int(80 * (1 - fy) + 168 * fy)
            b = int(164 * (1 - fx * 0.4) + 196 * fx * 0.4)
            dist = math.hypot(x - cx, y - cy)
            if dist < radius:
                alpha = 0.35 * (1.0 - dist / radius) + 0.15
                r = int(r * (1 - alpha) + 255 * alpha)
                g = int(g * (1 - alpha) + 245 * alpha)
                b = int(b * (1 - alpha) + 255 * alpha)
            rows.extend((max(0, min(255, r)), max(0, min(255, g)), max(0, min(255, b)), 255))

    def chunk(tag: bytes, data: bytes) -> bytes:
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(tag + data) & 0xFFFFFFFF)

    ihdr = struct.pack(">IIBBBBB", width, height, 8, 6, 0, 0, 0)
    png = b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr) + chunk(b"IDAT", zlib.compress(bytes(rows), 6)) + chunk(b"IEND", b"")
    path.write_bytes(png)


def write_demo_mp4(path: Path) -> bool:
    ffmpeg = shutil.which("ffmpeg")
    if not ffmpeg:
        print("WARN: ffmpeg not found; skipping demo_clip.mp4 generation", file=sys.stderr)
        return False
    cmd = [
        ffmpeg,
        "-y",
        "-f",
        "lavfi",
        "-i",
        "testsrc2=size=480x270:rate=24:duration=2",
        "-c:v",
        "libx264",
        "-pix_fmt",
        "yuv420p",
        "-movflags",
        "+faststart",
        str(path),
    ]
    res = subprocess.run(cmd, capture_output=True, text=True)
    if res.returncode != 0:
        print(f"WARN: ffmpeg failed ({res.returncode}): {res.stderr[-400:]}", file=sys.stderr)
        return False
    return path.is_file() and path.stat().st_size > 0


def write_sample_zip(path: Path) -> None:
    with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("README.txt", "KArchiver showcase archive\n")
        zf.writestr("docs/changelog.md", "# Changelog\n\n- Archive engine verification\n")


def main() -> int:
    parser = argparse.ArgumentParser(description="Prepare showcase assets for UI screenshots.")
    parser.add_argument("--repo-root", type=Path, default=Path(__file__).resolve().parents[2])
    parser.add_argument("--apk", type=Path, default=None, help="Path to built debug APK")
    parser.add_argument("--out-dir", type=Path, required=True, help="Output directory for staged assets")
    parser.add_argument("--require-mp4", action="store_true", help="Fail if demo_clip.mp4 cannot be generated")
    args = parser.parse_args()

    out_dir: Path = args.out_dir
    out_dir.mkdir(parents=True, exist_ok=True)

    apk_path = args.apk
    if apk_path is None:
        matches = sorted(glob.glob(str(args.repo_root / "app/build/outputs/apk/debug/*.apk")))
        if matches:
            apk_path = Path(matches[0])
    if apk_path is not None and apk_path.is_file():
        shutil.copy2(apk_path, out_dir / "KArchiver.apk")
        print(f"Staged KArchiver.apk from {apk_path}")
    else:
        print("WARN: No debug APK found; test fallback will copy installed APK", file=sys.stderr)

    svg_src = args.repo_root / "app/src/main/res/raw/karchiver_expressive.svg"
    if svg_src.is_file():
        shutil.copy2(svg_src, out_dir / "karchiver_logo.svg")
        print(f"Staged karchiver_logo.svg from {svg_src}")

    png_dst = out_dir / "wallpaper_preview.png"
    write_gradient_png(png_dst)
    print(f"Generated {png_dst.name} ({png_dst.stat().st_size} bytes)")

    mp4_dst = out_dir / "demo_clip.mp4"
    mp4_ok = write_demo_mp4(mp4_dst)
    if mp4_ok:
        print(f"Generated {mp4_dst.name} ({mp4_dst.stat().st_size} bytes)")
    elif args.require_mp4:
        print("FAIL: demo_clip.mp4 generation required but failed", file=sys.stderr)
        return 1

    zip_dst = out_dir / "release_archive.zip"
    write_sample_zip(zip_dst)
    print(f"Generated {zip_dst.name} ({zip_dst.stat().st_size} bytes)")
    return 0


if __name__ == "__main__":
    sys.exit(main())

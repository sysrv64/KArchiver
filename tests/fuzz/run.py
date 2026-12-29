#!/usr/bin/env python3
"""Coverage-guided functional archive QA for this checkout, using generated fixtures only."""
from __future__ import annotations
import argparse
import base64
import bz2
import gzip
import hashlib
import io
import json
import lzma
import os
from pathlib import Path
import re
import shutil
import signal
import subprocess
import sys
import tarfile
import tempfile
import time
import tomllib
import zipfile

ROOT = Path(__file__).resolve().parents[2]
TOOLCHAIN = "nightly-2026-12-28"
CARGO_FUZZ_VERSION = "0.13.2"
TARGETS = ("pure_contracts", "archive_roundtrip", "archive_read")
# Minimum completed executions, per target; elapsed-time cap is a strict incomplete result.
PROFILES = {"smoke": ((500, 60, 150), 180), "release": ((100_000, 3_000, 25_000), 3600)}
FORMATS = ("zip", "7z", "tar", "tar.gz", "tar.bz2", "tar.xz", "tar.zst", "tar.lz4", "rar",
           "gz", "bz2", "xz", "zst", "lz4")
MAX_LEN = dict(pure_contracts=8192, archive_roundtrip=8193, archive_read=65537)


def seed_dir(path: Path) -> None:
    """Build curated seeds deterministically, never read the user's files."""
    for target in TARGETS:
        (path / target).mkdir(parents=True, exist_ok=False)
    def write(target: str, name: str, payload: bytes):
        (path / target / name).write_bytes(payload)
    for name, payload in [("plain", b"\x05helloHELLO\nfixture"), ("unicode", "資料/данные.txt".encode()),
                          ("empty", b""), ("zeros", bytes(128)), ("header", b"PK\x03\x04fixture")]:
        write("pure_contracts", name, payload)
    for i, fmt in enumerate(FORMATS):
        for label, payload in [("empty", b""), ("text", b"KArchiver fixture\n"),
                               ("binary", bytes(range(256))), ("repeat", b"z" * 4096)]:
            write("archive_roundtrip", f"{i:02d}-{label}", bytes([i]) + payload)
    # Independent reference generators for common formats + existing repo RAR fixtures.
    z = io.BytesIO()
    with zipfile.ZipFile(z, "w", compression=zipfile.ZIP_DEFLATED) as f:
        for name, payload in [("sample.txt", b"fixture\n"), ("nested/empty.txt", b""), ("資料.txt", b"hello")]:
            info = zipfile.ZipInfo(name, date_time=(2020, 1, 1, 0, 0, 0)); info.compress_type = zipfile.ZIP_DEFLATED
            f.writestr(info, payload)
    t = io.BytesIO()
    with tarfile.open(fileobj=t, mode="w", format=tarfile.PAX_FORMAT) as f:
        for name, payload in [("sample.txt", b"fixture\n"), ("nested/empty.txt", b""), ("資料.txt", b"hello")]:
            info = tarfile.TarInfo(name); info.size = len(payload); info.mode = 0o644; info.mtime = 0
            f.addfile(info, io.BytesIO(payload))
    tar = t.getvalue(); msg = b"KArchiver fixture\n"
    # Pre-encoded minimal valid fixtures for formats without stdlib Python encoders (7z, zstd, lz4).
    sevenz_seed = base64.b64decode(
        "N3q8ryccAAS2yXFSCAAAAAAAAAA2AAAAAAAAAPt/HGdmaXh0dXJlCgEEBgABCQgABwsBAAEBAAwICgGsLGB1AAAFAREXAHMAYQBtAHAAbABlAC4AdAB4AHQAAAAAAA=="
    )
    tar_zst_seed = base64.b64decode(
        "KLUv/QBYTQYAkocbI6CnOf7/0f9eiPD4lJb1tT/LPhYE7u1wE/YaNdKaZLQaHkMZiPf4aV+aBunZirFwKBqPwNMOJsDOpN/kq0ryR3YcD6YjCJZaiu3uPtEQ4uVwSz4gHKOehsKv0bWMnrQtDLP/f8ba/2vPVvwg5GQgIAADmZFACx79qQf3UMAVwdpsQFUkczNt5WfC1VODP2DKugsSmcmbwl0dkHg/AfPpgDGpsaqi4wE02krglBhWgRatKeaWCoAMLhQlThucwS3G4ZjL2DS9"
    )
    tar_lz4_seed = base64.b64decode(
        "BCJNGGRApyUBAAC/c2FtcGxlLnR4dAABAEZxMDAwMDY0NAgAPDAwMAgANTAwMRQAAAEArwAwMDc3NTYAIDCSAEYHWAB/dXN0YXIAMGwAUgZ2AA8JAHaPZml4dHVyZQqRAHYPiAD/Xc9uZXN0ZWQvZW1wdHkGBEUA1QMPAAQKBhQEAAEAfwAwMTExMTQABP9U7y4vLi9AUGF4SGVhZGVyfQNDANUBB+QBDBAARDAwMjMUAAABAK8AMDEwMjEwACB4jwBDClUADwAG7OAxOSBwYXRoPeizh+aWmQIEDwsG/9wgPz/0AQ/8CUcAAQAA1QMPAAYLETUkAAMBAE8AMDA2AAr/V1BoZWxsb6UBDwMA////////////////////////////////////+lAAAAAAAAAAAAB/G3sS"
    )
    zst_seed = base64.b64decode("KLUv/QRYkQAAS0FyY2hpdmVyIGZpeHR1cmUKbFUetw==")
    lz4_seed = base64.b64decode("BCJNGGRApxIAAIBLQXJjaGl2ZXIgZml4dHVyZQoAAAAAdzJ+Rg==")
    data = {0: z.getvalue(), 1: sevenz_seed, 2: tar, 3: gzip.compress(tar, mtime=0), 4: bz2.compress(tar),
            5: lzma.compress(tar), 6: tar_zst_seed, 7: tar_lz4_seed, 9: gzip.compress(msg, mtime=0),
            10: bz2.compress(msg), 11: lzma.compress(msg), 12: zst_seed, 13: lz4_seed}
    for i, payload in data.items():
        write("archive_read", f"{i:02d}-valid", bytes([i]) + payload)
        write("archive_read", f"{i:02d}-empty", bytes([i]))
    for f in sorted((ROOT / "rust/tests/data").glob("rar_*.rar")):
        if f.stat().st_size <= MAX_LEN["archive_read"] - 1:
            write("archive_read", f"08-{f.stem}", b"\x08" + f.read_bytes())


def lock_matches() -> bool:
    def keys(path):
        lock = tomllib.loads(path.read_text())
        return {(p["name"], p["version"], p.get("source"), p.get("checksum")) for p in lock["package"] if p.get("source")}
    return keys(ROOT / "rust/Cargo.lock") <= keys(ROOT / "rust/fuzz/Cargo.lock")


def run_logged(cmd, log: Path, timeout: int, env=None):
    """No shell interpolation; deadline covers the whole build/run subprocess."""
    with log.open("wb") as f:
        try:
            p = subprocess.Popen(cmd, cwd=ROOT / "rust", env=env, stdout=f, stderr=subprocess.STDOUT,
                                 start_new_session=True)
        except OSError as exc:
            f.write(str(exc).encode()); return 127, False
        try:
            return p.wait(timeout=timeout), False
        except subprocess.TimeoutExpired:
            # Cargo can own compiler/fuzzer descendants. Bound the whole session.
            try: os.killpg(p.pid, signal.SIGKILL)
            except ProcessLookupError: pass
            p.wait()
            return 124, True


def completed_runs(text: str) -> int | None:
    counts = [int(n) for n in re.findall(r"\bDone\s+(\d+)\s+runs\b", text)]
    counts += [int(n) for n in re.findall(r"#(\d+)\s+DONE\b", text)]
    return max(counts) if counts else None


def classify(code: int, timed_out: bool, executed: int | None, expected: int, artifacts: list[str]) -> str:
    if artifacts:
        return "FAIL"
    if timed_out or code in (124, 127):
        return "INCOMPLETE"
    if code != 0:
        return "FAIL"
    return "PASS" if executed is not None and executed >= expected else "INCOMPLETE"


def main(argv=None) -> int:
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--profile", choices=PROFILES, default="smoke")
    p.add_argument("--output", type=Path, required=True, help="New or empty dedicated evidence directory")
    p.add_argument("--seed", type=int, default=20261229)
    args = p.parse_args(argv)
    if args.seed < 1 or args.seed > 2**31-1: p.error("seed must be in 1..2^31-1")
    out = args.output.resolve()
    if out.exists() and (not out.is_dir() or any(out.iterdir())):
        p.error("output must be a new or empty directory")
    out.mkdir(parents=True, exist_ok=True)
    report = {"profile": args.profile, "seed": args.seed, "toolchain": TOOLCHAIN,
              "cargo_fuzz": CARGO_FUZZ_VERSION, "status": "INCOMPLETE", "targets": []}
    def finish(status, reason=None):
        report["status"] = status
        if reason: report["reason"] = reason
        (out / "report.json").write_text(json.dumps(report, indent=2) + "\n")
        print(f"Fuzz {status}: {out / 'report.json'}", flush=True)
        return {"PASS": 0, "FAIL": 1, "INCOMPLETE": 2}[status]
    # Report only genuine evidence for the production lock's dependency versions.
    try:
        if not lock_matches(): return finish("INCOMPLETE", "fuzz dependency lock differs from production")
    except (OSError, ValueError, KeyError) as e:
        return finish("INCOMPLETE", f"lock check: {e}")
    if not shutil.which("cargo"):
        return finish("INCOMPLETE", "cargo and pinned nightly are required")
    try:
        check = subprocess.run(["cargo", f"+{TOOLCHAIN}", "fuzz", "--version"], capture_output=True, text=True, timeout=30, check=False)
    except (OSError, subprocess.SubprocessError) as e:
        return finish("INCOMPLETE", f"fuzz tool lookup: {e}")
    if check.returncode != 0 or check.stdout.strip() != f"cargo-fuzz {CARGO_FUZZ_VERSION}":
        return finish("INCOMPLETE", "pinned cargo-fuzz is not available")
    try:
        report["revision"] = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True, timeout=10).strip()
    except (OSError, subprocess.SubprocessError): pass
    seeds = out / "corpus"; seed_dir(seeds)
    report["seed_files"] = {t: {f.name: hashlib.sha256(f.read_bytes()).hexdigest() for f in sorted((seeds/t).iterdir())} for t in TARGETS}
    # Cargo-fuzz's CLI doesn't accept --locked. Detect lock modifications and refuse a result.
    lock = ROOT / "rust/fuzz/Cargo.lock"; lock_digest = hashlib.sha256(lock.read_bytes()).hexdigest()
    report["lock_sha256"] = lock_digest
    budgets, seconds = PROFILES[args.profile]
    env = os.environ.copy(); env.setdefault("CARGO_BUILD_JOBS", "2")
    with tempfile.TemporaryDirectory(prefix="karchiver-fuzz-") as temp:
        env["TMPDIR"] = temp
        build = ["cargo", f"+{TOOLCHAIN}", "fuzz", "build", "--codegen-units", "8"]
        code, timed = run_logged(build, out / "build.log", 1800, env)
        if code != 0 or timed: return finish("INCOMPLETE", "sanitized fuzz build failed or exceeded deadline; see build.log")
        if hashlib.sha256(lock.read_bytes()).hexdigest() != lock_digest:
            return finish("INCOMPLETE", "fuzz lock changed during build")
        for target, budget in zip(TARGETS, budgets):
            artifact_dir = out / "artifacts" / target; artifact_dir.mkdir(parents=True)
            log = out / (target + ".log")
            cmd = ["cargo", f"+{TOOLCHAIN}", "fuzz", "run", "--codegen-units", "8", target,
                   str(seeds / target), "--", f"-seed={args.seed}", f"-runs={budget}",
                   f"-max_total_time={seconds}", f"-max_len={MAX_LEN[target]}", "-timeout=15",
                   "-rss_limit_mb=1536", "-print_final_stats=1", f"-artifact_prefix={artifact_dir}/"]
            print(f"{target}: {budget} minimum executions", flush=True)
            started = time.monotonic(); code, timed = run_logged(cmd, log, seconds + 120, env)
            actual = completed_runs(log.read_text(errors="replace"))
            artifacts = [f.name for f in artifact_dir.iterdir() if f.is_file()]
            status = classify(code, timed, actual, budget, artifacts)
            report["targets"].append({"target":target,"status":status,"expected_runs":budget,"executed_runs":actual,
                  "exit_code":code,"outer_timeout":timed,"seconds":round(time.monotonic()-started,2),"artifacts":artifacts,"log":log.name,
                  "max_len":MAX_LEN[target],"rss_limit_mb":1536,"per_input_timeout":15})
            (out / "report.json").write_text(json.dumps(report, indent=2) + "\n")
    statuses = [t["status"] for t in report["targets"]]
    if "FAIL" in statuses: return finish("FAIL")
    if len(statuses) != len(TARGETS) or "INCOMPLETE" in statuses: return finish("INCOMPLETE")
    if hashlib.sha256(lock.read_bytes()).hexdigest() != lock_digest: return finish("INCOMPLETE", "lock changed")
    return finish("PASS")

if __name__ == "__main__":
    raise SystemExit(main())

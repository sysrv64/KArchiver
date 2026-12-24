#!/bin/sh
# build.sh REPOSITORY baseline|candidate TARGET_DIR DRIVER
set -eu
repo=$(cd "$1" && pwd)
case "$2" in baseline) cfg='' ;; candidate) cfg='--cfg sift_next' ;; *) exit 2 ;; esac
target=$(mkdir -p "$3" && cd "$3" && pwd)
case "$4" in /*) driver=$4 ;; *) driver="$PWD/$4" ;; esac
here=$(cd "$(dirname "$0")" && pwd)
cd "$repo/rust"
export CARGO_TARGET_DIR="$target" CARGO_PROFILE_RELEASE_LTO=off CARGO_PROFILE_RELEASE_CODEGEN_UNITS=16
cargo build --locked --release --lib
python3 - "$here/driver.rs" "$target/release" "$driver" "$cfg" <<'PYCODE'
from pathlib import Path
import subprocess, sys
src, build, out, cfg = sys.argv[1:]
root = Path(build)
rlibs = list(root.rglob("*.rlib"))
deps = sorted({x.parent for x in rlibs} | {x.parent for x in root.rglob("*.so")})
cmd = ["rustc", "--edition=2024", "-O", *cfg.split(), src]
for d in deps:
    cmd.extend(["-L", f"dependency={d}"])
for d in sorted({x.parent for x in root.rglob("*.a")}):
    cmd.extend(["-L", f"native={d}"])
cmd += ["--extern", f"karchiver_rs={root / 'libkarchiver_rs.rlib'}", "--extern",
        f"serde_json={next(x for x in rlibs if x.name.startswith('libserde_json-'))}", "-o", out]
subprocess.run(cmd, check=True)
PYCODE

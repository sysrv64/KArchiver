#!/usr/bin/env python3
"""Real JNI timings, with separate empty-application-index and repeat passes."""
import argparse
from collections import defaultdict
from pathlib import Path
import os
import subprocess
import statistics
import tempfile


def median_ms(values):
    return f"{statistics.median(values)/1000:.3f}" if values else "NA"


def measure(args):
    variants = [(args.host_jar, args.natives, args.driver)]
    if args.compare:
        variants.append(tuple(args.compare))
    print("variant\tarchive\tquery\tfirst_ms\twarm_ms\tfirst_hits\twarm_hits")
    with tempfile.TemporaryDirectory(dir=args.fixtures.parent) as tmp:
        for f in sorted(args.fixtures.glob("*.?*")):
            if not f.is_file():
                continue
            folder = Path(tmp) / f.name
            folder.mkdir()
            os.link(f, folder / f.name)
            for label, query in [("content", "content:кириллица content:amber-ray"), ("name", "archive:row0767.txt")]:
                records = defaultdict(list)
                # Alternate A-B, B-A so cache and host-load order is balanced.
                for process in range(args.processes):
                    for v in (list(range(len(variants)))[::1 if process % 2 == 0 else -1]):
                        jar, natives, _ = variants[v]
                        cp = os.pathsep.join([str(jar), str(args.jars / "*")])
                        cmd = ["java", "-Xmx192m", f"-Djava.library.path={natives}", "-cp", cp,
                               "com.kerneldroid.karchiver.data.search.HostBenchKt", str(folder), query, "7"]
                        lines = subprocess.check_output(cmd, text=True).splitlines()
                        times = [(int(c[0]), int(c[1]), int(c[2])) for c in (r.split("\t") for r in lines)]
                        assert len(times) == 7, lines
                        records[v].extend(times)
                for v, time in sorted(records.items()):
                    cold = [t for t in time if t[0] == 0]
                    warm = [t for t in time if t[0] != 0]
                    values = [v, f.name, label, median_ms([t[1] for t in cold]), median_ms([t[1] for t in warm]),
                              sorted({t[2] for t in cold}), sorted({t[2] for t in warm})]
                    print(*values, sep="\t", flush=True)
            for v, (_, _, driver) in enumerate(variants):
                lines = subprocess.check_output([driver, "cancel", f, "11"], text=True).splitlines()
                times = [int(r.split("\t")[2]) for r in lines if r.split("\t")[2] != "NA"]
                states = sorted({r.split("\t")[3] for r in lines})
                print(v, f.name, "cancel_ms", median_ms(times), f"({len(times)}/11 in flight)", states, "-", sep="\t", flush=True)


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    for key in ("fixtures", "host_jar", "jars", "natives", "driver"):
        ap.add_argument(key, type=Path)
    ap.add_argument("--processes", type=int, default=4)
    ap.add_argument("--compare", type=Path, nargs=3, metavar=("JAR", "NATIVES", "DRIVER"))
    measure(ap.parse_args())

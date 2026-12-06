#!/usr/bin/env python3
"""Verify that every AppSymbols ligature in AppIcons.kt resolves to a real,
non-tofu GSUB ligature glyph in both Material Symbols Rounded fonts
(outlined FILL=0 and filled FILL=1), and that all Kotlin call sites reference
defined symbols.
"""

import glob
import os
import re
import struct
import sys

REPO_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
APP_ICONS = os.path.join(
    REPO_ROOT,
    "app/src/main/java/com/kerneldroid/karchiver/presentation/components/AppIcons.kt",
)
FONT_DIR = os.path.join(REPO_ROOT, "app/src/main/res/font")
FONTS = [
    "material_symbols_rounded_outlined.ttf",
    "material_symbols_rounded_filled.ttf",
]


def parse_ttf_tables(data: bytes) -> dict[str, tuple[int, int]]:
    num_tables = struct.unpack(">H", data[4:6])[0]
    tables = {}
    for i in range(num_tables):
        off = 12 + i * 16
        tag = data[off : off + 4].decode("ascii")
        t_off, t_len = struct.unpack(">II", data[off + 8 : off + 16])
        tables[tag] = (t_off, t_len)
    return tables


def parse_cmap(data: bytes, cmap_off: int) -> dict[int, int]:
    num_sub = struct.unpack(">H", data[cmap_off + 2 : cmap_off + 4])[0]
    cm = {}
    for i in range(num_sub):
        so = cmap_off + 4 + i * 8
        _, _, sub_off = struct.unpack(">HHI", data[so : so + 8])
        t = cmap_off + sub_off
        fmt = struct.unpack(">H", data[t : t + 2])[0]
        if fmt == 4:
            seg_count = struct.unpack(">H", data[t + 6 : t + 8])[0] // 2
            end_codes = struct.unpack(f">{seg_count}H", data[t + 14 : t + 14 + 2 * seg_count])
            start_codes = struct.unpack(
                f">{seg_count}H", data[t + 16 + 2 * seg_count : t + 16 + 4 * seg_count]
            )
            id_deltas = struct.unpack(
                f">{seg_count}h", data[t + 16 + 4 * seg_count : t + 16 + 6 * seg_count]
            )
            id_range_offs = struct.unpack(
                f">{seg_count}H", data[t + 16 + 6 * seg_count : t + 16 + 8 * seg_count]
            )
            for s in range(seg_count):
                if start_codes[s] == 0xFFFF:
                    continue
                for cp in range(start_codes[s], end_codes[s] + 1):
                    if id_range_offs[s] == 0:
                        gid = (cp + id_deltas[s]) & 0xFFFF
                    else:
                        ro = (
                            t
                            + 16
                            + 6 * seg_count
                            + 2 * s
                            + id_range_offs[s]
                            + 2 * (cp - start_codes[s])
                        )
                        gid = struct.unpack(">H", data[ro : ro + 2])[0]
                        if gid != 0:
                            gid = (gid + id_deltas[s]) & 0xFFFF
                    if gid != 0:
                        cm[cp] = gid
        elif fmt == 12:
            n_groups = struct.unpack(">I", data[t + 12 : t + 16])[0]
            for g in range(n_groups):
                go = t + 16 + g * 12
                sc, ec, sg = struct.unpack(">III", data[go : go + 12])
                for cp in range(sc, ec + 1):
                    cm[cp] = sg + (cp - sc)
    return cm


def parse_coverage(data: bytes, off: int) -> list[int]:
    fmt = struct.unpack(">H", data[off : off + 2])[0]
    if fmt == 1:
        cnt = struct.unpack(">H", data[off + 2 : off + 4])[0]
        return list(struct.unpack(f">{cnt}H", data[off + 4 : off + 4 + 2 * cnt]))
    if fmt == 2:
        cnt = struct.unpack(">H", data[off + 2 : off + 4])[0]
        glyphs = []
        for i in range(cnt):
            s, e, _ = struct.unpack(">HHH", data[off + 4 + i * 6 : off + 10 + i * 6])
            glyphs.extend(range(s, e + 1))
        return glyphs
    return []


def parse_lig_subtable(data: bytes, so: int, ligs: dict[tuple[int, ...], int]) -> None:
    cov_off = so + struct.unpack(">H", data[so + 2 : so + 4])[0]
    cov = parse_coverage(data, cov_off)
    ls_cnt = struct.unpack(">H", data[so + 4 : so + 6])[0]
    for j in range(ls_cnt):
        first_gid = cov[j]
        lso = so + struct.unpack(">H", data[so + 6 + 2 * j : so + 8 + 2 * j])[0]
        lig_cnt = struct.unpack(">H", data[lso : lso + 2])[0]
        for k in range(lig_cnt):
            ligo = lso + struct.unpack(">H", data[lso + 2 + 2 * k : lso + 4 + 2 * k])[0]
            lig_gid, comp_cnt = struct.unpack(">HH", data[ligo : ligo + 4])
            comps = struct.unpack(f">{comp_cnt - 1}H", data[ligo + 4 : ligo + 4 + 2 * (comp_cnt - 1)])
            ligs[(first_gid,) + comps] = lig_gid


def parse_gsub_ligatures(data: bytes, gsub_off: int) -> dict[tuple[int, ...], int]:
    lookup_list_off = gsub_off + struct.unpack(">H", data[gsub_off + 8 : gsub_off + 10])[0]
    lookup_cnt = struct.unpack(">H", data[lookup_list_off : lookup_list_off + 2])[0]
    ligs: dict[tuple[int, ...], int] = {}
    for i in range(lookup_cnt):
        lo = lookup_list_off + struct.unpack(">H", data[lookup_list_off + 2 + 2 * i : lookup_list_off + 4 + 2 * i])[0]
        ltype, _, sub_cnt = struct.unpack(">HHH", data[lo : lo + 6])
        for s in range(sub_cnt):
            so = lo + struct.unpack(">H", data[lo + 6 + 2 * s : lo + 8 + 2 * s])[0]
            actual_type = ltype
            actual_so = so
            if ltype == 7:
                ext_type, ext_off = struct.unpack(">HI", data[so + 2 : so + 8])
                actual_type = ext_type
                actual_so = so + ext_off
            if actual_type == 4:
                parse_lig_subtable(data, actual_so, ligs)
    return ligs


def parse_glyph_sizes(data: bytes, tables: dict[str, tuple[int, int]]) -> list[int]:
    head_off = tables["head"][0]
    index_to_loc_format = struct.unpack(">h", data[head_off + 50 : head_off + 52])[0]
    maxp_off = tables["maxp"][0]
    num_glyphs = struct.unpack(">H", data[maxp_off + 4 : maxp_off + 6])[0]
    loca_off = tables["loca"][0]
    if index_to_loc_format == 0:
        offsets = [x * 2 for x in struct.unpack(f">{num_glyphs + 1}H", data[loca_off : loca_off + 2 * (num_glyphs + 1)])]
    else:
        offsets = list(struct.unpack(f">{num_glyphs + 1}I", data[loca_off : loca_off + 4 * (num_glyphs + 1)]))
    return [offsets[i + 1] - offsets[i] for i in range(num_glyphs)]


def main() -> int:
    src = open(APP_ICONS, encoding="utf-8").read()
    defined = dict(re.findall(r'val\s+(\w+)\s*=\s*AppSymbol\("([a-z0-9_]+)"', src))
    assert defined, "No AppSymbols found in AppIcons.kt"

    # 1. Verify every AppSymbols.<Name> reference in Kotlin exists in AppIcons.kt
    used = set()
    for path in glob.glob(os.path.join(REPO_ROOT, "app/src/main/java/**/*.kt"), recursive=True):
        txt = open(path, encoding="utf-8").read()
        used.update(re.findall(r"AppSymbols\.(\w+)", txt))
    undefined = sorted(used - set(defined.keys()))
    if undefined:
        print(f"FAIL: Undefined AppSymbols referenced in Kotlin: {undefined}")
        return 1

    # 2. Verify every defined symbol resolves to a real non-empty glyph in BOTH fonts
    errors = []
    for fname in FONTS:
        fpath = os.path.join(FONT_DIR, fname)
        if not os.path.isfile(fpath):
            errors.append(f"Missing font file: {fpath}")
            continue
        data = open(fpath, "rb").read()
        tables = parse_ttf_tables(data)
        cm = parse_cmap(data, tables["cmap"][0])
        ligs = parse_gsub_ligatures(data, tables["GSUB"][0])
        glyph_sizes = parse_glyph_sizes(data, tables)

        for sym_name, lig in sorted(defined.items()):
            gids = tuple(cm.get(ord(c), 0) for c in lig)
            if 0 in gids:
                errors.append(f"{fname}: {sym_name} ({lig!r}) has unmapped ASCII char")
                continue
            target_gid = ligs.get(gids, 0)
            if target_gid == 0:
                errors.append(f"{fname}: {sym_name} ({lig!r}) missing GSUB ligature")
                continue
            if target_gid >= len(glyph_sizes) or glyph_sizes[target_gid] <= 0:
                errors.append(f"{fname}: {sym_name} ({lig!r}) resolves to empty glyph gid={target_gid}")

    if errors:
        for e in errors:
            print("FAIL:", e)
        return 1

    print(f"OK: Verified {len(defined)} AppSymbols ({len(used)} used in Kotlin) across {len(FONTS)} fonts with non-empty GSUB glyphs.")
    return 0


if __name__ == "__main__":
    sys.exit(main())

#!/usr/bin/env python3
"""Verify Android string localization integrity across all values*/strings*.xml files.

Checks:
- XML well-formedness and valid <resources> structure.
- Zero duplicate <string>, <plurals>, or <string-array> keys per file and per locale.
- 100% key parity between base values/ and every locale (values-ru, values-zh, ...),
  respecting translatable="false" on base strings.
- Identical format specifiers (%1$s, %1$d, etc.) between base and translated strings
  and plurals, plus positional specifier enforcement for multi-argument strings.
- Consistency between res/xml/locales_config.xml and values-* resource directories.
"""

from __future__ import annotations

import re
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
RES_DIR = REPO_ROOT / "app" / "src" / "main" / "res"
LOCALES_CONFIG = RES_DIR / "xml" / "locales_config.xml"
ANDROID_NS = "{http://schemas.android.com/apk/res/android}"

REQUIRED_LOCALES = ("values-ru", "values-zh")

# Matches Java/Android printf-style format specifiers, including positional (%1$s)
# and escaped percent signs (%%).
FORMAT_SPEC_RE = re.compile(
    r"%(?:(?P<pos>\d+)\$)?[-#+ 0,(]*\d*(?:\.\d+)?(?P<conv>[bBhHsScCdoxXeEfgGaAtTn%])"
)


def extract_format_specifiers(text: str) -> list[str]:
    """Return all non-escaped format specifiers in order of appearance."""
    return [m.group(0) for m in FORMAT_SPEC_RE.finditer(text) if m.group("conv") != "%"]


def load_locale_resources(values_dir: Path) -> dict:
    """Parse all strings*.xml files in a values* directory."""
    strings: dict[str, tuple[str, bool, str]] = {}
    plurals: dict[str, tuple[dict[str, str], str]] = {}
    arrays: dict[str, tuple[list[str], str]] = {}
    duplicates: list[str] = []
    parse_errors: list[str] = []

    xml_files = sorted(values_dir.glob("strings*.xml"))
    for xml_file in xml_files:
        rel = xml_file.relative_to(REPO_ROOT)
        try:
            tree = ET.parse(xml_file)
        except ET.ParseError as exc:
            parse_errors.append(f"{rel}: {exc}")
            continue

        root = tree.getroot()
        if root.tag != "resources":
            parse_errors.append(f"{rel}: expected root <resources>, got <{root.tag}>")
            continue

        file_seen: set[tuple[str, str]] = set()
        for child in root:
            if child.tag not in ("string", "plurals", "string-array"):
                continue
            name = child.attrib.get("name", "").strip()
            if not name:
                parse_errors.append(f"{rel}: <{child.tag}> missing non-empty name attribute")
                continue

            key_id = (child.tag, name)
            if key_id in file_seen:
                duplicates.append(f"{rel}: duplicate <{child.tag} name=\"{name}\"> within file")
            file_seen.add(key_id)

            if child.tag == "string":
                if name in strings:
                    duplicates.append(
                        f"{rel}: duplicate <string name=\"{name}\"> (already in {strings[name][2]})"
                    )
                translatable = child.attrib.get("translatable", "true").lower() != "false"
                text = "".join(child.itertext())
                strings[name] = (text, translatable, str(rel))
            elif child.tag == "plurals":
                if name in plurals:
                    duplicates.append(
                        f"{rel}: duplicate <plurals name=\"{name}\"> (already in {plurals[name][1]})"
                    )
                items: dict[str, str] = {}
                for item in child:
                    if item.tag != "item":
                        continue
                    qty = item.attrib.get("quantity", "").strip()
                    if not qty:
                        parse_errors.append(f"{rel}: <plurals name=\"{name}\"> item missing quantity")
                        continue
                    if qty in items:
                        duplicates.append(
                            f"{rel}: duplicate quantity=\"{qty}\" in <plurals name=\"{name}\">"
                        )
                    items[qty] = "".join(item.itertext())
                plurals[name] = (items, str(rel))
            elif child.tag == "string-array":
                if name in arrays:
                    duplicates.append(
                        f"{rel}: duplicate <string-array name=\"{name}\"> (already in {arrays[name][1]})"
                    )
                values = ["".join(item.itertext()) for item in child if item.tag == "item"]
                arrays[name] = (values, str(rel))

    return {
        "files": xml_files,
        "strings": strings,
        "plurals": plurals,
        "arrays": arrays,
        "duplicates": duplicates,
        "parse_errors": parse_errors,
    }


def discover_locale_dirs() -> list[Path]:
    """Return all values-* directories containing at least one strings*.xml file."""
    return sorted(
        d
        for d in RES_DIR.iterdir()
        if d.is_dir() and d.name.startswith("values-") and any(d.glob("strings*.xml"))
    )


class TestLocalization(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.base_dir = RES_DIR / "values"
        cls.locale_dirs = discover_locale_dirs()
        cls.base_data = load_locale_resources(cls.base_dir)
        cls.locale_data = {d.name: load_locale_resources(d) for d in cls.locale_dirs}

    def test_required_locales_exist(self) -> None:
        found = {d.name for d in self.locale_dirs}
        for req in REQUIRED_LOCALES:
            self.assertIn(req, found, f"Required locale directory {req} not found under {RES_DIR}")
        self.assertGreater(len(self.base_data["files"]), 0, "No base strings*.xml files found")

    def test_xml_well_formedness(self) -> None:
        errors = list(self.base_data["parse_errors"])
        for loc_data in self.locale_data.values():
            errors.extend(loc_data["parse_errors"])
        self.assertEqual(errors, [], "XML parse/structure errors:\n" + "\n".join(errors))

    def test_no_duplicate_keys(self) -> None:
        dups = list(self.base_data["duplicates"])
        for loc_data in self.locale_data.values():
            dups.extend(loc_data["duplicates"])
        self.assertEqual(dups, [], "Duplicate resource keys detected:\n" + "\n".join(dups))

    def test_locale_key_parity(self) -> None:
        base_translatable_strings = {
            k for k, (_, translatable, _) in self.base_data["strings"].items() if translatable
        }
        base_all_strings = set(self.base_data["strings"].keys())
        base_plurals = set(self.base_data["plurals"].keys())
        base_arrays = set(self.base_data["arrays"].keys())

        failures: list[str] = []
        for loc_name, loc_data in sorted(self.locale_data.items()):
            loc_strings = set(loc_data["strings"].keys())
            missing_strings = sorted(base_translatable_strings - loc_strings)
            extra_strings = sorted(loc_strings - base_all_strings)
            if missing_strings:
                failures.append(f"{loc_name}: missing {len(missing_strings)} string(s): {missing_strings}")
            if extra_strings:
                failures.append(f"{loc_name}: extra {len(extra_strings)} string(s): {extra_strings}")

            loc_plurals = set(loc_data["plurals"].keys())
            missing_plurals = sorted(base_plurals - loc_plurals)
            extra_plurals = sorted(loc_plurals - base_plurals)
            if missing_plurals:
                failures.append(f"{loc_name}: missing {len(missing_plurals)} plural(s): {missing_plurals}")
            if extra_plurals:
                failures.append(f"{loc_name}: extra {len(extra_plurals)} plural(s): {extra_plurals}")

            loc_arrays = set(loc_data["arrays"].keys())
            missing_arrays = sorted(base_arrays - loc_arrays)
            extra_arrays = sorted(loc_arrays - base_arrays)
            if missing_arrays:
                failures.append(f"{loc_name}: missing {len(missing_arrays)} string-array(s): {missing_arrays}")
            if extra_arrays:
                failures.append(f"{loc_name}: extra {len(extra_arrays)} string-array(s): {extra_arrays}")

        self.assertEqual(failures, [], "Locale key parity mismatch:\n" + "\n".join(failures))

    def test_format_specifiers_match(self) -> None:
        mismatches: list[str] = []

        # Check multi-argument base strings use positional specifiers (%1$s, %2$d, ...).
        for key, (text, _, rel) in sorted(self.base_data["strings"].items()):
            specs = extract_format_specifiers(text)
            if len(specs) > 1 and any("$" not in s for s in specs):
                mismatches.append(
                    f"{rel}: <string name=\"{key}\"> has multiple format args without positional indices: {specs}"
                )

        for loc_name, loc_data in sorted(self.locale_data.items()):
            for key, (loc_text, _, loc_rel) in sorted(loc_data["strings"].items()):
                if key not in self.base_data["strings"]:
                    continue
                base_text = self.base_data["strings"][key][0]
                base_specs = sorted(extract_format_specifiers(base_text))
                loc_specs = sorted(extract_format_specifiers(loc_text))
                if base_specs != loc_specs:
                    mismatches.append(
                        f"{loc_rel} ({loc_name}): <string name=\"{key}\"> format specifier mismatch: "
                        f"base={base_specs} vs {loc_name}={loc_specs}"
                    )

            for key, (loc_items, loc_rel) in sorted(loc_data["plurals"].items()):
                if key not in self.base_data["plurals"]:
                    continue
                base_items = self.base_data["plurals"][key][0]
                allowed_spec_sets = {
                    tuple(sorted(extract_format_specifiers(v))) for v in base_items.values()
                }
                for qty, loc_text in sorted(loc_items.items()):
                    loc_spec_tuple = tuple(sorted(extract_format_specifiers(loc_text)))
                    if loc_spec_tuple not in allowed_spec_sets:
                        mismatches.append(
                            f"{loc_rel} ({loc_name}): <plurals name=\"{key}\">[{qty}] format specifier mismatch: "
                            f"allowed={sorted(allowed_spec_sets)} vs got={loc_spec_tuple}"
                        )

        self.assertEqual(mismatches, [], "Format specifier mismatches:\n" + "\n".join(mismatches))

    def test_molt_space_wording_distinguishes_archive_size_from_free_space(self) -> None:
        locales = {
            "values": (self.base_data, "archive size", "destination", "pending verification",
                       "no space is reserved", "other storage volumes does not count"),
            "values-ru": (self.locale_data["values-ru"], "размер", "назначения", "проверить",
                          "место не резервируется", "на других томах, не учитывается"),
            "values-zh": (self.locale_data["values-zh"], "大小", "目标卷", "尚待验证",
                          "不会预留空间", "其他存储卷释放的空间不计入"),
        }
        for locale, (data, size, dest, pending, reserved, other) in locales.items():
            with self.subTest(locale=locale):
                strings = data["strings"]
                for key, specs in (
                    ("low_space_zip_stats", ["%1$d", "%2$d", "%3$s"]),
                    ("low_space_zip_done_deleted", ["%1$d", "%2$s"]),
                    ("low_space_zip_done_kept", ["%1$d", "%2$s"]),
                ):
                    for value in data["plurals"][key][0].values():
                        value = value.casefold()
                        self.assertIn(size, value)
                        self.assertEqual(extract_format_specifiers(value), specs)
                for value in data["plurals"]["low_space_zip_pending_stats"][0].values():
                    value = value.casefold()
                    self.assertIn(size, value)
                    self.assertIn(pending, value)
                    # Never display prospective bytes from an interrupted cut.
                    self.assertEqual(extract_format_specifiers(value), ["%1$d", "%2$d"])
                self.assertIn(dest, strings["low_space_zip_free_now"][0].casefold())
                note = strings["low_space_check_estimate_note"][0].casefold()
                for text in (reserved, other, dest):
                    self.assertIn(text, note)

    def test_locales_config_matches_resource_dirs(self) -> None:
        self.assertTrue(LOCALES_CONFIG.is_file(), f"Missing {LOCALES_CONFIG.relative_to(REPO_ROOT)}")
        root = ET.parse(LOCALES_CONFIG).getroot()
        declared = {
            elem.attrib.get(f"{ANDROID_NS}name", "").strip()
            for elem in root.findall("locale")
        }
        self.assertIn("en", declared, "locales_config.xml must declare base locale 'en'")
        for loc in sorted(declared - {"en"}):
            expected_dir = RES_DIR / f"values-{loc}"
            self.assertTrue(
                expected_dir.is_dir() and any(expected_dir.glob("strings*.xml")),
                f"locales_config.xml declares '{loc}' but {expected_dir.relative_to(REPO_ROOT)} has no strings*.xml",
            )


if __name__ == "__main__":
    unittest.main()

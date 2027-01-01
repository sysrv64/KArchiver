#!/usr/bin/env python3
"""Compare compiled APK manifest permissions to a reviewed, exact policy."""

from __future__ import annotations

import argparse
import re
import subprocess
import sys
from pathlib import Path

# Reviewed against the application's source and the signed v2026.12.5-beta
# APK (including permissions contributed by AndroidX and the Nightzuku SDK).
APP_ID = "com.kerneldroid.karchiver"
APP_VARIANTS = {
    "production": APP_ID,
    "testmode": APP_ID + ".testmode",
    "releasegate": APP_ID + ".releasegate",
}
REQUESTED_PERMISSIONS = {
    "android.permission.READ_EXTERNAL_STORAGE": 32,
    "android.permission.WRITE_EXTERNAL_STORAGE": 28,
    "android.permission.READ_MEDIA_IMAGES": None,
    "android.permission.READ_MEDIA_VIDEO": None,
    "android.permission.READ_MEDIA_AUDIO": None,
    "android.permission.MANAGE_EXTERNAL_STORAGE": None,
    "android.permission.REQUEST_INSTALL_PACKAGES": None,
    "android.permission.VIBRATE": None,
    "android.permission.WAKE_LOCK": None,
    "android.permission.FOREGROUND_SERVICE": None,
    "android.permission.FOREGROUND_SERVICE_DATA_SYNC": None,
    "android.permission.POST_NOTIFICATIONS": None,
    "kerneldroid.nightzuku.permission.API": None,
    "moe.shizuku.manager.permission.API_V23": None,
}
SELF_PERMISSION_SUFFIX = ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
NAME = re.compile(r"[A-Za-z_][A-Za-z0-9_.]*")
REQUEST = re.compile(r"uses-permission: name='([^']+)'(?: maxSdkVersion='([0-9]+)')?")
DECLARATION = re.compile(r"permission: ([A-Za-z_][A-Za-z0-9_.]*)")
PACKAGE = re.compile(r"package: ([A-Za-z_][A-Za-z0-9_.]*)")
ELEMENT = re.compile(r"^( +)E: ([\w:-]+) \(line=\d+\)$")
ATTRIBUTE = re.compile(r"^( +)A: http://schemas.android.com/apk/res/android:([\w]+)\(0x[0-9a-fA-F]+\)=(.+)$")


def permission_policy(app_id: str) -> tuple[dict[str, int | None], set[str]]:
    self_permission = app_id + SELF_PERMISSION_SUFFIX
    return {**REQUESTED_PERMISSIONS, self_permission: None}, {self_permission}


def parse_permissions(output: str) -> tuple[str, dict[str, int | None], set[str]]:
    """Fail closed if the pinned AAPT2 format changes or contains unexpected records."""
    package: str | None = None
    requested: dict[str, int | None] = {}
    declared: set[str] = set()
    for line in output.splitlines():
        line = line.strip()
        if not line:
            continue
        if match := PACKAGE.fullmatch(line):
            if package is not None:
                raise ValueError("Duplicate package record")
            package = match[1]
        elif match := REQUEST.fullmatch(line):
            name = match[1]
            if not NAME.fullmatch(name) or name in requested:
                raise ValueError(f"Invalid or duplicate permission: {name!r}")
            requested[name] = int(match[2]) if match[2] is not None else None
        elif match := DECLARATION.fullmatch(line):
            if match[1] in declared:
                raise ValueError(f"Duplicate declaration: {match[1]}")
            declared.add(match[1])
        else:
            raise ValueError(f"Unrecognized AAPT2 permission record: {line!r}")
    if package is None:
        raise ValueError("Missing package record")
    return package, requested, declared


def check_permissions(output: str, app_id: str) -> None:
    package, requested, declared = parse_permissions(output)
    expected_requested, expected_declared = permission_policy(app_id)
    if package != app_id:
        raise ValueError(f"Unexpected APK package: {package!r}")
    if requested != expected_requested or declared != expected_declared:
        extra = sorted(requested.keys() - expected_requested.keys())
        missing = sorted(expected_requested.keys() - requested.keys())
        changed = {
            name: (expected_requested[name], requested[name])
            for name in sorted(requested.keys() & expected_requested.keys())
            if requested[name] != expected_requested[name]
        }
        raise ValueError(
            f"Permission drift: extra={extra}, missing={missing}, maxSdk changes={changed}; "
            f"extra declarations={sorted(declared - expected_declared)}, "
            f"missing declarations={sorted(expected_declared - declared)}"
        )


def check_permission_attributes(output: str, app_id: str) -> None:
    """Cross-check XML records so weakened declaration flags or SDK tags cannot pass."""
    expected_requested, _ = permission_policy(app_id)
    requested: dict[str, int | None] = {}
    declared: set[str] = set()
    active: tuple[int, str, dict[str, str]] | None = None

    def finish() -> None:
        nonlocal active
        if active is None:
            return
        _, kind, fields = active
        active = None
        # AAPT2 prints quoted strings followed by an optional raw value.
        match = re.fullmatch(r'"([A-Za-z_][A-Za-z0-9_.]*)"(?: \(Raw: "\1"\))?', fields.pop("name", ""))
        if not match:
            raise ValueError("Malformed permission name in manifest XML")
        name = match[1]
        if kind == "uses-permission":
            if name in requested:
                raise ValueError(f"Duplicate XML permission: {name}")
            max_sdk = fields.pop("maxSdkVersion", None)
            requested[name] = int(max_sdk, 0) if max_sdk is not None else None
        elif kind == "permission":
            if name in declared:
                raise ValueError(f"Duplicate XML declaration: {name}")
            declared.add(name)
            if int(fields.pop("protectionLevel", "-1"), 0) != 2:
                raise ValueError(f"Declared permission must remain signature-protected: {name}")
        else:
            raise ValueError(f"Unexpected manifest permission element: {kind}")
        if fields:
            raise ValueError(f"Unreviewed permission attributes on {name}: {sorted(fields)}")

    for line in output.splitlines():
        if element := ELEMENT.fullmatch(line):
            indentation = len(element[1])
            if active is not None:
                if indentation > active[0]:
                    raise ValueError("Nested permission element")
                finish()
            kind = element[2]
            if kind.startswith("uses-permission") or kind in {"permission", "permission-group", "permission-tree"}:
                active = (indentation, kind, {})
        elif active is not None:
            attribute = ATTRIBUTE.fullmatch(line)
            if attribute and len(attribute[1]) > active[0]:
                key, value = attribute[2], attribute[3]
                if key in active[2]:
                    raise ValueError(f"Duplicate permission attribute: {key}")
                active[2][key] = value
            elif line.strip():
                raise ValueError(f"Unreviewed permission attribute: {line.strip()!r}")
    finish()
    if requested != expected_requested or declared != {app_id + SELF_PERMISSION_SUFFIX}:
        raise ValueError("Permission XML records differ from the exact reviewed policy")


def check_archive_worker(output: str, *, enabled: bool) -> None:
    """Require a single private isolated service in the compiled manifest."""
    name = APP_ID + ".data.isolation.IsolatedZipInspectionService"
    services: list[dict[str, str]] = []
    current = None
    for line in output.splitlines():
        if element := ELEMENT.fullmatch(line):
            current = None
            if element[2] == "service":
                current = {}
                services.append(current)
        elif current is not None and (attribute := ATTRIBUTE.fullmatch(line)):
            key, value = attribute[2], attribute[3]
            if key in current:
                raise ValueError(f"Duplicate service attribute: {key}")
            current[key] = value
    workers = [s for s in services if s.get("name") in {f'"{name}"', f'"{name}" (Raw: "{name}")'}]
    if len(workers) != 1:
        raise ValueError("Expected exactly one archive worker")
    expected = {"enabled": str(enabled).lower(), "exported": "false", "isolatedProcess": "true"}
    for key, value in expected.items():
        if workers[0].get(key) != value:
            raise ValueError(f"Archive worker requires {key}={value}")


def audit_apk(aapt2: Path, apk: Path, variant: str = "production") -> None:
    if not apk.is_file():
        raise ValueError(f"APK not found: {apk}")
    app_id = APP_VARIANTS[variant]

    def dump(*args: str) -> str:
        return subprocess.check_output([str(aapt2), "dump", *args, str(apk)], text=True, timeout=60)

    check_permissions(dump("permissions"), app_id)
    manifest = dump("xmltree", "--file", "AndroidManifest.xml")
    check_permission_attributes(manifest, app_id)
    check_archive_worker(manifest, enabled=variant != "testmode")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--aapt2", type=Path, required=True)
    parser.add_argument("--variant", choices=APP_VARIANTS, default="production")
    parser.add_argument("apk", nargs="+", type=Path)
    args = parser.parse_args()
    try:
        for apk in args.apk:
            audit_apk(args.aapt2, apk, args.variant)
            print(f"PASS: exact merged manifest permission policy: {apk.name}")
    except (OSError, ValueError, subprocess.SubprocessError) as error:
        print(f"APK permission policy failed: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

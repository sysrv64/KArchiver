#!/usr/bin/env python3
"""Install APKs, configure emulator device state, run AndroidTest suites, and pull screenshots."""

from __future__ import annotations

import argparse
import os
import re
import subprocess
import sys
import time
from pathlib import Path

APP_PACKAGE = "com.kerneldroid.karchiver"
TEST_PACKAGE = "com.kerneldroid.karchiver.test"
TEST_RUNNER = f"{TEST_PACKAGE}/androidx.test.runner.AndroidJUnitRunner"
SCREENSHOT_TEST_CLASS = "com.kerneldroid.karchiver.ShowcaseScreenshotInstrumentedTest"
DEVICE_DOWNLOAD_DIR = "/sdcard/Download"
DEVICE_SCREENSHOT_DIR = f"/sdcard/Android/data/{APP_PACKAGE}/files/screenshots"


def run_adb(args: list[str], check: bool = True, capture: bool = False) -> subprocess.CompletedProcess[str]:
    cmd = ["adb", *args]
    return subprocess.run(cmd, check=check, text=True, capture_output=capture)


def wait_for_device(timeout_sec: int = 180) -> None:
    deadline = time.monotonic() + timeout_sec
    run_adb(["wait-for-device"])
    while time.monotonic() < deadline:
        boot = run_adb(["shell", "getprop", "sys.boot_completed"], check=False, capture=True).stdout.strip()
        if boot == "1":
            pm = run_adb(["shell", "pm", "path", "android"], check=False, capture=True).stdout.strip()
            if pm:
                return
        time.sleep(2)
    raise RuntimeError("Emulator did not finish booting before timeout")


def prepare_device() -> None:
    commands = [
        ["shell", "input", "keyevent", "82"],
        ["shell", "wm", "dismiss-keyguard"],
        ["shell", "svc", "power", "stayon", "true"],
        ["shell", "settings", "put", "global", "window_animation_scale", "0"],
        ["shell", "settings", "put", "global", "transition_animation_scale", "0"],
        ["shell", "settings", "put", "global", "animator_duration_scale", "0"],
        ["shell", "settings", "put", "secure", "show_ime_with_hard_keyboard", "0"],
        ["shell", "settings", "put", "global", "verifier_verify_adb_installs", "0"],
    ]
    for cmd in commands:
        run_adb(cmd, check=False, capture=True)


def install_apks(app_apk: Path, test_apk: Path) -> None:
    run_adb(["uninstall", APP_PACKAGE], check=False, capture=True)
    run_adb(["uninstall", TEST_PACKAGE], check=False, capture=True)
    print(f"Installing app APK: {app_apk}")
    run_adb(["install", "-r", "-t", "-g", str(app_apk)])
    print(f"Installing androidTest APK: {test_apk}")
    run_adb(["install", "-r", "-t", str(test_apk)])
    run_adb(["shell", "appops", "set", "--uid", APP_PACKAGE, "MANAGE_EXTERNAL_STORAGE", "allow"], check=False)
    run_adb(["shell", "pm", "grant", APP_PACKAGE, "android.permission.POST_NOTIFICATIONS"], check=False)


def parse_and_run_instrumentation(extra_args: list[str], label: str) -> tuple[bool, list[tuple[str, str, str]]]:
    cmd = ["adb", "shell", "am", "instrument", "-w", "-r", *extra_args, TEST_RUNNER]
    print(f"Running instrumentation ({label}): {' '.join(cmd)}")
    proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    assert proc.stdout is not None

    results: list[tuple[str, str, str]] = []
    cur_class = ""
    cur_test = ""
    cur_stack: list[str] = []
    in_stack = False
    instrumentation_code: int | None = None
    short_msg = ""

    for raw in proc.stdout:
        line = raw.rstrip("\r\n")
        if line.startswith("INSTRUMENTATION_STATUS: "):
            payload = line[len("INSTRUMENTATION_STATUS: ") :]
            if "=" in payload:
                key, val = payload.split("=", 1)
                if key == "class":
                    cur_class = val.strip()
                    in_stack = False
                elif key == "test":
                    cur_test = val.strip()
                    in_stack = False
                elif key == "stack":
                    cur_stack = [val]
                    in_stack = True
                else:
                    in_stack = False
            elif in_stack:
                cur_stack.append(payload)
        elif line.startswith("INSTRUMENTATION_STATUS_CODE: "):
            in_stack = False
            code = int(line.split(":", 1)[1].strip())
            if cur_class and cur_test and code != 1:
                fqn = f"{cur_class}#{cur_test}"
                if code == 0:
                    status = "PASS"
                elif code == -4:
                    status = "SKIPPED"
                else:
                    status = f"FAIL({code})"
                detail = "\n".join(cur_stack).strip()
                results.append((fqn, status, detail))
                print(f"  [{status}] {fqn}")
                if status.startswith("FAIL") and detail:
                    print(detail)
                cur_stack = []
        elif line.startswith("INSTRUMENTATION_RESULT: shortMsg="):
            short_msg = line.split("=", 1)[1].strip()
            print(f"INSTRUMENTATION_RESULT: {short_msg}")
        elif line.startswith("INSTRUMENTATION_CODE: "):
            instrumentation_code = int(line.split(":", 1)[1].strip())
        elif in_stack:
            cur_stack.append(line)

    exit_code = proc.wait()
    failed = [r for r in results if r[1].startswith("FAIL")]
    ok = exit_code == 0 and instrumentation_code == -1 and len(results) > 0 and not failed and not short_msg
    if not ok:
        print(
            f"Instrumentation ({label}) failed: exit={exit_code}, code={instrumentation_code}, "
            f"total={len(results)}, failed={len(failed)}, shortMsg={short_msg!r}",
            file=sys.stderr,
        )
    return ok, results


def push_showcase_assets(assets_dir: Path) -> None:
    run_adb(["shell", "mkdir", "-p", DEVICE_DOWNLOAD_DIR])
    for folder in ("Documents", "Music", "Pictures"):
        run_adb(["shell", "mkdir", "-p", f"{DEVICE_DOWNLOAD_DIR}/{folder}"])
    for path in sorted(assets_dir.iterdir()):
        if path.is_file():
            target = f"{DEVICE_DOWNLOAD_DIR}/{path.name}"
            print(f"Pushing {path.name} -> {target}")
            run_adb(["push", str(path), target])
            run_adb(
                [
                    "shell",
                    "am",
                    "broadcast",
                    "-a",
                    "android.intent.action.MEDIA_SCANNER_SCAN_FILE",
                    "-d",
                    f"file://{target}",
                ],
                check=False,
                capture=True,
            )


def enable_demo_status_bar() -> None:
    commands = [
        ["shell", "settings", "put", "secure", "anr_show_background", "0"],
        ["shell", "settings", "put", "global", "sysui_demo_allowed", "1"],
        ["shell", "am", "broadcast", "-a", "com.android.systemui.demo", "-e", "command", "enter"],
        ["shell", "am", "broadcast", "-a", "com.android.systemui.demo", "-e", "command", "clock", "-e", "hhmm", "1200"],
        ["shell", "am", "broadcast", "-a", "com.android.systemui.demo", "-e", "command", "network", "-e", "wifi", "show", "-e", "level", "4", "-e", "fully", "true"],
        ["shell", "am", "broadcast", "-a", "com.android.systemui.demo", "-e", "command", "network", "-e", "mobile", "show", "-e", "datatype", "none", "-e", "level", "4"],
        ["shell", "am", "broadcast", "-a", "com.android.systemui.demo", "-e", "command", "notifications", "-e", "visible", "false"],
        ["shell", "am", "broadcast", "-a", "com.android.systemui.demo", "-e", "command", "battery", "-e", "level", "100", "-e", "plugged", "false"],
        ["shell", "am", "broadcast", "-a", "android.intent.action.CLOSE_SYSTEM_DIALOGS"],
        ["shell", "am", "force-stop", "com.google.android.apps.nexuslauncher"],
    ]
    for cmd in commands:
        run_adb(cmd, check=False, capture=True)


def disable_demo_status_bar() -> None:
    run_adb(["shell", "am", "broadcast", "-a", "com.android.systemui.demo", "-e", "command", "exit"], check=False, capture=True)


def pull_screenshots(out_dir: Path) -> list[Path]:
    out_dir.mkdir(parents=True, exist_ok=True)
    for stale_png in out_dir.glob("*.png"):
        stale_png.unlink(missing_ok=True)
    expected = [
        "01_browser.webp",
        "02_settings.webp",
        "03_drawer.webp",
        "04_compress_dialog.webp",
        "05_browser_grid.webp",
        "06_extract_dialog.webp",
        "07_home.webp",
        "08_recents.webp",
    ]
    pulled: list[Path] = []
    for name in expected:
        dst = out_dir / name
        run_adb(["pull", f"{DEVICE_SCREENSHOT_DIR}/{name}", str(dst)])
        if not dst.is_file() or dst.stat().st_size < 1024:
            raise RuntimeError(f"Pulled screenshot {name} is missing or too small")
        try:
            from PIL import Image
            with Image.open(dst) as im:
                im.save(dst, "WEBP", lossless=True, quality=100, method=6)
        except ImportError:
            pass
        pulled.append(dst)
        print(f"Pulled {dst} ({dst.stat().st_size} bytes)")
    return pulled


def write_summary(sections: list[tuple[str, list[tuple[str, str, str]]]]) -> None:
    summary_path = os.environ.get("GITHUB_STEP_SUMMARY")
    if not summary_path:
        return
    with open(summary_path, "a", encoding="utf-8") as fh:
        fh.write("### Android Instrumented Tests\n\n")
        for label, results in sections:
            passed = sum(1 for _, st, _ in results if st == "PASS")
            skipped = sum(1 for _, st, _ in results if st == "SKIPPED")
            failed = sum(1 for _, st, _ in results if st.startswith("FAIL"))
            fh.write(f"#### {label} ({passed} passed, {skipped} skipped, {failed} failed)\n\n")
            fh.write("| Test | Status |\n| --- | --- |\n")
            for fqn, st, _ in results:
                short_name = re.sub(r"^com\.kerneldroid\.karchiver\.", "", fqn)
                fh.write(f"| `{short_name}` | {st} |\n")
            fh.write("\n")


def dump_logcat(target: Path) -> None:
    target.parent.mkdir(parents=True, exist_ok=True)
    res = run_adb(["logcat", "-d", "-v", "time"], check=False, capture=True)
    target.write_text(res.stdout[-200_000:], encoding="utf-8", errors="replace")


def resolve_apks(apk_dir: Path | None, app_apk: Path | None, test_apk: Path | None) -> tuple[Path, Path]:
    if apk_dir is not None:
        all_apks = sorted(p for p in apk_dir.rglob("*.apk") if p.is_file())
        if test_apk is None:
            test_apk = next((p for p in all_apks if "androidTest" in p.name or "androidtest" in p.name.lower()), None)
        if app_apk is None:
            app_apk = next((p for p in all_apks if p != test_apk and "androidtest" not in p.name.lower()), None)
    if app_apk is None or not app_apk.is_file():
        raise RuntimeError(f"App APK not found (apk_dir={apk_dir}, app_apk={app_apk})")
    if test_apk is None or not test_apk.is_file():
        raise RuntimeError(f"AndroidTest APK not found (apk_dir={apk_dir}, test_apk={test_apk})")
    return app_apk, test_apk


def main() -> int:
    parser = argparse.ArgumentParser(description="Run KArchiver Android instrumented tests and screenshot capture.")
    parser.add_argument("--apk-dir", type=Path, default=None)
    parser.add_argument("--app-apk", type=Path, default=None)
    parser.add_argument("--test-apk", type=Path, default=None)
    parser.add_argument("--mode", choices=("functional", "screenshots", "all"), default="functional")
    parser.add_argument("--showcase-assets", type=Path, default=None)
    parser.add_argument("--screenshots-out", type=Path, default=Path("screenshots"))
    parser.add_argument("--theme", choices=("dark", "light", "oled", "system"), default="dark")
    parser.add_argument("--logcat-out", type=Path, default=Path("build/androidTest-logcat.txt"))
    args = parser.parse_args()

    app_apk, test_apk = resolve_apks(args.apk_dir, args.app_apk, args.test_apk)
    wait_for_device()
    prepare_device()
    install_apks(app_apk, test_apk)
    run_adb(["logcat", "-c"], check=False, capture=True)

    sections: list[tuple[str, list[tuple[str, str, str]]]] = []
    overall_ok = True

    if args.mode in ("functional", "all"):
        ok, res = parse_and_run_instrumentation(
            ["-e", "notClass", SCREENSHOT_TEST_CLASS],
            label="Functional Suite",
        )
        sections.append(("Functional Suite", res))
        overall_ok = overall_ok and ok

    if args.mode in ("screenshots", "all"):
        if args.showcase_assets is not None and args.showcase_assets.is_dir():
            push_showcase_assets(args.showcase_assets)
        enable_demo_status_bar()
        try:
            ok, res = parse_and_run_instrumentation(
                ["-e", "class", SCREENSHOT_TEST_CLASS, "-e", "theme", args.theme],
                label="Showcase Screenshots",
            )
        finally:
            disable_demo_status_bar()
        sections.append(("Showcase Screenshots", res))
        if ok:
            pull_screenshots(args.screenshots_out)
        else:
            overall_ok = False

    write_summary(sections)
    if not overall_ok:
        dump_logcat(args.logcat_out)
        print(f"Saved logcat to {args.logcat_out}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())

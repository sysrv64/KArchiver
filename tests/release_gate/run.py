#!/usr/bin/env python3
"""Strict, isolated KArchiver live device + host fuzz release gate (Python 3.10+)."""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time
import zipfile
from dataclasses import dataclass, asdict

ROOT = Path(__file__).resolve().parents[2]
PKG = "com.kerneldroid.karchiver.releasegate"
TEST_PKG = PKG + ".test"
RUNNER = TEST_PKG + "/androidx.test.runner.AndroidJUnitRunner"
CLASS_PREFIX = "com.kerneldroid.karchiver."
# Only suites inspected for private/app-specific paths and no global setting mutation.
ARCHIVE = {
    "ReleaseArchiveGateInstrumentedTest": {
        "strictTreeRoundTripAcrossWritableFormats",
        "independentZipOracleAndFilteredExactTree",
        "unsafePathsAndTruncationCannotModifyGuardOrPublishCorruptFile",
        "duplicateNameIsRejectedByDestructiveMoltAndOrdinaryExtractionStaysBounded",
        "missingSplitVolumeCannotPublishAndRestoredVolumesRoundTrip",
        "passwordFailurePreservesExistingOutputAndArchive",
        "moltReadOnlySpaceEstimateAndInterruptedResume",
    },
    "RustArchiveInstrumentedTest": {
        "extractZipWithModesAndSubdirsOnEmulatedStorageSucceeds",
        "extractTarWithRelativeSymlinkOnEmulatedStorageDoesNotCrash",
        "extractTarWithEscapingSymlinkStillFailsSecurity",
        "extractZipWithRelativeSymlinkOnEmulatedStorageDoesNotCrash",
        "extractSingleGzipOnEmulatedStorageSucceeds",
        "compressAndExtractAllWritableFormatsOnEmulatedStorage",
        "filteredExtractionAndDescriptorAccessPreserveContent",
        "archiveEditsRoundTripAcrossWritableFormats",
        "encryptedArchivesRequirePasswordAndRoundTrip",
        "splitZipRoundTripAndIntegrityOnEmulatedStorage",
        "corruptZipDoesNotReplaceExistingDestination",
    },
    "MoltInstrumentedTest": {
        "extractsAppCreatedArchivesOnAndroid",
        "extractsEncryptedRarWithNestedDirectoriesOnAndroid",
    },
    "MoltDirectSourceInstrumentedTest": {
        "directDescriptorIsPinnedAndCannotCreateOrFollowAReplacement",
        "directArchiveInspectionAndExtractionUseOwnedDescriptorModes",
        "brokerDescriptorStillRequiresApi30AndAnActualNonAppendReadWriteMode",
    },
    "FileWorkflowInstrumentedTest": {
        "fileOperationsAndSearch",
        "foregroundServiceQueueAndCancellation",
    },
}
UI = {
    "DialogStabilityInstrumentedTest": {
        "realNativeWindowAndFooterDoNotResizeWhenAsyncBodyChangesOrReopens",
        "actualSpaceCheckDialogRetryStaysInPlaceAcrossResultAndRefresh",
        "realExtractionDialogCheckSpaceRefreshBackAndNestedPickerKeepNativeRect",
        "actualFolderPickerOverParentRetainsParentWindowWhileLoadingAndClosing",
        "createNameDialogDoesNotFocusTheEditorBeforeUserInput",
    },
    "ExtractOptionLayoutInstrumentedTest": {
        "resolvingSpaceAndRouteKeepsTheOrdinaryCardAtItsInitialHeight",
        "retryStartsInItsFinalPositionAndSurvivesStaleAndBusyStates",
    },
    "PreviewLoadingInstrumentedTest": {
        "backOnTheLoadingPreviewReturnsToItsParent",
    },
    "DualBrowserInstrumentedTest": {
        "passiveBackAndFiltersStayIndependentAcrossSwitchesAndDisable",
        "realIndependentFoldersOwnTheirSelectionAndPasteDestination",
    },
    "SwipeSpacesInstrumentedTest": {
        "swipesKeepBothFullScreenPathsAndSearchIndependent",
        "selectionPreventsPageSwitchButSharedClipboardSurvivesIt",
    },
    "SiftBrowserInstrumentedTest": {
        "exclusionAppliesToOrdinarySearchInBothPanesButNotBrowsing",
        "archiveResultIsActionableAndOldRowsDisappearWhenTyping",
    },
    "BrowserInitializationInstrumentedTest": {
        "cancelledSavedPathInitializationCanBeRetried",
    },
}
# Extra full-app integration is only available on explicitly disposable API 30+ emulators.
EXTERNAL_UI = {
    "ExternalFileSheetInstrumentedTest": {
        "externalArchiveSheetKeepsArchiveActionsWithoutOpen",
        "providerArchiveReturnsToIncomingActionsAndCanBePreviewedAgain",
        "checkSpaceSurvivesBackgroundAndRetainsSelectedDestination",
        "completedVerifyReturnsToIncomingActionsOnBack",
        "verifyAndPreviewReturnToExtractOptionsBeforeIncomingActions",
    },
}
MAX_LOG = 16 * 1024 * 1024
SUCCESS, FAILURE, UNAVAILABLE = "PASS", "FAIL", "INCOMPLETE"


class GateError(RuntimeError):
    pass


@dataclass
class Phase:
    name: str
    status: str
    detail: str
    seconds: float = 0


def aggregate(phases: list[Phase]) -> str:
    if any(x.status == FAILURE for x in phases):
        return FAILURE
    if not phases or any(x.status != SUCCESS for x in phases):
        return UNAVAILABLE
    return SUCCESS


@dataclass
class InstrumentResult:
    status: str
    detail: str
    tests: dict[str, str]


def parse_instrumentation(output: str, exit_code: int, expected: dict[str, set[str]] | dict[str, int]) -> InstrumentResult:
    """The runner's transport exit is not the verdict. Fail closed on omissions."""
    block: dict[str, str] = {}
    active: set[str] = set()
    tests: dict[str, str] = {}
    errors: list[str] = []
    codes: list[int] = []
    short_messages: list[str] = []
    declared_class_counts: dict[str, int] = {}
    total_expected = sum(v if isinstance(v, int) else len(v) for v in expected.values())
    for line in output.splitlines():
        if line.startswith("INSTRUMENTATION_STATUS: "):
            key, sep, value = line[len("INSTRUMENTATION_STATUS: "):].partition("=")
            if sep:
                block[key] = value.strip()
        elif line.startswith("INSTRUMENTATION_STATUS_CODE: "):
            try:
                code = int(line.split(":", 1)[1])
            except ValueError:
                errors.append("malformed status code")
                block = {}
                continue
            if code == 2:
                block = {}
                continue
            cls, method = block.get("class", ""), block.get("test", "")
            key = f"{cls}#{method}"
            if cls in expected and method:
                if "numtests" in block:
                    try:
                        declared_class_counts[cls] = int(block["numtests"])
                    except ValueError:
                        errors.append("invalid numtests")
                if code == 1:
                    if key in active or key in tests:
                        errors.append(f"duplicate start {key}")
                    active.add(key)
                else:
                    if key not in active and code not in (-3, -4):
                        errors.append(f"completion without start {key}")
                    if key in tests:
                        errors.append(f"duplicate completion {key}")
                    active.discard(key)
                    tests[key] = SUCCESS if code == 0 else UNAVAILABLE if code in (-3, -4) else FAILURE
            elif code != 2:
                # Status 2 can be non-test progress; no other unidentifiable completion is acceptable.
                errors.append(f"unidentified/unexpected test event {cls}#{method}, code={code}")
            block = {}
        elif line.startswith("INSTRUMENTATION_RESULT: shortMsg=") or line.startswith("INSTRUMENTATION_RESULT: longMsg="):
            short_messages.append(line.split("=", 1)[1])
        elif line.startswith("INSTRUMENTATION_CODE: "):
            try:
                codes.append(int(line.split(":", 1)[1]))
            except ValueError:
                errors.append("malformed final code")
        elif line.startswith("INSTRUMENTATION_FAILED:") or line.startswith("INSTRUMENTATION_ABORTED:"):
            short_messages.append(line)
    seen = {c: {t.split("#", 1)[1] for t in tests if t.startswith(c + "#")} for c in expected}
    for cls, methods in expected.items():
        if (isinstance(methods, int) and len(seen[cls]) != methods) or (not isinstance(methods, int) and seen[cls] != methods):
            errors.append(f"{cls}: expected {methods}, got {sorted(seen[cls])}")
    for cls, count in declared_class_counts.items():
        # AndroidJUnitRunner reports aggregate count for a comma-separated suite.
        if count != total_expected:
            errors.append(f"{cls}: runner declared {count}, expected {total_expected}")
    if active:
        errors.append(f"unclosed tests: {sorted(active)}")
    if exit_code != 0 or codes != [-1] or short_messages:
        errors.append(f"transport={exit_code} final={codes} messages={short_messages}")
    if not re.search(r"(?m)^OK \(\d+ tests?\)\s*$", output):
        errors.append("runner has no final OK summary")
    else:
        count = int(re.findall(r"(?m)^OK \((\d+) tests?\)\s*$", output)[-1])
        if count != total_expected:
            errors.append(f"runner OK count {count} != {total_expected}")
    failed = [key for key, status in tests.items() if status == FAILURE]
    skipped = [key for key, status in tests.items() if status == UNAVAILABLE]
    crash = any(re.search(r"crash|ANR|process died|process has died", message, re.I) for message in short_messages)
    failure_summary = bool(re.search(r"(?m)^FAILURES!!!\s*$", output))
    if failed or crash or failure_summary:
        return InstrumentResult(FAILURE, f"failed={failed}; protocol errors={errors}", tests)
    if errors or skipped:
        return InstrumentResult(UNAVAILABLE, f"missing/skipped/aborted: {errors}; skipped={skipped}", tests)
    return InstrumentResult(SUCCESS, f"{len(tests)} expected tests completed", tests)


def bounded_command(args: list[str], log: Path, timeout: float, cwd: Path = ROOT) -> tuple[int, str]:
    """Save bounded output to local file and terminate a stalled host command."""
    import threading
    import signal
    stop = threading.Event()
    overflow = threading.Event()
    chunks: list[bytes] = []
    size = 0
    log.parent.mkdir(parents=True, exist_ok=True)
    with log.open("wb") as dst:
        p = subprocess.Popen(args, cwd=cwd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                             start_new_session=(os.name == "posix"))
        assert p.stdout is not None

        def drain() -> None:
            nonlocal size
            while not stop.is_set():
                b = p.stdout.read1(65536)
                if not b:
                    return
                remaining = MAX_LOG - size
                if remaining > 0:
                    piece = b[:remaining]
                    dst.write(piece)
                    chunks.append(piece)
                    size += len(piece)
                if len(b) > remaining:
                    overflow.set()
                    return

        thread = threading.Thread(target=drain, daemon=True)
        thread.start()
        until = time.monotonic() + timeout
        def kill_tree() -> None:
            try:
                if os.name == "posix":
                    os.killpg(p.pid, signal.SIGKILL)
                else:
                    p.kill()
            except ProcessLookupError:
                pass
        expired = False
        while (p.poll() is None or thread.is_alive()) and not overflow.is_set():
            if time.monotonic() >= until:
                expired = True
                kill_tree()
                break
            time.sleep(0.02)
        if overflow.is_set():
            kill_tree()
        p.wait()
        stop.set()
        thread.join(5)
        if thread.is_alive():
            raise GateError(f"Could not drain command output: {args[0]}")
        p.stdout.close()
        if expired or overflow.is_set():
            reason = "timed out" if expired else "exceeded output budget"
            raise GateError(f"{args[0]} {reason}; partial log: {log}")
        return p.returncode, b"".join(chunks).decode("utf-8", "replace")


class Adb:
    def __init__(self, binary: str, serial: str, out: Path):
        self.binary, self.serial, self.out = binary, serial, out
        self.counter = 0
        self.user_id = "0"

    def command(self, *args: str, timeout: float = 30, check: bool = True) -> tuple[int, str]:
        self.counter += 1
        code, value = bounded_command([self.binary, "-s", self.serial, *args],
                                      self.out / "adb" / f"{self.counter:03}-{args[0]}.log", timeout)
        if check and code:
            raise GateError(f"ADB {args[0]} returned {code}: {value[-500:]}")
        return code, value


def pick_device(binary: str, wanted: str | None, out: Path) -> str:
    code, listing = bounded_command([binary, "devices", "-l"], out / "devices.log", 30)
    if code:
        raise GateError("adb devices failed")
    devices = {}
    for line in listing.splitlines():
        parts = line.split()
        if len(parts) >= 2 and parts[1] in ("device", "offline", "unauthorized", "recovery", "sideload", "bootloader"):
            devices[parts[0]] = parts[1]
    if wanted:
        if devices.get(wanted) != "device":
            raise GateError(f"Selected device not available/authorized: {wanted}")
        return wanted
    if len(devices) != 1 or next(iter(devices.values()), "") != "device":
        raise GateError("Specify --serial when multiple devices are present; exactly one authorized device required")
    return next(iter(devices))


def sdk_tool(name: str, explicit: str | None) -> str:
    if explicit:
        return explicit
    found = shutil.which(name)
    if found:
        return found
    sdk = os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME")
    if sdk:
        if name == "adb":
            candidate = Path(sdk) / "platform-tools" / name
            if candidate.is_file():
                return str(candidate)
        else:
            matches = sorted(Path(sdk).glob("build-tools/*/" + name), reverse=True)
            if matches:
                return str(matches[0])
    raise GateError(f"Missing {name}; provide --{name} or configure Android SDK tools")


def hash_file(path: Path) -> str:
    sha = hashlib.sha256()
    with path.open("rb") as f:
        for b in iter(lambda: f.read(65536), b""):
            sha.update(b)
    return sha.hexdigest()


def package_name(badging: str) -> str:
    match = re.search(r"(?m)^package: name='([^']+)'", badging)
    if not match:
        raise GateError("Could not determine APK package identity")
    return match.group(1)


def validate_apks(app: Path, test: Path, aapt: str, apksigner: str, out: Path) -> dict:
    if not app.is_file() or not test.is_file():
        raise GateError("APK pair does not exist")
    info = {}
    signer_sets = []
    for label, file, expected in (("app", app, PKG), ("test", test, TEST_PKG)):
        code, badging = bounded_command([aapt, "dump", "badging", str(file)], out / f"{label}-badging.log", 30)
        if code or package_name(badging) != expected:
            raise GateError(f"{label} APK must use isolated package {expected}")
        if label == "test":
            # Inspect the binary manifest directly; badging may not enumerate instrumentation.
            mcode, manifest = bounded_command([aapt, "dump", "xmltree", str(file), "AndroidManifest.xml"],
                                               out / "test-manifest.log", 30)
            if mcode or not re.search(r'android:targetPackage(?:\([^)]*\))?="?' + re.escape(PKG) + r'(?:"|\s|$)', manifest):
                raise GateError("Instrumentation APK does not target the release-gate package")
            if "androidx.test.runner.AndroidJUnitRunner" not in manifest:
                raise GateError("Unexpected Android instrumentation runner")
        code, signature = bounded_command([apksigner, "verify", "--print-certs", str(file)],
                                           out / f"{label}-signature.log", 60)
        certs = {
            digest.lower()
            for digest in re.findall(
                r"(?m)^(?:Signer #\d+|V\d+(?:\.\d+)? Signer(?: #\d+)?:) certificate SHA-256 digest: ([0-9a-fA-F]+)\s*$",
                signature,
            )
        }
        if code or not certs:
            raise GateError(f"{label} APK signature could not be validated")
        signer_sets.append(certs)
        info[label] = {"path": str(file), "sha256": hash_file(file), "package": expected, "signers": sorted(certs)}
    if signer_sets[0] != signer_sets[1]:
        raise GateError("Application and instrumentation APK signer sets differ")
    with zipfile.ZipFile(app) as z:
        info["native_abis"] = sorted({n.split("/")[1] for n in z.namelist()
                                     if re.fullmatch(r"lib/[^/]+/libkarchiver_rs\.so", n)})
    if not info["native_abis"]:
        raise GateError("Live archive native library is absent from the APK")
    return info


def checked_install(adb: Adb, apk: Path, package: str, owned: list[str]) -> None:
    # No -r, -d, -g or pm clear, ever. Existing isolated installation is not ours.
    _, existing = adb.command("shell", "pm", "path", "--user", adb.user_id, package, check=False)
    if "package:" in existing:
        raise GateError(f"{package} already installed; remove this test-only package manually")
    code, value = adb.command("install", "--user", adb.user_id, "-t", str(apk), timeout=180, check=False)
    # Add only positively confirmed fresh installs. Never uninstall an uncertain installation.
    if code == 0 and re.search(r"(?m)^Success\s*$", value):
        owned.append(package)
    else:
        raise GateError(f"Install {package} not confirmed (no replacement attempted): {value[-500:]}")
    _, current = adb.command("shell", "pm", "path", "--user", adb.user_id, package)
    if "package:" not in current:
        raise GateError(f"Installed package {package} cannot be found")


def existing_packages(adb: Adb) -> None:
    _, users_text = adb.command("shell", "pm", "list", "users")
    users = set(re.findall(r"UserInfo\{(\d+):", users_text))
    if adb.user_id not in users:
        raise GateError("Could not verify all Android user profiles")
    for user in sorted(users):
        _, output = adb.command("shell", "pm", "list", "packages", "-u", "--user", user, PKG)
        if any(line.strip() in ("package:" + PKG, "package:" + TEST_PKG) for line in output.splitlines()):
            raise GateError(f"Existing release gate package detected in Android user {user}; refusing any replacement")


def scoped_logcat(adb: Adb, out: Path) -> None:
    # No device-wide logcat collection or clearing. UID filter is best-effort.
    try:
        _, packages = adb.command("shell", "pm", "list", "packages", "-U", "--user", adb.user_id, PKG, check=False)
        match = re.search(r"(?m)^package:" + re.escape(PKG) + r" uid:(\d+)\s*$", packages)
        if match:
            _, logs = adb.command("logcat", "-d", "--uid=" + match.group(1), "-t", "1500", timeout=20, check=False)
            (out / "app-logcat.txt").write_text(logs, encoding="utf-8")
    except (OSError, GateError):
        pass


def run_suite(adb: Adb, out: Path, label: str, classes: dict[str, set[str]], timeout: int, seed: int) -> Phase:
    started = time.monotonic()
    expected = {CLASS_PREFIX + k: v for k, v in classes.items()}
    try:
        code, raw = bounded_command(
            [adb.binary, "-s", adb.serial, "shell", "am", "instrument", "--user", adb.user_id, "-w", "-r",
             "-e", "class", ",".join(f"{cls}#{method}" for cls, methods in expected.items() for method in sorted(methods)), "-e", "releaseGateSeed", str(seed), RUNNER],
            out / f"{label}-instrumentation.log", timeout)
        result = parse_instrumentation(raw, code, expected)
    except GateError as exc:
        result = InstrumentResult(UNAVAILABLE, str(exc), {})
    (out / f"{label}-tests.json").write_text(json.dumps(asdict(result), indent=2), encoding="utf-8")
    return Phase(label, result.status, result.detail, time.monotonic() - started)


def execute_fuzz(out: Path, timeout: int, skip: bool) -> Phase:
    if skip:
        return Phase("host-fuzz", UNAVAILABLE, "Explicit --no-fuzz: device-only result cannot certify stable release")
    script = ROOT / "tests/fuzz/run.py"
    if not script.is_file():
        return Phase("host-fuzz", UNAVAILABLE, "Missing integrated #4 fuzz runner")
    started = time.monotonic()
    try:
        code, _ = bounded_command([sys.executable, str(script), "--profile", "release", "--output", str(out / "fuzz")],
                                  out / "fuzz.log", timeout)
        report = json.loads((out / "fuzz/report.json").read_text())
        status = report.get("status")
        if code == 0 and status == SUCCESS:
            verdict = SUCCESS
        elif status == FAILURE:
            verdict = FAILURE
        elif code == 1:
            verdict = FAILURE
        else:
            verdict = UNAVAILABLE
        return Phase("host-fuzz", verdict, f"profile=release; exit={code}; report={status}", time.monotonic() - started)
    except (GateError, OSError, ValueError) as exc:
        return Phase("host-fuzz", UNAVAILABLE, str(exc), time.monotonic() - started)


def main(argv=None) -> int:
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--out", type=Path, required=True, help="new local evidence directory (never overwritten)")
    p.add_argument("--serial")
    p.add_argument("--allow-physical", action="store_true")
    p.add_argument("--app-apk", type=Path)
    p.add_argument("--test-apk", type=Path)
    p.add_argument("--adb")
    p.add_argument("--aapt")
    p.add_argument("--apksigner")
    p.add_argument("--seed", type=int, default=20261229)
    p.add_argument("--suite-timeout", type=int, default=1200)
    p.add_argument("--build-timeout", type=int, default=1800)
    p.add_argument("--fuzz-timeout", type=int, default=14400)
    p.add_argument("--no-fuzz", action="store_true")
    p.add_argument("--archive-only", action="store_true")
    p.add_argument("--disposable-emulator-ui", action="store_true",
                   help="Extra incoming-sheet tests; grants all-files app-op only to fresh isolated app on confirmed API 30+ emulator")
    args = p.parse_args(argv)
    if not (0 <= args.seed <= 2**63 - 1):
        p.error("seed outside signed 64-bit range")
    if any(t <= 0 for t in (args.suite_timeout, args.build_timeout, args.fuzz_timeout)):
        p.error("timeouts must be positive")
    if args.archive_only and args.disposable_emulator_ui:
        p.error("--archive-only is incompatible with --disposable-emulator-ui")
    if bool(args.app_apk) != bool(args.test_apk):
        p.error("Supply both APK paths or neither (auto-build)")
    out = args.out.resolve()
    # Protect existing reports and reject accidental reuse.
    try:
        out.mkdir(parents=True, exist_ok=False)
    except OSError as exc:
        p.error(f"Cannot create a new evidence directory: {exc}")
    phases: list[Phase] = []
    report = {"schema": 1, "seed": args.seed, "device": {}, "apk": {}, "phases": [],
              "coverage_tier": "disposable-emulator-extra-ui" if args.disposable_emulator_ui else "isolated-device"}
    adb = None
    owned: list[str] = []
    broad_grant_attempted = False
    try:
        adb_binary = sdk_tool("adb", args.adb)
        aapt = sdk_tool("aapt", args.aapt)
        signer = sdk_tool("apksigner", args.apksigner)
        serial = pick_device(adb_binary, args.serial, out)
        adb = Adb(adb_binary, serial, out)
        _, qemu = adb.command("shell", "getprop", "ro.kernel.qemu")
        _, boot = adb.command("shell", "getprop", "sys.boot_completed")
        if boot.strip() != "1":
            raise GateError("Device is not fully booted")
        if qemu.strip() != "1" and not args.allow_physical:
            raise GateError("Physical/non-confirmed emulator device requires --allow-physical")
        _, current_user = adb.command("shell", "am", "get-current-user")
        if not current_user.strip().isdigit():
            raise GateError("Cannot determine current Android user")
        adb.user_id = current_user.strip()
        _, sdk = adb.command("shell", "getprop", "ro.build.version.sdk")
        _, abi = adb.command("shell", "getprop", "ro.product.cpu.abilist")
        if not sdk.strip().isdigit() or int(sdk.strip()) < 28:
            raise GateError("Strict device suite requires API 28+")
        if args.disposable_emulator_ui and (qemu.strip() != "1" or int(sdk.strip()) < 30):
            raise GateError("Disposable-emulator-only UI tier requires a confirmed emulator at API 30+")
        scales = {}
        for key in ("window_animation_scale", "transition_animation_scale", "animator_duration_scale"):
            _, value = adb.command("shell", "settings", "get", "global", key)
            scales[key] = value.strip()
        report["device"] = {"serial": serial, "api": int(sdk.strip()), "abi": abi.strip(),
                            "emulator": qemu.strip() == "1", "android_user": adb.user_id, "animation_scales": scales}
        existing_packages(adb)
        app, test = args.app_apk, args.test_apk
        if app is None:
            code, _ = bounded_command([str(ROOT / "gradlew"), ":app:assembleDebug", ":app:assembleDebugAndroidTest",
                                       "-Pkarchiver.releaseGate=true", "-Pkarchiver.testMode=false"],
                                      out / "build.log", args.build_timeout)
            if code:
                raise GateError("Live isolated debug build failed; inspect build.log")
            app = ROOT / "app/build/outputs/apk/debug/app-debug.apk"
            test = ROOT / "app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
        assert test is not None
        report["apk"] = validate_apks(app.resolve(), test.resolve(), aapt, signer, out)
        if not set(abi.strip().split(",")) & set(report["apk"]["native_abis"]):
            raise GateError("APK does not contain native archive library for this device ABI")
        checked_install(adb, app.resolve(), PKG, owned)
        checked_install(adb, test.resolve(), TEST_PKG, owned)
        _, instruments = adb.command("shell", "pm", "list", "instrumentation")
        if f"instrumentation:{RUNNER} (target={PKG})" not in instruments:
            raise GateError("Installed runner does not target the isolated package")
        phases.append(Phase("preflight", SUCCESS, "verified isolated APKs, signatures, live native ABI, explicit device"))
        # Default tier never grants broad access. This explicit extra coverage
        # tier is restricted to a confirmed disposable emulator with a fresh app UID.
        if args.disposable_emulator_ui:
            broad_grant_attempted = True
            adb.command("shell", "appops", "set", "--user", adb.user_id, "--uid", PKG, "MANAGE_EXTERNAL_STORAGE", "allow")
            _, op = adb.command("shell", "appops", "get", "--user", adb.user_id, "--uid", PKG, "MANAGE_EXTERNAL_STORAGE")
            if not re.search(r"MANAGE_EXTERNAL_STORAGE:\s*allow\b", op):
                raise GateError("Scoped isolated-app emulator permission not confirmed")
        phases.append(run_suite(adb, out, "archive", ARCHIVE, args.suite_timeout, args.seed))
        if args.archive_only:
            phases.append(Phase("ui", UNAVAILABLE, "Explicit --archive-only"))
        elif int(sdk.strip()) < 29:
            phases.append(Phase("ui", UNAVAILABLE, "Real native window geometry requires API 29+ (WindowInspector)"))
        else:
            phases.append(run_suite(adb, out, "ui", UI, args.suite_timeout, args.seed))
            try:
                valid_motion = all(float(x) > 0 for x in scales.values())
            except ValueError:
                valid_motion = False
            if not valid_motion:
                phases.append(Phase("motion-precondition", UNAVAILABLE, "Animation scales must all be positive for stable UI certification; no global settings changed"))
            else:
                phases.append(Phase("motion-precondition", SUCCESS, "All recorded scales positive"))
            if args.disposable_emulator_ui:
                phases.append(run_suite(adb, out, "external-ui-emulator", EXTERNAL_UI, args.suite_timeout, args.seed))
    except (GateError, OSError, ValueError, zipfile.BadZipFile) as exc:
        phases.append(Phase("device-infrastructure", UNAVAILABLE, str(exc)))
    finally:
        if adb and owned:
            if broad_grant_attempted:
                try:
                    adb.command("shell", "appops", "set", "--user", adb.user_id, "--uid", PKG, "MANAGE_EXTERNAL_STORAGE", "default")
                except (GateError, OSError) as exc:
                    phases.append(Phase("cleanup", UNAVAILABLE, f"Could not reset scoped emulator app-op: {exc}"))
            if aggregate(phases) != SUCCESS:
                scoped_logcat(adb, out)
            for package in reversed(owned):
                try:
                    _, output = adb.command("shell", "pm", "uninstall", "--user", adb.user_id, package, timeout=90, check=False)
                    if not re.search(r"(?m)^Success\s*$", output):
                        phases.append(Phase("cleanup", UNAVAILABLE, f"Manual removal needed for {package}"))
                except (GateError, OSError) as exc:
                    phases.append(Phase("cleanup", UNAVAILABLE, f"Manual removal needed for {package}: {exc}"))
    # Run the host fuzz phase separately even when device prerequisites failed.
    phases.append(execute_fuzz(out, args.fuzz_timeout, args.no_fuzz))
    report["phases"] = [asdict(x) for x in phases]
    report["status"] = aggregate(phases)
    (out / "report.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    for phase in phases:
        print(f"[{phase.status}] {phase.name}: {phase.detail}")
    print(f"FINAL {report['status']} — {out}")
    return {SUCCESS: 0, FAILURE: 1, UNAVAILABLE: 2}[report["status"]]


if __name__ == "__main__":
    sys.exit(main())

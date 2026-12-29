"""Host-only gate tests. No ADB devices or APKs are modified."""
import contextlib
import io
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch
import zipfile

import run as gate


def event(cls, method, code, count):
    return (f"INSTRUMENTATION_STATUS: class={cls}\n"
            f"INSTRUMENTATION_STATUS: test={method}\n"
            f"INSTRUMENTATION_STATUS: numtests={count}\n"
            f"INSTRUMENTATION_STATUS_CODE: {code}\n")


def runner_output(methods, *, complete=True, skip=False, fail=False):
    rows = []
    for index, item in enumerate(methods):
        cls, method = item.split("#")
        rows.append(event(cls, method, 1, len(methods)))
        if complete or index != len(methods) - 1:
            rows.append(event(cls, method, -2 if fail and index == 0 else -4 if skip and index == 0 else 0, len(methods)))
    rows.append(f"Time: 1.0\n\nOK ({len(methods)} tests)\n\nINSTRUMENTATION_CODE: -1\n")
    return "".join(rows)


class ParserTest(unittest.TestCase):
    def setUp(self):
        self.expected = {"c.A": {"one", "two"}}
        self.methods = ["c.A#one", "c.A#two"]

    def test_complete(self):
        self.assertEqual(gate.SUCCESS, gate.parse_instrumentation(runner_output(self.methods), 0, self.expected).status)

    def test_zero_exit_missing_cannot_pass(self):
        self.assertEqual(gate.UNAVAILABLE, gate.parse_instrumentation(runner_output(self.methods, complete=False), 0, self.expected).status)

    def test_fail_skip_and_transport(self):
        self.assertEqual(gate.FAILURE, gate.parse_instrumentation(runner_output(self.methods, fail=True), 0, self.expected).status)
        self.assertEqual(gate.UNAVAILABLE, gate.parse_instrumentation(runner_output(self.methods, skip=True), 0, self.expected).status)
        self.assertEqual(gate.UNAVAILABLE, gate.parse_instrumentation(runner_output(self.methods), 5, self.expected).status)

    def test_wrong_method_count_is_not_enough(self):
        self.assertEqual(gate.UNAVAILABLE, gate.parse_instrumentation(runner_output(["c.A#one", "c.A#wrong"]), 0, self.expected).status)

    def test_progress_is_not_terminal(self):
        raw = runner_output(self.methods).replace(event("c.A", "one", 0, 2),
             event("c.A", "one", 2, 2) + event("c.A", "one", 0, 2))
        self.assertEqual(gate.SUCCESS, gate.parse_instrumentation(raw, 0, self.expected).status)

    def test_no_final_code_and_crash(self):
        raw = runner_output(self.methods).replace("INSTRUMENTATION_CODE: -1", "")
        self.assertEqual(gate.UNAVAILABLE, gate.parse_instrumentation(raw, 0, self.expected).status)
        self.assertEqual(gate.FAILURE, gate.parse_instrumentation(raw + "INSTRUMENTATION_RESULT: shortMsg=Process crashed.\n", 0, self.expected).status)

    def test_duplicate_completion_is_incomplete(self):
        raw = runner_output(self.methods).replace("Time: 1.0", event("c.A", "one", 0, 2) + "Time: 1.0")
        self.assertEqual(gate.UNAVAILABLE, gate.parse_instrumentation(raw, 0, self.expected).status)


class FakeTransport:
    def __init__(self, app, test, *, qemu="1", physical_existing=False, bad_apk=False,
                 skip_test=False, scale="1", two_devices=False, install_fail=False,
                 mismatch_signer=False, wrong_target=False, api="35", v2_signer_format=False):
        self.app, self.test = app, test
        self.qemu, self.physical_existing = qemu, physical_existing
        self.bad_apk, self.skip_test, self.scale = bad_apk, skip_test, scale
        self.two_devices, self.install_fail = two_devices, install_fail
        self.mismatch_signer, self.wrong_target, self.api = mismatch_signer, wrong_target, api
        self.v2_signer_format = v2_signer_format
        self.commands = []
        self.installed = set()

    def __call__(self, args, log, timeout, cwd=gate.ROOT):
        self.commands.append(list(args))
        if args[0] == "adb":
            if args[1] == "devices":
                second = "phone\tdevice model:test\n" if self.two_devices else ""
                return 0, "List of devices attached\nemulator-5554\tdevice model:test\n" + second
            self.assert_serial(args)
            rest = args[3:]
            if rest[:2] == ["shell", "getprop"]:
                return 0, {"ro.kernel.qemu": self.qemu, "sys.boot_completed": "1", "ro.build.version.sdk": self.api,
                           "ro.product.cpu.abilist": "arm64-v8a"}[rest[2]]
            if rest[:3] == ["shell", "am", "get-current-user"]:
                return 0, "0"
            if rest[:3] == ["shell", "settings", "get"]:
                return 0, self.scale
            if rest[:4] == ["shell", "pm", "list", "users"]:
                return 0, "Users:\n UserInfo{0:Owner:13} running\n UserInfo{10:Work:30}\n"
            if rest[:4] == ["shell", "pm", "list", "packages"]:
                return 0, ("package:" + gate.PKG + "\n") if self.physical_existing else ""
            if rest[:3] == ["shell", "pm", "path"]:
                return (0, "package:/data/app/test.apk\n") if rest[-1] in self.installed else (1, "")
            if rest[0] == "install":
                if self.install_fail:
                    return 1, "Failure [INSTALL_FAILED_ALREADY_EXISTS]"
                self.installed.add(gate.PKG if rest[-1] == str(self.app) else gate.TEST_PKG)
                return 0, "Success\n"
            if rest[:4] == ["shell", "pm", "list", "instrumentation"]:
                return 0, f"instrumentation:{gate.RUNNER} (target={gate.PKG})\n"
            if rest[:3] == ["shell", "am", "instrument"]:
                methods = rest[rest.index("class", 0) + 1].split(",")
                return 0, runner_output(methods, skip=self.skip_test)
            if rest[:3] == ["shell", "appops", "set"]:
                if gate.PKG not in rest:
                    raise AssertionError("Non-gate app-op")
                return 0, ""
            if rest[:3] == ["shell", "appops", "get"]:
                return 0, "MANAGE_EXTERNAL_STORAGE: allow"
            if rest[:3] == ["shell", "pm", "uninstall"]:
                self.installed.remove(rest[-1])
                return 0, "Success\n"
            if rest[0] == "logcat":
                return 0, ""
        elif args[0] == "aapt":
            if args[2] == "badging":
                package = gate.PKG if args[3] == str(self.app) else gate.TEST_PKG
                return 0, f"package: name='{('com.kerneldroid.karchiver' if self.bad_apk else package)}' versionCode='1'"
            if args[2] == "xmltree":
                target = "com.kerneldroid.karchiver" if self.wrong_target else gate.PKG
                return 0, f'    E: instrumentation\n      A: android:name(0x01010003)="androidx.test.runner.AndroidJUnitRunner"\n      A: android:targetPackage(0x01010021)="{target}" (Raw: "{target}")'
        elif args[0] == "apksigner":
            digest = "abcd" if self.mismatch_signer and args[-1] == str(self.test) else "eeee"
            if self.v2_signer_format:
                return 0, f"V2 Signer: certificate SHA-256 digest: {digest}\n"
            return 0, f"Signer #1 certificate SHA-256 digest: {digest}"
        raise AssertionError(f"Unhandled mock command {args}")

    @staticmethod
    def assert_serial(args):
        if args[1:3] != ["-s", "emulator-5554"]:
            raise AssertionError(f"Missing selected serial: {args}")


class GateTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.app, self.test = self.root / "app.apk", self.root / "test.apk"
        for path in (self.app, self.test):
            with zipfile.ZipFile(path, "w") as z:
                z.writestr("lib/arm64-v8a/libkarchiver_rs.so", "mock")
        self.out = self.root / "evidence"

    def tearDown(self):
        self.tmp.cleanup()

    def run_gate(self, transport, *extra, fuzz=gate.SUCCESS):
        args = ["--out", str(self.out), "--app-apk", str(self.app), "--test-apk", str(self.test),
                "--adb", "adb", "--aapt", "aapt", "--apksigner", "apksigner", *extra]
        with patch.object(gate, "bounded_command", transport), patch.object(
                gate, "execute_fuzz", side_effect=lambda out, timeout, skip: gate.Phase("host-fuzz", gate.UNAVAILABLE if skip else fuzz, "mock")
        ), contextlib.redirect_stdout(io.StringIO()):
            code = gate.main(args)
        return code, json.loads((self.out / "report.json").read_text())

    def test_full_pass_and_safe_scoped_commands(self):
        fake = FakeTransport(self.app, self.test)
        code, report = self.run_gate(fake)
        self.assertEqual(0, code)
        self.assertEqual(gate.SUCCESS, report["status"])
        self.assertEqual(set(), fake.installed)
        joined = "\n".join(" ".join(x) for x in fake.commands)
        self.assertNotIn("settings put", joined)
        self.assertNotIn("pm clear", joined)
        self.assertNotIn("logcat -c", joined)
        self.assertNotIn("install -r", joined)
        self.assertNotIn("pm uninstall --user 0 com.kerneldroid.karchiver\n", joined)
        self.assertIn("pm uninstall --user 0 " + gate.PKG, joined)
        self.assertNotIn("trashRestoreAndHistory", joined)
        self.assertNotIn("appops", joined)
        self.assertNotIn("ExternalFileSheetInstrumentedTest", joined)

    def test_physical_requires_flag(self):
        fake = FakeTransport(self.app, self.test, qemu="0")
        code, report = self.run_gate(fake)
        self.assertEqual(2, code)
        self.assertIn("requires --allow-physical", report["phases"][0]["detail"])
        self.assertFalse(fake.installed)

    def test_extra_emulator_tier_cannot_touch_physical_device(self):
        fake = FakeTransport(self.app, self.test, qemu="0")
        code, report = self.run_gate(fake, "--allow-physical", "--disposable-emulator-ui")
        self.assertEqual(2, code)
        self.assertFalse(fake.installed)
        self.assertTrue(all("appops" not in cmd and "install" not in cmd for cmd in fake.commands))

    def test_extra_emulator_tier_runs_five_methods_and_resets_scoped_app_op(self):
        fake = FakeTransport(self.app, self.test)
        code, report = self.run_gate(fake, "--disposable-emulator-ui")
        self.assertEqual(0, code)
        self.assertEqual("disposable-emulator-extra-ui", report["coverage_tier"])
        calls = [c for c in fake.commands if "appops" in c]
        self.assertEqual(["allow", "MANAGE_EXTERNAL_STORAGE", "default"], [c[-1] for c in calls])
        self.assertTrue(all(gate.PKG in c and "--user" in c for c in calls))
        tests = json.loads((self.out / "external-ui-emulator-tests.json").read_text())["tests"]
        self.assertEqual(5, len(tests))

    def test_no_replacement_install_and_no_cleanup_of_existing(self):
        fake = FakeTransport(self.app, self.test, physical_existing=True)
        code, _ = self.run_gate(fake)
        self.assertEqual(2, code)
        self.assertTrue(all("install" not in c and "uninstall" not in c for c in fake.commands))

    def test_wrong_apk_namespace_rejected(self):
        fake = FakeTransport(self.app, self.test, bad_apk=True)
        code, _ = self.run_gate(fake)
        self.assertEqual(2, code)
        self.assertFalse(fake.installed)

    def test_wrong_target_rejected(self):
        fake = FakeTransport(self.app, self.test, wrong_target=True)
        code, _ = self.run_gate(fake)
        self.assertEqual(2, code)
        self.assertFalse(fake.installed)

    def test_mismatched_signers_rejected(self):
        fake = FakeTransport(self.app, self.test, mismatch_signer=True)
        code, _ = self.run_gate(fake)
        self.assertEqual(2, code)
        self.assertFalse(fake.installed)

    def test_build_tools_37_v2_signer_format_accepted(self):
        fake = FakeTransport(self.app, self.test, v2_signer_format=True)
        code, report = self.run_gate(fake)
        self.assertEqual(0, code)
        self.assertEqual(gate.SUCCESS, report["status"])

    def test_device_only_cannot_pass(self):
        fake = FakeTransport(self.app, self.test)
        code, report = self.run_gate(fake, "--no-fuzz")
        self.assertEqual(2, code)
        self.assertEqual(gate.UNAVAILABLE, report["status"])

    def test_api28_archive_pass_but_native_window_ui_is_incomplete(self):
        fake = FakeTransport(self.app, self.test, api="28")
        code, report = self.run_gate(fake)
        self.assertEqual(2, code)
        self.assertTrue(any(p["name"] == "archive" and p["status"] == gate.SUCCESS for p in report["phases"]))
        self.assertTrue(any(p["name"] == "ui" and "API 29+" in p["detail"] for p in report["phases"]))
        self.assertFalse((self.out / "ui-tests.json").exists())

    def test_animation_disabled_cannot_pass(self):
        fake = FakeTransport(self.app, self.test, scale="0")
        code, _ = self.run_gate(fake)
        self.assertEqual(2, code)

    def test_ignored_tests_cannot_pass(self):
        fake = FakeTransport(self.app, self.test, skip_test=True)
        code, _ = self.run_gate(fake)
        self.assertEqual(2, code)
        self.assertFalse(fake.installed)

    def test_ambiguous_device_not_selected(self):
        fake = FakeTransport(self.app, self.test, two_devices=True)
        code, _ = self.run_gate(fake)
        self.assertEqual(2, code)
        self.assertEqual([["adb", "devices", "-l"]], fake.commands)

    def test_unconfirmed_install_is_never_uninstalled(self):
        fake = FakeTransport(self.app, self.test, install_fail=True)
        code, _ = self.run_gate(fake)
        self.assertEqual(2, code)
        self.assertTrue(all("uninstall" not in cmd for cmd in fake.commands))


class FuzzTest(unittest.TestCase):
    def test_exact_release_profile_requires_matching_report_and_exit(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp)
            script = path / "tests/fuzz/run.py"
            script.parent.mkdir(parents=True)
            script.write_text("# fixture")
            for exit_code, status, expected in [(0, gate.SUCCESS, gate.SUCCESS), (0, gate.UNAVAILABLE, gate.UNAVAILABLE),
                                                 (1, gate.FAILURE, gate.FAILURE), (2, gate.SUCCESS, gate.UNAVAILABLE)]:
                with self.subTest(exit_code=exit_code, status=status):
                    evidence = path / f"{exit_code}-{status}"
                    evidence.mkdir()
                    def fake_command(args, log, timeout):
                        self.assertEqual([sys.executable, str(script), "--profile", "release", "--output", str(evidence / "fuzz")], args)
                        (evidence / "fuzz").mkdir()
                        (evidence / "fuzz/report.json").write_text(json.dumps({"status": status}))
                        return exit_code, ""
                    with patch.object(gate, "ROOT", path), patch.object(gate, "bounded_command", fake_command):
                        self.assertEqual(expected, gate.execute_fuzz(evidence, 60, False).status)

    def test_fuzz_missing_report_cannot_pass(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(gate, "ROOT", Path(tmp)):
            self.assertEqual(gate.UNAVAILABLE, gate.execute_fuzz(Path(tmp), 60, False).status)


class CommandTest(unittest.TestCase):
    def test_real_host_command(self):
        with tempfile.TemporaryDirectory() as tmp:
            log = Path(tmp) / "out.log"
            status, text = gate.bounded_command([sys.executable, "-c", "print('controlled')"], log, 10)
            self.assertEqual(0, status)
            self.assertEqual("controlled\n", text)
            self.assertEqual(text, log.read_text())

    def test_timeout(self):
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaises(gate.GateError):
                gate.bounded_command([sys.executable, "-c", "import time; time.sleep(10)"], Path(tmp) / "out.log", .1)

    def test_output_limit(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(gate, "MAX_LOG", 128):
            log = Path(tmp) / "out.log"
            with self.assertRaises(gate.GateError):
                gate.bounded_command([sys.executable, "-c", "print('x'*10000)"], log, 10)
            self.assertLessEqual(log.stat().st_size, 128)


if __name__ == "__main__":
    unittest.main()

#!/usr/bin/env python3
"""Regression guards for CI trust boundaries; no GitHub API or runner required."""
import pathlib
import re
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
WORKFLOWS = ROOT / ".github/workflows"


def job(text, name):
    match = re.search(rf"^  {re.escape(name)}:\n(?P<body>.*?)(?=^  [A-Za-z0-9_-]+:\n|\Z)",
                      text, flags=re.MULTILINE | re.DOTALL)
    if match is None:
        raise ValueError(f"Job {name} not found")
    return match["body"]


def permissions_in(text):
    match = re.search(r"^    permissions:\n((?:^      [^\n]+\n)+)", text, flags=re.MULTILINE)
    if not match:
        raise ValueError("Job permissions not explicitly scoped")
    return dict(line.strip().split(": ", 1) for line in match[1].splitlines())


class ReleaseTrustTests(unittest.TestCase):
    def setUp(self):
        self.workflow = (WORKFLOWS / "build.yml").read_text()

    def test_build_job_read_only_and_contains_no_signing_or_release_credentials(self):
        build = job(self.workflow, "build")
        self.assertEqual(permissions_in(build), {"contents": "read"})
        for text in ("secrets.KARCHIVER_KEYSTORE", "secrets.KARCHIVER_STORE_PASSWORD",
                     "secrets.KARCHIVER_KEY_ALIAS", "id-token: write", "gh release"):
            self.assertNotIn(text, build)
        self.assertIn(":app:assembleRelease", build)
        self.assertIn("app-release-unsigned.apk", build)
        self.assertIn("check-apk-permissions.py", build)
        self.assertNotIn("cache: gradle", build)
        self.assertNotIn("Swatinem/rust-cache@", build)

    def test_signing_job_has_only_read_rights_and_revalidates(self):
        signing = job(self.workflow, "sign")
        self.assertEqual(permissions_in(signing), {"contents": "read"})
        self.assertNotIn("./gradlew", signing)
        self.assertNotIn("cargo build", signing)
        self.assertIn("github.event_name != 'pull_request'", signing)
        self.assertIn("github.repository == 'sysrv64/KArchiver'", signing)
        self.assertIn("name: unsigned-github", signing)
        self.assertIn("needs.fdroid-verification.result == 'success'", signing)
        self.assertIn("sha256sum -c github.sha256", signing)
        self.assertEqual(signing.count("check-apk-permissions.py"), 2)

    def test_attestation_and_publication_scopes_do_not_overlap(self):
        attest = job(self.workflow, "attest")
        publish = job(self.workflow, "publish")
        self.assertEqual(permissions_in(attest), {
            "contents": "read", "id-token": "write", "attestations": "write",
        })
        self.assertEqual(permissions_in(publish), {"contents": "write"})
        self.assertNotIn("secrets.KARCHIVER_KEYSTORE", attest)
        self.assertNotIn("secrets.KARCHIVER_KEYSTORE", publish)
        self.assertNotIn("gh release", attest)
        self.assertIn("needs.fdroid-verification.result == 'success'", publish)
        self.assertIn("needs.android-test.result == 'success'", publish)
        self.assertIn("needs.attest.result == 'success'", publish)
        self.assertIn('--target "$COMMIT_SHA"', publish)

    def test_no_privileged_fork_pr_triggers_and_explicit_trusted_metadata_jobs(self):
        for name in ("ai-triage.yml", "project-sync.yml"):
            text = (WORKFLOWS / name).read_text()
            self.assertNotRegex(text, r"(?m)^\s*pull_request_target:")
            self.assertIn("github.repository == 'sysrv64/KArchiver'", text)
            self.assertIn("github.ref_name == github.event.repository.default_branch", text)
        triage = (WORKFLOWS / "ai-triage.yml").read_text()
        self.assertIn("github.event.pull_request.head.repo.full_name == github.repository", triage)
        self.assertNotIn("agent-mode: ${{", triage)
        project = (WORKFLOWS / "project-sync.yml").read_text()
        self.assertIn("schedule:", project)
        self.assertIn("existing_content_ids()", project)

    def test_emulator_credentials_are_isolated_from_the_runner(self):
        emulator = (WORKFLOWS / "emulator.yml").read_text()
        self.assertEqual(permissions_in(job(emulator, "emulator-run")), {"contents": "read"})
        commit = job(emulator, "commit-screenshots")
        self.assertEqual(permissions_in(commit), {"contents": "write"})
        self.assertNotIn("android-emulator-runner@", commit)
        self.assertIn("inputs.commit_screenshots == true", commit)
        self.assertIn("github.event_name != 'pull_request'", commit)
        self.assertIn("persist-credentials: false", commit)
        self.assertIn("Validate and copy only expected WebP screenshots", commit)

    def test_prebuilt_native_selection_is_explicit_and_not_used_for_fdroid(self):
        for name in ("build.yml", "emulator.yml"):
            text = (WORKFLOWS / name).read_text()
            for line in text.splitlines():
                if "-x cargoBuild" in line:
                    self.assertIn("-Pkarchiver.prebuiltNative=true", line)
        self.assertNotIn("karchiver.prebuiltNative", (WORKFLOWS / "fdroid-check.yml").read_text())

    def test_coverage_reports_are_host_only_and_permission_check_in_other_apk_builds(self):
        self.assertIn("cargo llvm-cov --locked", self.workflow)
        self.assertIn(":app:createDebugUnitTestCoverageReport", self.workflow)
        self.assertIn("-Pkarchiver.unitCoverage=true", self.workflow)
        for name in ("fdroid-check.yml", "emulator.yml"):
            self.assertIn("check-apk-permissions.py", (WORKFLOWS / name).read_text())


if __name__ == "__main__":
    unittest.main()

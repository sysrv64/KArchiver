#!/usr/bin/env python3
"""Verify GitHub governance configs, AI triage label parity, and DevOps helper scripts."""

from __future__ import annotations

import json
import py_compile
import re
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
GITHUB_DIR = REPO_ROOT / ".github"
GOV_DIR = GITHUB_DIR / "governance"
AI_TRIAGE_DIR = GITHUB_DIR / "ai-triage"
SCRIPTS_DIR = GITHUB_DIR / "scripts"


class TestDevOpsConfigs(unittest.TestCase):
    def test_governance_json_files_valid(self) -> None:
        labels_cfg = json.loads((GOV_DIR / "labels.json").read_text(encoding="utf-8"))
        types_cfg = json.loads((GOV_DIR / "org-issue-types.json").read_text(encoding="utf-8"))
        fields_cfg = json.loads((GOV_DIR / "org-issue-fields.json").read_text(encoding="utf-8"))

        deleted = {name.lower() for name in labels_cfg.get("delete_labels", [])}
        defined = {item["name"].lower() for item in labels_cfg.get("labels", [])}
        self.assertTrue(defined, "governance/labels.json must define labels")
        self.assertEqual(
            defined & deleted,
            set(),
            "Labels cannot appear in both labels and delete_labels",
        )

        type_names = {item["name"] for item in types_cfg.get("issue_types", [])}
        for stock in ("Bug", "Feature", "Task"):
            self.assertIn(stock, type_names, f"Missing stock Issue Type {stock}")

        field_names = {item["name"] for item in fields_cfg.get("issue_fields", [])}
        self.assertIn("Priority", field_names)

    def test_ai_triage_labels_subset_of_governance_labels(self) -> None:
        gov_cfg = json.loads((GOV_DIR / "labels.json").read_text(encoding="utf-8"))
        triage_cfg = json.loads((AI_TRIAGE_DIR / "labels.json").read_text(encoding="utf-8"))

        gov_names = {item["name"] for item in gov_cfg["labels"]}
        deleted = set(gov_cfg["delete_labels"])
        triage_names = {item["name"] for item in triage_cfg["labels"]}

        self.assertEqual(
            triage_names & deleted,
            set(),
            f"ai-triage/labels.json references deleted labels: {sorted(triage_names & deleted)}",
        )
        self.assertTrue(
            triage_names.issubset(gov_names),
            f"ai-triage/labels.json has unknown labels: {sorted(triage_names - gov_names)}",
        )

    def test_devops_python_scripts_compile(self) -> None:
        scripts = sorted(SCRIPTS_DIR.glob("*.py"))
        self.assertGreaterEqual(len(scripts), 3, "Expected DevOps scripts under .github/scripts/")
        for script in scripts:
            py_compile.compile(str(script), doraise=True)

    def test_workflow_actions_are_sha_pinned(self) -> None:
        uses_re = re.compile(r"^\s*(?:-\s*)?uses:\s*([^\s#]+)")
        sha_re = re.compile(r"^[^@\s]+@[0-9a-f]{40}$")
        workflows = sorted((GITHUB_DIR / "workflows").glob("*.yml"))
        self.assertTrue(workflows, "Expected workflow files under .github/workflows/")
        unpinned: list[str] = []
        for wf in workflows:
            for lineno, line in enumerate(wf.read_text(encoding="utf-8").splitlines(), start=1):
                m = uses_re.match(line)
                if not m:
                    continue
                ref = m.group(1).strip("'\"")
                if ref.startswith("./"):
                    continue
                if not sha_re.match(ref):
                    unpinned.append(f"{wf.relative_to(REPO_ROOT)}:{lineno}: {ref}")
        self.assertEqual(unpinned, [], "Unpinned GitHub Actions found:\n" + "\n".join(unpinned))

    def test_ai_triage_least_privilege(self) -> None:
        wf = (GITHUB_DIR / "workflows" / "ai-triage.yml").read_text(encoding="utf-8")
        self.assertNotIn("actions: write", wf)
        self.assertNotIn("contents: write", wf)
        self.assertIn("contents: read", wf)
        self.assertIn("persist-credentials: false", wf)


if __name__ == "__main__":
    unittest.main()

#!/usr/bin/env python3
"""Verify GitHub governance configs, AI triage label parity, and DevOps helper scripts."""

from __future__ import annotations

import json
import py_compile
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


if __name__ == "__main__":
    unittest.main()

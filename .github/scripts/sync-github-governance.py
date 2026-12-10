#!/usr/bin/env python3
"""Synchronize GitHub repository labels, org Issue Types, and org Issue Fields."""

from __future__ import annotations

import argparse
import json
import subprocess
import sys
import urllib.parse
from pathlib import Path

GOV_DIR = Path(__file__).resolve().parent.parent / "governance"


def gh_api(
    endpoint: str,
    method: str = "GET",
    body: dict | None = None,
    check: bool = True,
) -> tuple[int, str]:
    cmd = ["gh", "api", endpoint, "-X", method, "-H", "Accept: application/vnd.github+json"]
    stdin_data = None
    if body is not None:
        cmd.extend(["--input", "-"])
        stdin_data = json.dumps(body)
    res = subprocess.run(cmd, input=stdin_data, text=True, capture_output=True)
    if check and res.returncode != 0:
        raise RuntimeError(f"gh api {method} {endpoint} failed ({res.returncode}): {res.stderr.strip() or res.stdout.strip()}")
    return res.returncode, res.stdout


def sync_labels(repo: str, dry_run: bool) -> None:
    cfg = json.loads((GOV_DIR / "labels.json").read_text(encoding="utf-8"))
    _, raw = gh_api(f"repos/{repo}/labels?per_page=100")
    existing = {item["name"].lower(): item for item in json.loads(raw)}

    for name in cfg.get("delete_labels", []):
        cur = existing.get(name.lower())
        if cur is None:
            print(f"[labels] skip delete (absent): {name}")
            continue
        encoded = urllib.parse.quote(cur["name"], safe="")
        print(f"[labels] delete: {cur['name']}")
        if not dry_run:
            gh_api(f"repos/{repo}/labels/{encoded}", method="DELETE")

    for spec in cfg.get("labels", []):
        name = spec["name"]
        payload = {
            "name": name,
            "color": spec["color"].lstrip("#"),
            "description": spec.get("description", ""),
        }
        cur = existing.get(name.lower())
        if cur is None:
            print(f"[labels] create: {name}")
            if not dry_run:
                gh_api(f"repos/{repo}/labels", method="POST", body=payload)
        else:
            needs_update = (
                cur["name"] != name
                or cur["color"].lower() != payload["color"].lower()
                or (cur.get("description") or "") != payload["description"]
            )
            if needs_update:
                encoded = urllib.parse.quote(cur["name"], safe="")
                print(f"[labels] update: {name}")
                if not dry_run:
                    gh_api(
                        f"repos/{repo}/labels/{encoded}",
                        method="PATCH",
                        body={"new_name": name, "color": payload["color"], "description": payload["description"]},
                    )
            else:
                print(f"[labels] ok: {name}")


def sync_org_issue_types(org: str, dry_run: bool) -> None:
    cfg = json.loads((GOV_DIR / "org-issue-types.json").read_text(encoding="utf-8"))
    rc, raw = gh_api(f"orgs/{org}/issue-types", check=False)
    if rc != 0:
        raise RuntimeError(
            f"Cannot access orgs/{org}/issue-types. Use a token with organization issue-types admin scope."
        )
    existing = {item["name"].lower(): item for item in json.loads(raw)}
    for spec in cfg.get("issue_types", []):
        name = spec["name"]
        payload = {
            "name": name,
            "description": spec.get("description", ""),
            "color": spec.get("color", "gray"),
            "is_enabled": spec.get("is_enabled", True),
        }
        cur = existing.get(name.lower())
        if cur is None:
            print(f"[issue-types] create: {name}")
            if not dry_run:
                gh_api(f"orgs/{org}/issue-types", method="POST", body=payload)
        else:
            needs_update = (
                cur.get("description") != payload["description"]
                or cur.get("color") != payload["color"]
                or bool(cur.get("is_enabled", True)) != bool(payload["is_enabled"])
            )
            if needs_update:
                print(f"[issue-types] update: {name} (id={cur['id']})")
                if not dry_run:
                    gh_api(f"orgs/{org}/issue-types/{cur['id']}", method="PUT", body=payload)
            else:
                print(f"[issue-types] ok: {name}")


def sync_org_issue_fields(org: str, dry_run: bool) -> None:
    cfg = json.loads((GOV_DIR / "org-issue-fields.json").read_text(encoding="utf-8"))
    rc, raw = gh_api(f"orgs/{org}/issue-fields", check=False)
    if rc != 0:
        raise RuntimeError(
            f"Cannot access orgs/{org}/issue-fields. Use a token with organization issue-fields admin scope."
        )
    existing_list = json.loads(raw)
    if isinstance(existing_list, dict):
        existing_list = existing_list.get("issue_fields", existing_list.get("fields", []))
    existing = {item["name"].lower(): item for item in existing_list}

    for spec in cfg.get("issue_fields", []):
        name = spec["name"]
        payload = {
            "name": name,
            "description": spec.get("description", ""),
            "data_type": spec["data_type"],
            "visibility": spec.get("visibility", "all"),
        }
        if spec.get("options"):
            payload["options"] = spec["options"]
        cur = existing.get(name.lower())
        if cur is None:
            print(f"[issue-fields] create: {name}")
            if not dry_run:
                gh_api(f"orgs/{org}/issue-fields", method="POST", body=payload)
        else:
            print(f"[issue-fields] exists: {name} (id={cur.get('id')})")


def main() -> int:
    parser = argparse.ArgumentParser(description="Sync GitHub labels, org Issue Types, and org Issue Fields.")
    parser.add_argument("--repo", default="sysrv64/KArchiver")
    parser.add_argument("--org", default="sysrv64")
    parser.add_argument("--labels", action="store_true")
    parser.add_argument("--org-types", action="store_true")
    parser.add_argument("--org-fields", action="store_true")
    parser.add_argument("--all", action="store_true")
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()

    do_labels = args.all or args.labels
    do_types = args.all or args.org_types
    do_fields = args.all or args.org_fields
    if not (do_labels or do_types or do_fields):
        do_labels = True

    if do_labels:
        sync_labels(args.repo, args.dry_run)
    if do_types:
        sync_org_issue_types(args.org, args.dry_run)
    if do_fields:
        sync_org_issue_fields(args.org, args.dry_run)
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except RuntimeError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        sys.exit(1)

#!/usr/bin/env python3
"""Consolidated review report (docs/review-orchestration.md): one page per pull request that joins
the deterministic checks, the risk tier and its route, the independent AI review, the risk policy
and review coverage, and says what happens next.

  RESULTS='<toJSON(needs)>' python3 -I tools/review/consolidated_report.py REPORT_DIR

REPORT_DIR holds what the review jobs left (ai-review.md, ai/ai-review.json, policy.md,
coverage.md); any of them may be missing. Prints Markdown for the job summary. Never fails the
build: the gate decides, this only explains. Standard library only.
"""
import json
import os
import re
import sys
from pathlib import Path



def demote(markdown: str) -> str:
    """Section headings one level down, so each report nests under this one."""
    return re.sub(r"(?m)^(#{1,5}) ", lambda m: "#" + m.group(1) + " ", markdown.strip()) + "\n"


def route_text(route: dict) -> str:
    parts = [f"{route.get('approvals', 0)} human approval(s)"]
    if route.get("maintainer"):
        parts.append("one by a maintainer")
    if route.get("design_proposal"):
        parts.append("a design proposal")
    if route.get("auto_merge"):
        parts.append("eligible for auto-merge")
    return ", ".join(parts)


def next_step(checks_ok: bool, manifest: "dict | None") -> str:
    if not checks_ok:
        return "Fix the failing checks first; human review is not requested until they pass."
    if manifest is None:
        return "No risk classification was produced; treat the change as needing a code owner's review."
    tier = manifest.get("tier", "low")
    if manifest.get("decision") in ("would-block", "blocked"):
        ai = " Address the independent AI review's blocking items first."
    else:
        ai = ""
    if tier == "very_low":
        return "Policy-based auto-merge: every check passed and the tier allows merging on green." + ai
    if tier in ("low", "medium"):
        return f"Code owner review: {route_text(manifest.get('route', {}))}." + ai
    extra = " Link the design proposal in the description." if tier == "critical" else ""
    return (f"Domain and architecture review: {route_text(manifest.get('route', {}))}.{extra}" + ai)


def main() -> int:
    directory = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(".")
    try:
        results = json.loads(os.environ.get("RESULTS", "{}") or "{}")
    except json.JSONDecodeError:
        results = {}
    manifest = None
    manifest_file = directory / "ai" / "ai-review.json"
    if manifest_file.is_file():
        try:
            manifest = json.loads(manifest_file.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError):
            manifest = None
    failed = [name for name, need in results.items()
              if need.get("result") not in ("success", "skipped")]
    checks_ok = bool(results) and not failed

    out = ["## Consolidated review report", ""]
    out.append(f"**Required checks:** {'passed' if checks_ok else 'not passed'}"
               + (f" ({', '.join(failed)})" if failed else ""))
    if manifest:
        tier = manifest.get("tier", "?")
        areas = manifest.get("areas") or []
        out.append(f"**Risk tier:** {tier.upper()}" + (f" ({', '.join(areas)})" if areas else ""))
        for reason in (manifest.get("reasons") or [])[:5]:
            out.append(f"- {reason}")
        out.append(f"**Route:** {route_text(manifest.get('route', {}))}")
        reviewers = manifest.get("reviewers") or []
        if reviewers:
            summary = ", ".join(f"{r.get('reviewer')}: {r.get('decision') or r.get('status')}"
                                for r in reviewers)
            out.append(f"**Independent AI review ({manifest.get('mode')}):** {summary}")
    out.append(f"**Next step:** {next_step(checks_ok, manifest)}")
    out += ["", "| Check | Result |", "|---|---|"]
    out += [f"| {name} | {need.get('result')} |" for name, need in results.items()]
    out.append("")
    for name in ("ai-review.md", "policy.md", "coverage.md"):
        section = directory / name
        if section.is_file():
            out.append(demote(section.read_text(encoding="utf-8", errors="replace")))
    print("\n".join(out))
    return 0


if __name__ == "__main__":
    sys.exit(main())

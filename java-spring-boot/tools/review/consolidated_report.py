#!/usr/bin/env python3
"""Consolidated review report (docs/review-orchestration.md): one page per pull request that joins
the deterministic checks, the risk tier and its route, the independent AI review, the risk policy
and review coverage, and says what happens next.

  RESULTS='<toJSON(needs)>' python3 -I tools/review/consolidated_report.py REPORT_DIR

REPORT_DIR holds one directory per review job's artifact, each downloaded by its exact name:
ai/ (ai-review.md, ai/ai-review.json), policy/ (policy.md) and coverage/ (coverage.md); any may be
missing. Prints Markdown for the job summary. It explains and never fails the build: the gate
decides. Text that comes from the change (reasons, areas, reviewer output) is rendered as code, so it
cannot pose as a link or a verdict. Standard library only.
"""
import json
import os
import re
import sys
from pathlib import Path

ORDER = ["very_low", "low", "medium", "high", "critical"]



def code(text, limit=300) -> str:
    """Untrusted text as one inline code span (no link, autolink, image, HTML or emphasis)."""
    flat = " ".join(str(text).split())
    if len(flat) > limit:
        flat = flat[:limit] + "..."
    return "`" + flat.replace("`", "'").replace("|", "\\|") + "`" if flat else ""


def demote(markdown: str) -> str:
    """Section headings one level down, so each report nests under this one."""
    return re.sub(r"(?m)^(#{1,5}) ", lambda m: "#" + m.group(1) + " ", markdown.strip()) + "\n"


def route_text(route) -> str:
    route = route if isinstance(route, dict) else {}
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
    tier = manifest.get("tier") if manifest.get("tier") in ORDER else "low"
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


def render(directory: Path) -> str:
    try:
        results = json.loads(os.environ.get("RESULTS", "{}") or "{}")
    except json.JSONDecodeError:
        results = {}
    if not isinstance(results, dict):
        results = {}
    results = {str(k): (v if isinstance(v, dict) else {}) for k, v in results.items()}
    manifest = None
    manifest_file = directory / "ai" / "ai" / "ai-review.json"
    if manifest_file.is_file():
        try:
            manifest = json.loads(manifest_file.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            manifest = None
    if not isinstance(manifest, dict):
        manifest = None
    failed = [name for name, need in results.items()
              if need.get("result") not in ("success", "skipped")]
    checks_ok = bool(results) and not failed

    out = ["## Consolidated review report", "",
           "_Explains the result; the Engineering Guardrails Gate decides._", ""]
    out.append(f"**Required checks:** {'passed' if checks_ok else 'not passed'}"
               + (f" ({', '.join(failed)})" if failed else ""))
    if manifest:
        tier = manifest.get("tier") if manifest.get("tier") in ORDER else "unknown"
        areas = [a for a in manifest.get("areas") or [] if isinstance(a, str)] \
            if isinstance(manifest.get("areas"), list) else []
        out.append(f"**Risk tier:** {tier.upper()}" + (f" ({code(', '.join(areas))})" if areas else ""))
        reasons = manifest.get("reasons") if isinstance(manifest.get("reasons"), list) else []
        for reason in reasons[:5]:
            out.append(f"- {code(reason)}")
        out.append(f"**Route:** {route_text(manifest.get('route'))}")
        reviewers = [r for r in manifest.get("reviewers") or [] if isinstance(r, dict)] \
            if isinstance(manifest.get("reviewers"), list) else []
        if reviewers:
            summary = ", ".join(f"{code(r.get('reviewer'), 60)}: {code(r.get('decision') or r.get('status'), 40)}"
                                for r in reviewers)
            out.append(f"**Independent AI review ({code(manifest.get('mode'), 20)}):** {summary}")
    out.append(f"**Next step:** {next_step(checks_ok, manifest)}")
    out += ["", "| Check | Result |", "|---|---|"]
    out += [f"| {code(name, 60)} | {code(need.get('result'), 30)} |" for name, need in results.items()]
    out.append("")
    for name in ("ai/ai-review.md", "policy/policy.md", "coverage/coverage.md"):
        section = directory / name
        if section.is_file():
            out.append(demote(section.read_text(encoding="utf-8", errors="replace")))
    return "\n".join(out)


def main() -> int:
    directory = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(".")
    try:
        print(render(directory))
    except Exception as error:  # an explanation must never fail the build
        print(f"## Consolidated review report\n\nNot rendered: {code(repr(error))}")
    return 0


if __name__ == "__main__":
    sys.exit(main())

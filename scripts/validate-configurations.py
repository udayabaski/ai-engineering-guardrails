#!/usr/bin/env python3
"""Repository-wide configuration checks that no single project's tests can see.

  1. Every required check in a ruleset names a job that exists in the workflows of the same scope
     (a renamed job would leave the ruleset waiting forever for a check that never reports).
  2. Every third-party action is pinned to a full commit SHA.
  3. Every workflow declares top-level permissions (least privilege, not the repository default).
  4. Each stack's schema copies match shared-engineering-policies/schemas/.
  5. The Engineering Guardrails Gate job needs every other job of its workflow, so no workflow can be
     left out of the single required check.
  6. Every path the Java registry protects for CODEOWNERS is owned in the repository's root CODEOWNERS.

Usage: python3 -I scripts/validate-configurations.py      (exit 1 and a list of problems on failure)
Standard library only: workflows are read with line patterns, not a YAML parser.
"""
import json
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
# (rulesets directory, workflows directory): the monorepo, and the Java template used standalone.
SCOPES = [(".github/rulesets", ".github/workflows"),
          ("java-spring-boot/.github/rulesets", "java-spring-boot/.github/workflows")]
SCHEMA_COPIES = {"java-spring-boot/docs": ["guardrails.schema.json", "review-result.schema.json"]}
JOB = re.compile(r"^  ([A-Za-z0-9_-]+):\s*$")
NAME = re.compile(r"^    name:\s*(.+?)\s*$")
USES = re.compile(r"^\s*-?\s*uses:\s*([^\s#]+)")


def job_names(workflow: Path) -> set[str]:
    """Check names a workflow reports: each job's name, or its id when it has none."""
    names, in_jobs, current, named = set(), False, None, False
    for line in workflow.read_text(encoding="utf-8").splitlines():
        if re.match(r"^jobs:\s*$", line):
            in_jobs = True
            continue
        if in_jobs and re.match(r"^\S", line):
            in_jobs = False
        if not in_jobs:
            continue
        if m := JOB.match(line):
            if current and not named:
                names.add(current)
            current, named = m.group(1), False
        elif current and (m := NAME.match(line)) and not named:
            names.add(m.group(1).strip("'\""))
            named = True
    if current and not named:
        names.add(current)
    return names


def gate_needs(workflow: Path) -> "tuple[set[str], set[str]] | None":
    """(other job ids, the gate's needs) for a workflow with an Engineering Guardrails Gate, else None."""
    text = workflow.read_text(encoding="utf-8")
    jobs_section = re.search(r"(?ms)^jobs:\n(.*)", text)
    if not jobs_section:
        return None
    blocks = dict(re.findall(r"(?ms)^  ([A-Za-z0-9_-]+):\n(.*?)(?=^  [A-Za-z0-9_-]+:\n|\Z)", jobs_section.group(1)))
    gate = next((job for job, body in blocks.items()
                 if re.search(r"(?m)^    name:\s*Engineering Guardrails Gate\s*$", body)), None)
    if gate is None:
        return None
    body = blocks[gate]
    inline = re.search(r"(?m)^    needs:\s*\[(.*)\]", body)
    listed = ({n.strip() for n in inline.group(1).split(",")} if inline
              else set(re.findall(r"(?m)^      - ([A-Za-z0-9_-]+)\s*$", body)))
    return set(blocks) - {gate}, listed


def owned(codeowners: "list[str]", path: str) -> bool:
    """True if a CODEOWNERS pattern covers the path (a prefix directory, the exact path, or a ** glob)."""
    for pattern in codeowners:
        if pattern.startswith("**/"):
            if re.fullmatch(re.escape(pattern[3:]).replace(r"\*", "[^/]*") , Path(path).name) or path.endswith(pattern[3:]):
                return True
        elif path == pattern.lstrip("/") or (pattern.endswith("/") and path.startswith(pattern.lstrip("/"))):
            return True
    return False


def main() -> int:
    problems = []
    for rulesets, workflows in SCOPES:
        wf_dir = ROOT / workflows
        if not wf_dir.is_dir():
            continue
        names = set()
        for wf in sorted(wf_dir.glob("*.yml")):
            names |= job_names(wf)
            text = wf.read_text(encoding="utf-8")
            if not re.search(r"(?m)^permissions:", text):
                problems.append(f"{wf.relative_to(ROOT)}: no top-level permissions")
            for line in text.splitlines():
                if (m := USES.match(line)) and not m.group(1).startswith("./"):
                    ref = m.group(1).split("@", 1)[1] if "@" in m.group(1) else ""
                    if not re.fullmatch(r"[0-9a-f]{40}", ref):
                        problems.append(f"{wf.relative_to(ROOT)}: {m.group(1)} is not pinned to a commit SHA")
        for rs in sorted((ROOT / rulesets).glob("*.json")) if (ROOT / rulesets).is_dir() else []:
            for rule in json.loads(rs.read_text(encoding="utf-8")).get("rules", []):
                checks = [c["context"] for c in rule.get("parameters", {}).get("required_status_checks", [])]
                for dup in {c for c in checks if checks.count(c) > 1}:
                    problems.append(f"{rs.relative_to(ROOT)}: required check '{dup}' listed twice")
                for check in checks:
                    if check not in names:
                        problems.append(f"{rs.relative_to(ROOT)}: required check '{check}' matches no job in {workflows}/")
        for wf in sorted(wf_dir.glob("*.yml")):
            if (result := gate_needs(wf)) and result[0] != result[1]:
                jobs, listed = result
                problems.append(f"{wf.relative_to(ROOT)}: Engineering Guardrails Gate needs {sorted(listed)}, "
                                f"but the workflow's jobs are {sorted(jobs)}")
    root_owners = [l.split()[0] for l in (ROOT / ".github/CODEOWNERS").read_text(encoding="utf-8").splitlines()
                   if l.strip() and not l.startswith("#")]
    registry = ROOT / "java-spring-boot/guardrails.yaml"
    if registry.is_file():
        for path in re.findall(r"\{path: ([^,]+), hook: (?:true|false), codeowners: true\}", registry.read_text(encoding="utf-8")):
            if not owned(root_owners, "java-spring-boot/" + path.strip()):
                problems.append(f"java-spring-boot/{path.strip()} is protected in guardrails.yaml but not owned in .github/CODEOWNERS")
    shared = ROOT / "shared-engineering-policies" / "schemas"
    for directory, files in SCHEMA_COPIES.items():
        for name in files:
            copy = ROOT / directory / name
            if copy.is_file() and copy.read_bytes() != (shared / name).read_bytes():
                problems.append(f"{directory}/{name} differs from shared-engineering-policies/schemas/{name}")
    if problems:
        print("Configuration problems:\n  " + "\n  ".join(problems))
        return 1
    print("Configuration consistent: required checks, action pins, workflow permissions, schema copies.")
    return 0


if __name__ == "__main__":
    sys.exit(main())

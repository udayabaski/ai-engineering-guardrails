#!/usr/bin/env python3
"""Repository-wide configuration checks that no single project's tests can see.

  1. Every required check in a ruleset names a job of a workflow that runs on pull requests in the
     same scope (a renamed job, or a job of a reusable workflow, which reports as "Caller / job",
     would leave the ruleset waiting forever for a check that never reports).
  2. Every third-party action is pinned to a full commit SHA.
  3. Every workflow declares top-level permissions (least privilege, not the repository default).
  4. Each stack's schema copies match shared-engineering-policies/schemas/.
  5. The Engineering Guardrails Gate job needs every other job of its workflow, so no workflow can be
     left out of the single required check. It runs with if: always(), and its jq filter, evaluated
     against fixtures, passes only when every needed job succeeded (review may be skipped outside
     pull requests): a failed, cancelled or skipped job, or no jobs at all, must fail it.
  6. Every path the Java registry protects for CODEOWNERS is owned in the repository's root CODEOWNERS
     (gitignore-style matching on whole path segments; the last matching line wins).
  7. Nothing runs outside the gate: ci.yml is the only workflow triggered by push or pull_request, and
     every reusable workflow is called from it.

Usage: python3 -I scripts/validate-configurations.py      (exit 1 and a list of problems on failure)
Standard library only: workflows are read with line patterns, not a YAML parser.
"""
import json
import re
import shutil
import subprocess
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


def triggers(text: str) -> set[str]:
    """Events in a workflow's on: block (block-mapping form, as used in this repository)."""
    block = re.search(r"(?ms)^on:\s*\n(.*?)(?=^\S)", text + "\nend:")
    return set(re.findall(r"(?m)^  ([a-z_]+):", block.group(1))) if block else set()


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


def gate_needs(workflow: Path) -> "tuple[set[str], set[str], str] | None":
    """(other job ids, the gate's needs, the gate's body) for a workflow with an Engineering Guardrails
    Gate, else None."""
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
    return set(blocks) - {gate}, listed, body


def gate_problems(body: str, needs: "set[str]") -> "list[str]":
    """The gate must run with if: always(), and its jq filter must fail closed (fixtures below)."""
    problems = []
    if not re.search(r"(?m)^    if:\s*always\(\)\s*$", body):
        problems.append("the gate does not run with if: always(), so a failed dependency would skip it")
    program = re.search(r"jq -e --arg event \"\$EVENT\" '(.*?)'", body, re.S)
    if not program:
        return problems + ["the gate's jq filter (jq -e --arg event \"$EVENT\" '...') was not found"]
    jq = shutil.which("jq")
    if not jq:
        return problems + ["jq is not installed, so the gate's filter could not be evaluated"]
    others = sorted(needs - {"review"}) or ["build"]
    ok = {n: {"result": "success"} for n in others}
    cases = [("all succeeded", {**ok, "review": {"result": "success"}}, "pull_request", True),
             ("no jobs", {}, "pull_request", False),
             ("review skipped on push", {**ok, "review": {"result": "skipped"}}, "push", True),
             ("review skipped on a pull request", {**ok, "review": {"result": "skipped"}}, "pull_request", False)]
    for outcome in ("failure", "cancelled", "skipped"):
        cases.append((f"{others[0]} {outcome}", {**ok, others[0]: {"result": outcome}, "review": {"result": "success"}},
                      "push", False))
    for label, results, event, expected in cases:
        run = subprocess.run([jq, "-e", "--arg", "event", event, program.group(1)], input=json.dumps(results),
                             capture_output=True, text=True, check=False)
        if (run.returncode == 0) != expected:
            problems.append(f"the gate's jq filter {'fails' if expected else 'passes'} when {label} ({event})")
    return problems


def matches(pattern: str, path: str) -> bool:
    """CODEOWNERS (gitignore-style) matching on whole path segments."""
    directory = pattern.endswith("/")
    body = pattern.rstrip("/")
    if body.startswith("**/"):
        prefix, body = "(?:.*/)?", body[3:]
    elif body.startswith("/") or "/" in body:
        prefix, body = "", body.lstrip("/")
    else:
        prefix = "(?:.*/)?"
    regex = (re.escape(body).replace(r"\*\*", ".*").replace(r"\*", "[^/]*").replace(r"\?", "[^/]"))
    return re.fullmatch(prefix + regex + ("/.*" if directory else "(?:/.*)?"), path) is not None


def owned(codeowners: "list[tuple[str, list[str]]]", path: str) -> bool:
    """True if the last CODEOWNERS line that matches the path names at least one owner."""
    result = False
    for pattern, owners in codeowners:
        if matches(pattern, path):
            result = bool(owners)
    return result


def codeowners_entries(text: str) -> "list[tuple[str, list[str]]]":
    entries = []
    for line in text.splitlines():
        line = line.split(" #", 1)[0].strip()
        if line and not line.startswith("#"):
            pattern, *owners = line.split()
            entries.append((pattern, owners))
    return entries


def main() -> int:
    problems = []
    for rulesets, workflows in SCOPES:
        wf_dir = ROOT / workflows
        if not wf_dir.is_dir():
            continue
        names = set()
        ci = wf_dir / "ci.yml"
        called = set(re.findall(r"uses:\s*\./\.github/workflows/([\w.-]+)", ci.read_text(encoding="utf-8"))) \
            if ci.is_file() else set()
        for wf in sorted(wf_dir.glob("*.yml")):
            text = wf.read_text(encoding="utf-8")
            events = triggers(text)
            if "pull_request" in events:
                names |= job_names(wf)
            if wf.name != "ci.yml" and events & {"push", "pull_request", "pull_request_target"}:
                problems.append(f"{wf.relative_to(ROOT)}: runs on push or pull_request outside ci.yml, so the "
                                "gate does not cover it (make it workflow_call and call it from ci.yml)")
            if "workflow_call" in events and wf.name not in called:
                problems.append(f"{wf.relative_to(ROOT)}: reusable workflow not called from {workflows}/ci.yml")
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
                        problems.append(f"{rs.relative_to(ROOT)}: required check '{check}' matches no job of a "
                                        f"pull_request workflow in {workflows}/")
        for wf in sorted(wf_dir.glob("*.yml")):
            if not (result := gate_needs(wf)):
                continue
            jobs, listed, body = result
            if jobs != listed:
                problems.append(f"{wf.relative_to(ROOT)}: Engineering Guardrails Gate needs {sorted(listed)}, "
                                f"but the workflow's jobs are {sorted(jobs)}")
            problems += [f"{wf.relative_to(ROOT)}: {p}" for p in gate_problems(body, listed)]
    root_owners = codeowners_entries((ROOT / ".github/CODEOWNERS").read_text(encoding="utf-8"))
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
    print("Configuration consistent: required checks, action pins, workflow permissions, schema copies, "
          "gate coverage and fail-closed filter, CODEOWNERS coverage.")
    return 0


if __name__ == "__main__":
    sys.exit(main())

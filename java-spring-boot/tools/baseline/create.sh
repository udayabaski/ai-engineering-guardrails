#!/usr/bin/env bash
# Baseline mode for an existing project (docs/adoption.md): record today's SpotBugs and PMD findings
# as tracked debt so the gate fails only on NEW findings, and set the coverage floor to today's level.
#
#   tools/baseline/create.sh            create config/baseline/ from the current code
#   tools/baseline/create.sh --prune    drop entries that no longer occur (fixed debt); never adds
#
# Afterwards the "baseline" Maven profile is active automatically (it is keyed on the files).
# BaselineDebtTest is the ratchet: the recorded debt may shrink, never grow. Adding entries to the
# baseline files to hide a new finding needs code-owner review (config/ is protected).
set -euo pipefail
cd "$(dirname "$0")/../.."
command -v python3 >/dev/null || { echo "error: python3 is required" >&2; exit 1; }
mode=create
[[ "${1:-}" == "--prune" ]] && mode=prune
if [[ $mode == create && -e config/baseline ]]; then
  echo "error: config/baseline already exists; use --prune to drop fixed findings" >&2; exit 1
fi
if [[ $mode == prune && ! -e config/baseline ]]; then
  echo "error: no config/baseline to prune" >&2; exit 1
fi

echo "Analyzing the current code (SpotBugs, PMD, tests for coverage) ..."
# Report goals only (they never fail the build), without the baseline profile so every current
# finding is reported; tests run with the coverage agent.
./mvnw -B -q clean test pmd:pmd spotbugs:spotbugs jacoco:report -P '!baseline' -Dmaven.test.failure.ignore=true >/dev/null

mkdir -p config/baseline
MODE="$mode" python3 -I - <<'PY'
import csv, json, math, os, re, xml.etree.ElementTree as ET
from datetime import date
from pathlib import Path

prune = os.environ["MODE"] == "prune"

def key(bug):
    cls = bug.find("Class"); method = bug.find("Method")
    return (bug.get("type"), cls.get("classname") if cls is not None else "",
            (method.get("name"), method.get("signature")) if method is not None else None)

# SpotBugs: its own result file is a valid exclusion ("bugs file") for exactly these bugs.
spotbugs = ET.parse("target/spotbugsXml.xml").getroot()
if prune:  # keep the old baseline's entries that still occur; new findings are not added
    current = {key(b) for b in spotbugs.findall("BugInstance")}
    spotbugs = ET.parse("config/baseline/spotbugs-baseline.xml").getroot()
    for bug in spotbugs.findall("BugInstance"):
        if key(bug) not in current:
            spotbugs.remove(bug)
bugs = spotbugs.findall("BugInstance")
Path("config/baseline/spotbugs-baseline.xml").write_bytes(ET.tostring(spotbugs, encoding="utf-8"))

# PMD: class=Rule,Rule lines (maven-pmd-plugin excludeFromFailureFile).
by_class = {}
pmd = ET.parse("target/pmd.xml").getroot()
for violation in pmd.iter():
    if violation.tag.endswith("violation"):
        cls = (violation.get("package", "") + "." + violation.get("class", "")).strip(".")
        by_class.setdefault(cls, set()).add(violation.get("rule"))
if prune:
    old = {}
    for line in Path("config/baseline/pmd-baseline.properties").read_text(encoding="utf-8").splitlines():
        if line and not line.startswith("#"):
            c, rules = line.split("=", 1)
            old[c] = set(rules.split(","))
    by_class = {c: r & old.get(c, set()) for c, r in by_class.items() if r & old.get(c, set())}
Path("config/baseline/pmd-baseline.properties").write_text(
    "# Known PMD violations at baseline time; remove lines as they are fixed.\n"
    + "".join(f"{c}={','.join(sorted(r))}\n" for c, r in sorted(by_class.items())), encoding="utf-8")

# Coverage: floor to today's level, rounded down to whole percent.
covered = missed = bcovered = bmissed = 0
for row in csv.DictReader(open("target/site/jacoco/jacoco.csv", encoding="utf-8")):
    covered += int(row["LINE_COVERED"]); missed += int(row["LINE_MISSED"])
    bcovered += int(row["BRANCH_COVERED"]); bmissed += int(row["BRANCH_MISSED"])
line = math.floor(100 * covered / max(1, covered + missed)) / 100
branch = math.floor(100 * bcovered / max(1, bcovered + bmissed)) / 100
if not prune:  # pruning never lowers the coverage floor
    pom = Path("pom.xml").read_text(encoding="utf-8")
    pom = re.sub(r"<coverage.line.minimum>[^<]*<", f"<coverage.line.minimum>{min(line, 0.80):.2f}<", pom)
    pom = re.sub(r"<coverage.branch.minimum>[^<]*<", f"<coverage.branch.minimum>{min(branch, 0.70):.2f}<", pom)
    Path("pom.xml").write_text(pom, encoding="utf-8")
    registry = Path("guardrails.yaml")  # keep the canonical registry in step with the pom
    if registry.is_file():
        text = registry.read_text(encoding="utf-8")
        text = re.sub(r"(\n  coverage:\n    line: )\d+", lambda m: m.group(1) + str(round(min(line, 0.80) * 100)), text)
        text = re.sub(r"(\n    branch: )\d+", lambda m: m.group(1) + str(round(min(branch, 0.70) * 100)), text, count=1)
        registry.write_text(text, encoding="utf-8")

previous = json.loads(Path("config/baseline/debt.json").read_text()) if prune else {}
debt = {"created": previous.get("created", date.today().isoformat()), "pruned": date.today().isoformat() if prune else None, "spotbugs": len(bugs),
        "pmd": sum(len(r) for r in by_class.values()), "coverage": {"line": line, "branch": branch}}
Path("config/baseline/debt.json").write_text(json.dumps(debt, indent=2) + "\n", encoding="utf-8")
print(f"Baseline: {debt['spotbugs']} SpotBugs bugs, {debt['pmd']} PMD class/rule pairs, "
      f"coverage floor line {min(line, 0.80):.2f}, branch {min(branch, 0.70):.2f}")
PY
echo "Wrote config/baseline/. Commit it; the gate fails only on findings not recorded there."

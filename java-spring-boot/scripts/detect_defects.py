#!/usr/bin/env python3
"""Seeded-defect detection harness: which layer catches which defect, what it misses, what it costs.

For every case in examples/defects/<case>/ the harness copies the repository to a temporary
directory, overlays the case and runs the project's real gates there. It does this twice:

  defect   src/ of the case (the defective code plus the test a reviewer should require)
  fix      fix/src/ of the case plus the same test. Anything reported here is a false positive,
           and a failing case test here means the test itself is wrong.

Layers (in the order the default gate runs them):

  compile     Error Prone and NullAway (compile errors)
  pmd         PMD with config/pmd/ruleset.xml
  spotbugs    SpotBugs with FindSecBugs and config/spotbugs/exclude.xml
  archunit    ArchitectureTest rules
  repo-tests  the repository's existing tests (guard tests such as ActuatorExposureTest)
  gitleaks    secret scanning of the case's sources (only if gitleaks is available)
  case-test   the case's own test: the negative test a specialist reviewer should require

The repository itself is never modified and no gate is relaxed: report goals (pmd:pmd,
spotbugs:spotbugs) and maven.test.failure.ignore are used only inside the throwaway copy, so every
layer reports even when an earlier one would have stopped the build. --cost additionally measures
Error Prone's overhead by compiling a throwaway copy with the plugin argument removed.

Every layer ends in one status, recorded in results.json:

  PASS            ran, reported nothing
  FINDINGS        ran, reported findings
  NOT_REACHED     an earlier failure (compilation) prevented it from running
  NOT_APPLICABLE  does not apply (the case has no reviewer-required test)
  NOT_RUN         intentionally not executed (--skip-gitleaks)
  ERROR, TIMEOUT  the tool failed: missing report, plugin crash, non-zero exit, time budget exceeded

ERROR and TIMEOUT never become "no findings": the run stops with exit code 3 and keeps the
throwaway directory for inspection. A missing report is an error, not a pass.

Usage:
  python3 -I scripts/detect_defects.py --jobs 4              # run all cases, print a summary
  python3 -I scripts/detect_defects.py --jobs 4 --write      # also update RESULTS.md, results.json
  python3 -I scripts/detect_defects.py --check               # fail if detections differ from case.json
  python3 -I scripts/detect_defects.py --cost 3 --write      # also measure gate cost (median of 3)
  python3 -I scripts/detect_defects.py --case sql-injection --keep
  python3 -I scripts/detect_defects.py --check --skip-gitleaks  # without gitleaks, deliberately
  python3 -I scripts/detect_defects.py --jobs 4 --candidates --write  # also evaluate candidate rules
  python3 -I scripts/detect_defects.py --project reference/order-service --jobs 1 --write

--project runs the cases of another Maven project in this directory (default: the starter). Its cases
live in <project>/examples/defects/ and its results are written there.

--candidates evaluates rules that are not in the gate: the PMD rules in
examples/rule-candidates/pmd-candidates.xml and Error Prone's WARNING-level checks (which compile
but do not fail the build). They run inside the throwaway copy only, never change the gate layers,
and are reported in examples/rule-candidates/CANDIDATES.md: which seeded defects each rule catches,
how often it fires on the corrected code and on the clean sample application. A rule is promoted
into the gate only with that evidence.

--check and --write require gitleaks unless --skip-gitleaks says it is intentionally not run.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import secrets
import shutil
import statistics
import string
import subprocess
import sys
import tempfile
import time
import xml.etree.ElementTree as ET
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass, field
from datetime import datetime
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
PROJECT = Path(".")  # project under test, relative to ROOT; set by --project
CASES_DIR = ROOT / "examples" / "defects"
CONTROLS_DIR = ROOT / "examples" / "controls"
VERDICTS = ("valid-unrelated", "false-positive")  # labels a human assigns; anything unlabelled is "unverified"
ARCH_FQN = "example.guardrails.ArchitectureTest"  # set from the project's sources in main()
TAXONOMY = ROOT.parent / "shared-engineering-policies" / "defect-taxonomy.md"
LAYERS = ["compile", "pmd", "spotbugs", "archunit", "repo-tests", "gitleaks", "case-test"]
DETERMINISTIC = ["compile", "pmd", "spotbugs", "archunit", "repo-tests", "gitleaks"]
LAYER_TITLES = {
    "compile": "Error Prone / NullAway",
    "pmd": "PMD",
    "spotbugs": "SpotBugs / FindSecBugs",
    "archunit": "ArchUnit",
    "repo-tests": "Existing tests",
    "gitleaks": "Gitleaks",
    "case-test": "Reviewer-required test",
}
ARCH_TEST = "ArchitectureTest"  # Surefire reports ArchUnit fields under the simple class name
TEST_LAYERS = ("archunit", "repo-tests", "case-test")
NOT_REACHED = "not reached"
NOT_RUN = "not run"
NOT_APPLICABLE = "not applicable"
MARKERS = (NOT_REACHED, NOT_RUN, NOT_APPLICABLE)
MAVEN_TIMEOUT_S = 1200
GITLEAKS_TIMEOUT_S = 300
COMPILE_ERROR = re.compile(r"^\[ERROR\] (?P<file>/\S+\.java):\[(?P<line>\d+),\d+\] \[(?P<rule>\w+)\]")
COMPILE_WARNING = re.compile(r"^\[WARNING\] (?P<file>/\S+\.java):\[(?P<line>\d+),\d+\] \[(?P<rule>\w+)\]")
CANDIDATES_DIR = ROOT / "examples" / "rule-candidates"
CANDIDATES_PMD = CANDIDATES_DIR / "pmd-candidates.xml"
GATE_PMD_RULESET = ROOT / "config" / "pmd" / "ruleset.xml"
PLACEHOLDER = re.compile(r"@@FAKE_STRIPE_KEY@@")
MOJO = re.compile(r"^(?P<ts>\d\d:\d\d:\d\d\.\d{3}) \[INFO\] --- (?P<plugin>[\w.-]+):[\w.-]+:(?P<goal>[\w-]+) ")
END = re.compile(r"^(?P<ts>\d\d:\d\d:\d\d\.\d{3}) \[INFO\] BUILD (SUCCESS|FAILURE)")
TIMESTAMPS = ["-Dorg.slf4j.simpleLogger.showDateTime=true", "-Dorg.slf4j.simpleLogger.dateTimeFormat=HH:mm:ss.SSS"]
# Maven executions that belong to each gate, for cost attribution.
COST_GROUPS = {
    "enforcer": ["enforcer:enforce"],
    "compile": ["compiler:compile"],
    "test-compile": ["compiler:testCompile"],
    "tests": ["surefire:test"],
    "spotless": ["spotless:check"],
    "pmd": ["pmd:pmd", "pmd:check"],
    "spotbugs": ["spotbugs:spotbugs", "spotbugs:check"],
    "jacoco": ["jacoco:prepare-agent", "jacoco:report", "jacoco:check"],
    "sbom": ["cyclonedx:makeAggregateBom"],
}


@dataclass
class Case:
    name: str
    path: Path
    meta: dict
    test_classes: list[str] = field(default_factory=list)  # fully qualified names
    kind: str = "defect"  # or "control": correct code with no seeded defect


class ToolError(RuntimeError):
    """A gate failed to execute. Never interpreted as "no findings"."""

    def __init__(self, status: str, message: str):
        super().__init__(message)
        self.status = status  # ERROR or TIMEOUT


@dataclass
class Result:
    findings: dict[str, list[str]]  # layer -> sorted unique findings, or [a MARKERS entry]
    seconds: float
    mojo_seconds: dict[str, float] = field(default_factory=dict)
    candidates: list[str] = field(default_factory=list)  # "pmd:Rule (File:line)", "errorprone:Rule (File:line)"

    def status(self, layer: str) -> str:
        found = self.findings[layer]
        if found and found[0] in MARKERS:
            return found[0].upper().replace(" ", "_")
        return "FINDINGS" if found else "PASS"


def load_cases(selected: list[str] | None) -> list[Case]:
    known = set(re.findall(r"^\| `([A-Z]+-[A-Z0-9-]+)` \|", TAXONOMY.read_text(encoding="utf-8"), re.M)) \
        if TAXONOMY.is_file() else None
    cases = []
    for case_dir in sorted(p for p in CASES_DIR.iterdir() if (p / "case.json").is_file()):
        if selected and case_dir.name not in selected:
            continue
        meta = json.loads((case_dir / "case.json").read_text(encoding="utf-8"))
        if known is not None and meta["taxonomy"] not in known:
            sys.exit(f"{case_dir.name}: taxonomy id {meta['taxonomy']} is not in {TAXONOMY}")
        if not (case_dir / "fix" / "src").is_dir():
            sys.exit(f"{case_dir.name}: every case needs a fix/src/ variant")
        if meta.get("fix_is_source"):
            # The fix variant claims to be the production code: it must not drift from it.
            for fix_file in (case_dir / "fix" / "src").rglob("*"):
                source = ROOT / PROJECT / "src" / fix_file.relative_to(case_dir / "fix" / "src")
                if fix_file.is_file() and source.is_file() and fix_file.read_bytes() != source.read_bytes():
                    sys.exit(f"{case_dir.name}: fix/{fix_file.relative_to(case_dir / 'fix')} differs from "
                             f"{source.relative_to(ROOT)}; regenerate the case from the current source")
        validate_labels(case_dir.name, meta)
        test_root = case_dir / "src" / "test" / "java"
        tests = sorted(
            str(p.relative_to(test_root))[: -len(".java")].replace(os.sep, ".")
            for p in test_root.rglob("*Test.java")
        ) if test_root.is_dir() else []
        cases.append(Case(case_dir.name, case_dir, meta, tests))
    return cases


def validate_labels(name: str, meta: dict) -> None:
    for ref, label in meta.get("labels", {}).items():
        if label.get("verdict") not in VERDICTS or not label.get("reason"):
            sys.exit(f"{name}: label {ref} needs a verdict in {VERDICTS} and a reason")


def load_controls(selected: list[str] | None) -> list[Case]:
    """Clean controls: correct code exercising risky APIs; any finding on them is noise by construction."""
    if not CONTROLS_DIR.is_dir():
        return []
    controls = []
    for control_dir in sorted(p for p in CONTROLS_DIR.iterdir() if (p / "case.json").is_file()):
        if selected and control_dir.name not in selected:
            continue
        meta = json.loads((control_dir / "case.json").read_text(encoding="utf-8"))
        validate_labels(control_dir.name, meta)
        controls.append(Case(control_dir.name, control_dir, meta, [], "control"))
    return controls


def copy_repository(dest: Path) -> None:
    listed = subprocess.run(
        ["git", "ls-files", "-z", "--cached", "--others", "--exclude-standard"],
        cwd=ROOT, check=True, capture_output=True,
    ).stdout.decode().split("\0")
    for rel in filter(None, listed):
        if "examples" in Path(rel).parts:
            continue
        src = ROOT / rel
        if not src.is_file():
            continue  # deleted in the working tree
        target = dest / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(src, target)


def overlay(src_root: Path, dest: Path, only: str | None = None) -> list[str]:
    """Copy src_root/** over dest/src/**; returns main-source paths relative to src/main/java."""
    fake_key = "sk_live_" + "".join(secrets.choice(string.ascii_letters + string.digits) for _ in range(24))
    main = []
    for src in src_root.rglob("*"):
        rel = src.relative_to(src_root)
        if not src.is_file() or (only and rel.parts[0] != only):
            continue
        target = dest / "src" / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(PLACEHOLDER.sub(fake_key, src.read_text(encoding="utf-8")), encoding="utf-8")
        if rel.parts[:2] == ("main", "java"):
            main.append(str(Path(*rel.parts[2:])))
    return sorted(main)


def mojo_durations(output: str) -> dict[str, float]:
    marks = []
    for line in output.splitlines():
        if m := MOJO.match(line):
            marks.append((f'{m["plugin"]}:{m["goal"]}', m["ts"]))
        elif m := END.match(line):
            marks.append(("end", m["ts"]))
    durations: dict[str, float] = {}
    for (name, start), (_, stop) in zip(marks, marks[1:]):
        delta = (datetime.strptime(stop, "%H:%M:%S.%f") - datetime.strptime(start, "%H:%M:%S.%f")).total_seconds()
        durations[name] = durations.get(name, 0.0) + (delta + 86400 if delta < 0 else delta)
    return durations


def run_maven(work: Path, goals: list[str], log: Path) -> tuple[int, str]:
    name = "mvnw.cmd" if os.name == "nt" else "mvnw"
    wrapper = next(d / name for d in (work, *work.parents) if (d / name).is_file())
    cmd = [str(wrapper), "-B", *TIMESTAMPS, *goals]
    try:
        proc = subprocess.run(cmd, cwd=work, capture_output=True, text=True, timeout=MAVEN_TIMEOUT_S)
    except subprocess.TimeoutExpired as exc:
        log.write_text(str(exc.stdout or "") + str(exc.stderr or ""), encoding="utf-8")
        raise ToolError("TIMEOUT", f"Maven exceeded {MAVEN_TIMEOUT_S} s; see {log}") from exc
    output = proc.stdout + proc.stderr
    log.write_text(output, encoding="utf-8")
    return proc.returncode, output


def compile_findings(output: str, work: Path, pattern: re.Pattern = COMPILE_ERROR,
                     main_files: list[str] | None = None) -> list[str]:
    """Error Prone/NullAway diagnostics; with main_files, only those in the injected main sources."""
    wanted = None if main_files is None else {str((work / "src" / "main" / "java" / f).resolve()) for f in main_files}
    found = set()
    for line in output.splitlines():
        match = pattern.match(line.split(" ", 1)[1] if line[:1].isdigit() else line)
        if match:
            path = Path(match["file"]).resolve()
            if wanted is not None and str(path) not in wanted:
                continue
            found.add(f'{match["rule"]} ({path.name}:{match["line"]})')
    return sorted(found)


def gate_pmd_rules() -> set[str]:
    return set(re.findall(r'<rule ref="[^"]*/(\w+)"', GATE_PMD_RULESET.read_text(encoding="utf-8")))


def enable_candidates(work: Path) -> None:
    """Inside the throwaway copy only: add the candidate PMD rules to the ruleset PMD runs."""
    ruleset = work / "config" / "pmd" / "ruleset.xml"
    text = ruleset.read_text(encoding="utf-8")
    ruleset.write_text(text.replace("</ruleset>", f'  <rule ref="{CANDIDATES_PMD}"/>\n</ruleset>'), encoding="utf-8")


def pmd_findings(work: Path, main_files: list[str] | None) -> list[str]:
    """PMD violations; with main_files, only those in the injected main sources."""
    report = work / "target" / "pmd.xml"
    if not report.is_file():
        raise ToolError("ERROR", f"PMD report {report} is missing: PMD did not run or failed")
    wanted = None if main_files is None else {str((work / "src" / "main" / "java" / f).resolve()) for f in main_files}
    found = set()
    for file_el in ET.parse(report).getroot().iter():
        if file_el.tag.endswith("file") and (wanted is None or str(Path(file_el.get("name", "")).resolve()) in wanted):
            for violation in file_el:
                found.add(f'{violation.get("rule")} ({Path(file_el.get("name")).name}:{violation.get("beginline")})')
    return sorted(found)


def spotbugs_findings(work: Path, main_files: list[str]) -> list[str]:
    report = work / "target" / "spotbugsXml.xml"
    if not report.is_file():
        raise ToolError("ERROR", f"SpotBugs report {report} is missing: SpotBugs did not run or failed")
    wanted = {f.replace(os.sep, "/") for f in main_files}
    found = set()
    for bug in ET.parse(report).getroot().iter("BugInstance"):
        line = bug.find("SourceLine")
        if line is None:
            line = bug.find(".//SourceLine")
        if line is not None and line.get("sourcepath") in wanted:
            found.add(f'{bug.get("type")} ({Path(line.get("sourcepath")).name}:{line.get("start", "?")})')
    return sorted(found)


def surefire_failures(work: Path, required: list[str]) -> list[tuple[str, str]]:
    """Failed tests; required test classes must each have a report, or the tests did not run."""
    reports = work / "target" / "surefire-reports"
    for test_class in required:
        if not (reports / f"TEST-{test_class}.xml").is_file():
            raise ToolError("ERROR", f"no Surefire report for {test_class}: the test did not run")
    failures = []
    for report in reports.glob("TEST-*.xml"):
        for case_el in ET.parse(report).getroot().iter("testcase"):
            if case_el.find("failure") is not None or case_el.find("error") is not None:
                failures.append((case_el.get("classname", ""), case_el.get("name", "")))
    return failures


def gitleaks_findings(gitleaks: str | None, work: Path, main_files: list[str]) -> list[str]:
    if not gitleaks:
        return [NOT_RUN]
    report = work / "gitleaks.json"
    scan_root = work / "src" / "main" / "java"
    try:
        subprocess.run(
            [gitleaks, "dir", "--no-banner", "--redact", "--exit-code", "0",
             "--report-format", "json", "--report-path", str(report), str(scan_root)],
            check=True, capture_output=True, timeout=GITLEAKS_TIMEOUT_S,
        )
    except subprocess.TimeoutExpired as exc:
        raise ToolError("TIMEOUT", f"Gitleaks exceeded {GITLEAKS_TIMEOUT_S} s") from exc
    except subprocess.CalledProcessError as exc:
        raise ToolError("ERROR", f"Gitleaks exited {exc.returncode}: {exc.stderr.decode(errors='replace')[-500:]}") from exc
    if not report.is_file():
        raise ToolError("ERROR", f"Gitleaks report {report} is missing")
    wanted = {str((scan_root / f).resolve()) for f in main_files}
    found = set()
    for leak in json.loads(report.read_text(encoding="utf-8") or "[]"):
        if str(Path(leak["File"]).resolve()) in wanted:
            found.add(f'{leak["RuleID"]} ({Path(leak["File"]).name}:{leak["StartLine"]})')
    return sorted(found)


def run_case(case: Case | None, variant: str, gitleaks: str | None, keep: bool, candidates: bool = False) -> Result:
    """variant is "defect" or "fix"; case None runs the clean repository.

    With candidates, candidate rules are reported separately: for a case only in the injected main
    sources, for the clean repository in every main source (the noise a rule adds to correct code).
    """
    started = time.monotonic()
    label = f"{case.name}-{variant}" if case else "baseline"
    work = Path(tempfile.mkdtemp(prefix=f"defect-{label}-"))
    root = work
    log = work / "maven.log"
    failed = False
    try:
        copy_repository(work)
        if candidates:
            enable_candidates(work)
        root, work = work, work / PROJECT
        log = work / "maven.log"
        main_files: list[str] = []
        tests = case.test_classes if case else []
        if case and variant in ("defect", "control"):
            main_files = overlay(case.path / "src", work)
        elif case:
            overlay(case.path / "src", work, only="test")
            main_files = overlay(case.path / "fix" / "src", work)
        exit_code, output = run_maven(work, ["test", "pmd:pmd", "spotbugs:spotbugs",
                                             "-Dmaven.test.failure.ignore=true"], log)
        findings: dict[str, list[str]] = {layer: [] for layer in LAYERS}
        errors = compile_findings(output, work)
        if errors:
            findings["compile"] = errors
            for layer in ("pmd", "spotbugs", "archunit", "repo-tests", "case-test"):
                findings[layer] = [NOT_REACHED]
            if not tests:
                findings["case-test"] = [NOT_APPLICABLE]
        elif not (work / "target" / "test-classes").is_dir():
            raise ToolError("ERROR", f"build failed (exit {exit_code}) without a recognized compile finding; see {log}")
        elif exit_code != 0:
            raise ToolError("ERROR", f"Maven exited {exit_code} after compiling: a gate plugin failed; see {log}")
        else:
            gate_rules = gate_pmd_rules()
            pmd_all = pmd_findings(work, main_files)
            findings["pmd"] = [f for f in pmd_all if f.split(" (", 1)[0] in gate_rules]
            findings["spotbugs"] = spotbugs_findings(work, main_files)
            failures = surefire_failures(work, [ARCH_FQN, *tests])
            findings["archunit"] = sorted({n for c, n in failures if c.rsplit(".", 1)[-1] == ARCH_TEST})
            findings["repo-tests"] = sorted({f'{c.rsplit(".", 1)[-1]}.{n}' for c, n in failures
                                             if c.rsplit(".", 1)[-1] != ARCH_TEST and c not in tests})
            findings["case-test"] = sorted({f'{c.rsplit(".", 1)[-1]}.{n}' for c, n in failures if c in tests})
            if not tests:
                findings["case-test"] = [NOT_APPLICABLE]
        findings["gitleaks"] = gitleaks_findings(gitleaks, work, main_files)
        candidate_findings: list[str] = []
        if candidates and findings["pmd"] != [NOT_REACHED]:
            scope = main_files if case else None
            candidate_findings = sorted(
                [f"pmd:{f}" for f in pmd_findings(work, scope) if f.split(" (", 1)[0] not in gate_pmd_rules()]
                + [f"errorprone:{f}" for f in compile_findings(output, work, COMPILE_WARNING, scope)])
        return Result(findings, time.monotonic() - started, mojo_durations(output), candidate_findings)
    except ToolError as exc:
        failed = True
        raise ToolError(exc.status, f"{label}: {exc} (kept {work})") from exc
    finally:
        if keep or failed:
            print(f"  kept {root}", file=sys.stderr)
        else:
            shutil.rmtree(root, ignore_errors=True)


def measure_cost(repeats: int, gitleaks: str | None) -> dict:
    """Sequential clean-repository runs: median seconds per gate, plus Error Prone overhead."""
    root = Path(tempfile.mkdtemp(prefix="defect-cost-"))
    work = root / PROJECT
    try:
        copy_repository(root)
        groups: dict[str, list[float]] = {g: [] for g in COST_GROUPS}
        totals, archunit, gitleaks_s = [], [], []
        for i in range(repeats):
            print(f"cost: clean verify {i + 1}/{repeats} ...", file=sys.stderr, flush=True)
            started = time.monotonic()
            code, output = run_maven(work, ["clean", "verify"], work / "cost.log")
            if code != 0:
                sys.exit(f"clean verify failed during cost measurement; see {work / 'cost.log'}")
            totals.append(time.monotonic() - started)
            mojos = mojo_durations(output)
            for group, names in COST_GROUPS.items():
                groups[group].append(sum(mojos.get(n, 0.0) for n in names))
            suite = ET.parse(work / "target" / "surefire-reports" / f"TEST-{ARCH_FQN}.xml").getroot()
            archunit.append(float(suite.get("time", "0")))
            if gitleaks:
                started = time.monotonic()
                subprocess.run([gitleaks, "dir", "--no-banner", "--exit-code", "0", str(work / "src")],
                               check=True, capture_output=True)
                gitleaks_s.append(time.monotonic() - started)
        with_ep = []
        without_ep = []
        pom = work / "pom.xml"
        original = pom.read_text(encoding="utf-8")
        stripped = re.sub(r"\s*<arg>-Xplugin:ErrorProne[^<]*</arg>", "", original)
        for i in range(repeats):
            for text, bucket in ((original, with_ep), (stripped, without_ep)):
                pom.write_text(text, encoding="utf-8")
                _, output = run_maven(work, ["clean", "compile"], work / "cost.log")
                bucket.append(mojo_durations(output).get("compiler:compile", 0.0))
        median = statistics.median
        cost = {g: round(median(v), 2) for g, v in groups.items()}
        cost["archunit"] = round(median(archunit), 2)
        cost["gitleaks"] = round(median(gitleaks_s), 2) if gitleaks_s else None
        cost["verify_total"] = round(median(totals), 1)
        cost["compile_without_error_prone"] = round(median(without_ep), 2)
        cost["compile_with_error_prone"] = round(median(with_ep), 2)
        cost["repeats"] = repeats
        return cost
    finally:
        shutil.rmtree(root, ignore_errors=True)


def rules(findings: list[str]) -> set[str]:
    """Finding ids without locations, for comparison with case.json "expect"."""
    return {f.split(" (", 1)[0] for f in findings if f not in MARKERS}


def detected(result: Result) -> set[str]:
    return {f"{layer}:{rule}" for layer in LAYERS for rule in rules(result.findings[layer])}


def is_on_target(case: Case, layer: str, rule: str) -> bool:
    """A failing test always targets the defect; a static finding must be listed in "on_target"."""
    return layer in TEST_LAYERS or f"{layer}:{rule}" in case.meta.get("on_target", [])


def caught_by(case: Case, result: Result) -> list[str]:
    """Layers whose findings identify the seeded defect (off-target noise does not count)."""
    return [layer for layer in LAYERS if any(is_on_target(case, layer, r) for r in rules(result.findings[layer]))]


def reported_by(result: Result) -> list[str]:
    """Layers that reported anything at all; on a fix variant every one of these is a false positive."""
    return [layer for layer in LAYERS if rules(result.findings[layer])]


def noise(case: Case, result: Result) -> list[tuple[str, str]]:
    return [(layer, f) for layer in LAYERS for f in result.findings[layer]
            if f not in MARKERS and not is_on_target(case, layer, f.split(" (", 1)[0])]


def verdict(case: Case, variant: str, layer: str, rule: str) -> str:
    """target (identifies the seeded defect), or a human label, or unverified."""
    if variant == "defect" and is_on_target(case, layer, rule):
        return "target"
    if layer in TEST_LAYERS and variant != "defect":
        return "false-positive"  # a failing test on correct code is wrong by definition
    return case.meta.get("labels", {}).get(f"{layer}:{rule}", {}).get("verdict", "unverified")


def outside_target(cases: list[Case], results: dict[str, dict[str, Result]]) -> list[tuple]:
    """(case, variant, layer, finding, verdict) for every finding that is not the seeded defect."""
    rows = []
    for c in cases:
        for variant, result in results[c.name].items():
            for layer in LAYERS:
                for f in result.findings[layer]:
                    if f in MARKERS:
                        continue
                    v = verdict(c, variant, layer, f.split(" (", 1)[0])
                    if v != "target":
                        rows.append((c, variant, layer, f, v))
    return rows


def check(case: Case, results: dict[str, Result]) -> list[str]:
    problems = []
    pairs = (("control", "expect"),) if case.kind == "control" else (("defect", "expect"), ("fix", "fix_expect"))
    for variant, key in pairs:
        if variant not in results:
            continue  # run by another --shard
        expected = set(case.meta.get(key, []))
        result = results[variant]
        if result.findings["gitleaks"] == [NOT_RUN]:
            expected = {e for e in expected if not e.startswith("gitleaks:")}
        actual = detected(result)
        problems += [f"{variant}: expected but not detected: {e}" for e in sorted(expected - actual)]
        problems += [f"{variant}: detected but not expected: {a}" for a in sorted(actual - expected)]
    return problems


def cell(findings: list[str], case: Case | None = None, layer: str = "") -> str:
    if not findings:
        return "–"

    if layer in TEST_LAYERS and len(findings) > 2 and not set(findings) & set(MARKERS):
        by_class: dict[str, int] = {}
        for f in findings:
            by_class[f.split(".", 1)[0]] = by_class.get(f.split(".", 1)[0], 0) + 1
        return "<br>".join(f"**`{k}`** ({v} failures)" for k, v in by_class.items())

    def one(f: str) -> str:
        if f in MARKERS:
            return f"_{f}_"
        v = verdict(case, "defect", layer, f.split(" (", 1)[0]) if case else "target"
        if v != "target":
            return f"`{f}` ({v.replace('-', ' ')})"
        return f"**`{f}`**"

    return "<br>".join(one(f) for f in findings)


def tool_versions() -> str:
    pom = (ROOT / PROJECT / "pom.xml").read_text(encoding="utf-8")

    def prop(name: str) -> str:
        match = re.search(rf"<{re.escape(name)}>([^<]+)</{re.escape(name)}>", pom)
        return match.group(1) if match else "?"

    boot = re.search(r"spring-boot-starter-parent</artifactId>\s*<version>([^<]+)<", pom)
    java = subprocess.run(["java", "-version"], capture_output=True, text=True).stderr.splitlines()[0]
    return (f"Spring Boot {boot.group(1) if boot else '?'}, Error Prone {prop('errorprone.version')}, "
            f"NullAway {prop('nullaway.version')}, PMD plugin {prop('maven-pmd-plugin.version')}, "
            f"SpotBugs plugin {prop('spotbugs-maven-plugin.version')}, FindSecBugs {prop('findsecbugs.version')}, "
            f"ArchUnit {prop('archunit.version')}; {java}")


def layer_stats(cases: list[Case], results: dict[str, dict[str, Result]],
                controls: list[Case] | None = None) -> dict[str, dict]:
    rows = outside_target(cases + (controls or []), results)
    stats = {}
    for layer in LAYERS:
        hits = [c.name for c in cases if layer in caught_by(c, results[c.name]["defect"])]
        only = [c.name for c in cases if caught_by(c, results[c.name]["defect"]) == [layer]]
        gates_only = [c.name for c in cases if layer in DETERMINISTIC
                      and [l for l in caught_by(c, results[c.name]["defect"]) if l in DETERMINISTIC] == [layer]]
        false_pos = [c.name for c in cases if layer in reported_by(results[c.name]["fix"])]
        off_target = [c.name for c in cases if any(l == layer for l, _ in noise(c, results[c.name]["defect"]))]
        ran = [c.name for c in cases if results[c.name]["defect"].status(layer) not in ("NOT_RUN", "NOT_APPLICABLE")]
        outcome = {v: [f"{c.name}/{var}" for c, var, l, _, vv in rows if l == layer and vv == v]
                   for v in ("valid-unrelated", "false-positive", "unverified")}
        stats[layer] = {"detected": hits, "only": only, "only_gate": gates_only, "false_positives": false_pos,
                        "off_target": off_target, "ran": ran, **outcome}
    return stats


def write_results(cases: list[Case], results: dict[str, dict[str, Result]], gitleaks_version: str,
                  cost: dict | None, controls: list[Case] | None = None) -> None:
    controls = controls or []
    n = len(cases)
    stats = layer_stats(cases, results, controls)
    rows = outside_target(cases + controls, results)
    count = lambda v: sum(1 for r in rows if r[4] == v)
    clean_controls = [c for c in controls if not detected(results[c.name]["control"])]
    det = {c.name: caught_by(c, results[c.name]["defect"]) for c in cases}
    static_hit = [c for c in cases if set(det[c.name]) & set(DETERMINISTIC)]
    test_only = [c for c in cases if det[c.name] == ["case-test"]]
    unmeasured = [c for c in cases if not det[c.name] and any(
        results[c.name]["defect"].findings[t.split(":", 1)[0]] == [NOT_RUN]
        for t in c.meta.get("on_target", []) if t.split(":", 1)[0] in LAYERS)]
    missed = [c for c in cases if not det[c.name] and c not in unmeasured]
    lines = [
        "# Seeded-defect detection results",
        "",
        "Generated by `python3 -I scripts/detect_defects.py"
        + (f" --project {PROJECT.as_posix()}" if PROJECT != Path(".") else "")
        + " --write`. Do not edit by hand.",
        "",
        f"Tools: {tool_versions()}; Gitleaks {gitleaks_version}.",
        "",
        "## Summary",
        "",
        f"- **Deterministic gates** (compile, PMD, SpotBugs, ArchUnit, existing tests, Gitleaks) catch "
        f"**{len(static_hit)} of {n}** seeded defects with no reviewer involved.",
        f"- **Reviewer-required tests** catch **{len(test_only)} more**: "
        + (", ".join(c.meta["title"] for c in test_only) or "none")
        + ". The gate only stops these if a reviewer insists on the test.",
        f"- **{len(missed)} of {n} pass every layer**: "
        + (", ".join(c.meta["title"] for c in missed) or "none")
        + ". They need specialist judgment backed by a measurement (JMH, concurrency stress test).",
        *([f"- **Not measured here** (the owning tool did not run): "
           + ", ".join(f'{c.meta["title"]} ({", ".join(t for t in c.meta["on_target"] if t.split(":", 1)[0] in LAYERS)})' for c in unmeasured) + "."]
          if unmeasured else []),
        f"- **False negatives:** {len(missed)} defects that no layer caught (listed above).",
        f"- **Findings outside the target** (defect, fix and control variants): **{count('valid-unrelated')} valid "
        f"but unrelated**, **{count('false-positive')} confirmed false positive(s)**, **{count('unverified')} unverified**. "
        "Each verdict is a human label with a reason in the case's `case.json`; an unlabelled finding stays unverified.",
        *([f"- **Clean controls:** {len(clean_controls)} of {len(controls)} correct samples produced no finding."]
          if controls else []),
        "",
        "## Value of each layer",
        "",
        "_Detected_: defect variants the layer reported. _Only this layer_: no other layer caught that defect, "
        "so removing the layer loses it. _Only gate_: no other deterministic gate caught it, so without this gate "
        "the defect depends on a reviewer asking for a test. The next three columns count findings that are not the "
        "seeded defect, on defect, fix and control variants: _Valid, unrelated_ (a real issue other than the target), "
        "_False positives_ (confirmed wrong) and _Unverified_ (not yet judged). "
        "_Cost_: median wall-clock seconds on the clean repository (see the cost table).",
        "",
        "| Layer | Detected | Only this layer | Only gate | Valid, unrelated | False positives | Unverified | Cost (s) |",
        "|---|---|---|---|---|---|---|---|",
    ]
    layer_cost = {"compile": "compile", "pmd": "pmd", "spotbugs": "spotbugs", "archunit": "archunit",
                  "repo-tests": "tests", "gitleaks": "gitleaks"}
    for layer in LAYERS:
        s = stats[layer]
        if not s["ran"]:
            lines.append(f"| {LAYER_TITLES[layer]} | _not run_ | | | | | | |")
            continue
        c = cost.get(layer_cost.get(layer, ""), None) if cost else None
        if cost and layer == "compile":
            c = f'{cost["compile_with_error_prone"]} ({cost["compile_with_error_prone"] - cost["compile_without_error_prone"]:+.2f} for Error Prone)'
        if cost and layer == "repo-tests":
            c = f'{cost["tests"]} (all tests, incl. ArchUnit)'
        lines.append(
            f'| {LAYER_TITLES[layer]} | {len(s["detected"])} / {len(s["ran"])} | {len(s["only"])} | '
            f'{len(s["only_gate"]) if layer in DETERMINISTIC else "–"} | '
            f'{len(s["valid-unrelated"])} | {len(s["false-positive"])} | {len(s["unverified"])} | {c if c is not None else "–"} |')
    lines += [
        "",
        "## Detection matrix (defect variant)",
        "",
        "Each cell lists what the layer reported for the injected code only. **Bold**: identifies the seeded defect. "
        "Other findings carry their verdict: (valid unrelated), (false positive) or (unverified). `–` means the layer ran and reported nothing. _not reached_ means compilation failed first. _not applicable_ means the case has no reviewer-required test. _not run_ means the tool was deliberately skipped.",
        "",
        "| Case | Taxonomy | Intended owner | " + " | ".join(LAYER_TITLES[l] for l in LAYERS) + " | Left to |",
        "|---|---|---|" + "---|" * len(LAYERS) + "---|",
    ]
    for case in cases:
        r = results[case.name]["defect"]
        lines.append(
            f'| [{case.meta["title"]}]({case.name}/) | `{case.meta["taxonomy"]}` | {case.meta["intended_owner"]} | '
            + " | ".join(cell(r.findings[l], case, l) for l in LAYERS)
            + f' | {case.meta["reviewer"]}; {case.meta["evidence"]} |')
    lines += [
        "",
        "## Findings outside the target",
        "",
        "Every finding that is not the seeded defect, on defect, fix and control variants, with its verdict. "
        "A confirmed false positive blocks a correct change or needs a documented exclusion; a valid unrelated "
        "finding is a real issue the corrected sample still has; unverified findings still need a human verdict.",
        "",
        "| Case | Variant | Layer | Finding | Verdict | Reason |",
        "|---|---|---|---|---|---|",
    ]
    def link(c: Case) -> str:
        return f'[{c.meta["title"]}]({"../controls/" if c.kind == "control" else ""}{c.name}/)'
    lines += [f'| {link(c)} | {var} | {LAYER_TITLES[l]} | `{f}` | {v} | '
              f'{c.meta.get("labels", {}).get(l + ":" + f.split(" (", 1)[0], {}).get("reason", "")} |'
              for c, var, l, f, v in rows] or ["| none | | | | | |"]
    if cost:
        lines += [
            "",
            f'## Cost per gate (clean repository, median of {cost["repeats"]} sequential runs)',
            "",
            f'`./mvnw -B clean verify` total: **{cost["verify_total"]} s**. Error Prone + NullAway add '
            f'**{cost["compile_with_error_prone"] - cost["compile_without_error_prone"]:+.2f} s** to `compiler:compile` '
            f'({cost["compile_without_error_prone"]} s without, {cost["compile_with_error_prone"]} s with).',
            "",
            "| Gate | Seconds |",
            "|---|---|",
        ]
        for g in COST_GROUPS:
            lines.append(f"| {g} | {cost[g]} |")
        lines.append(f'| archunit (ArchitectureTest suite, inside tests) | {cost["archunit"]} |')
        lines.append(f'| gitleaks | {cost["gitleaks"] if cost["gitleaks"] is not None else "_not run_"} |')
        lines += ["", "CodeQL and Trivy run only in CI and are not measured here."]
    lines.append("")
    (CASES_DIR / "RESULTS.md").write_text("\n".join(lines), encoding="utf-8")
    payload = {
        "cases": {
            c.name: {
                "title": c.meta["title"],
                "category": c.meta["category"],
                "taxonomy": c.meta["taxonomy"],
                "intended_owner": c.meta["intended_owner"],
                "defect": results[c.name]["defect"].findings,
                "fix": results[c.name]["fix"].findings,
                "status": {v: {l: results[c.name][v].status(l) for l in LAYERS} for v in ("defect", "fix")},
            }
            for c in cases
        },
        "controls": {c.name: {"title": c.meta["title"], "findings": results[c.name]["control"].findings} for c in controls},
        "outside_target": [{"case": c.name, "variant": var, "layer": l, "finding": f, "verdict": v} for c, var, l, f, v in rows],
        "layers": {l: {k: len(v) for k, v in s.items()} for l, s in stats.items()},
        "cost_seconds": cost,
    }
    (CASES_DIR / "results.json").write_text(json.dumps(payload, indent=2) + "\n", encoding="utf-8")


def candidate_key(finding: str) -> str:
    return finding.split(" (", 1)[0]


def write_candidates(cases: list[Case], results: dict[str, dict[str, Result]], baseline: Result | None) -> None:
    """Per candidate rule: on-target catches, off-target hits, false positives, noise on the clean app."""
    caught_by_gate = {c.name for c in cases if set(caught_by(c, results[c.name]["defect"])) & set(DETERMINISTIC)}
    stats: dict[str, dict[str, list[str]]] = {}

    def entry(key: str) -> dict[str, list[str]]:
        return stats.setdefault(key, {"on_target": [], "off_target": [], "false_positives": [], "baseline": []})

    for c in cases:
        for key in sorted({candidate_key(f) for f in results[c.name]["defect"].candidates}):
            bucket = "on_target" if f"candidate:{key}" in c.meta.get("on_target", []) else "off_target"
            entry(key)[bucket].append(c.name)
        for key in sorted({candidate_key(f) for f in results[c.name]["fix"].candidates}):
            entry(key)["false_positives"].append(c.name)
    for f in (baseline.candidates if baseline else []):
        entry(candidate_key(f))["baseline"].append(f.split(" (", 1)[1].rstrip(")"))

    def verdict(s: dict[str, list[str]]) -> str:
        noisy = s["false_positives"] or s["baseline"]
        new_catches = [n for n in s["on_target"] if n not in caught_by_gate]
        if new_catches and not noisy:
            return "**promote**"
        if s["on_target"] and not noisy:
            return "redundant: a gate already catches it"
        if s["on_target"]:
            return "catches, but fires on correct code"
        return "noise" if noisy or s["off_target"] else "no signal"

    def titles(names: list[str]) -> str:
        by_name = {c.name: c.meta["title"] for c in cases}
        return "<br>".join(f"[{by_name[n]}](../defects/{n}/)" for n in names) or "–"

    order = sorted(stats, key=lambda k: (-len(stats[k]["on_target"]), len(stats[k]["false_positives"]) + len(stats[k]["baseline"]), k))
    promote = [k for k in order if verdict(stats[k]) == "**promote**"]
    lines = [
        "# Candidate rule evaluation",
        "",
        "Generated by `python3 -I scripts/detect_defects.py --candidates --write`. Do not edit by hand.",
        "",
        f"Tools: {tool_versions()}. Candidates: the PMD rules in [`pmd-candidates.xml`](pmd-candidates.xml) "
        "(PMD's quickstart set plus complexity, logging, resource and concurrency rules) and Error Prone's "
        "WARNING-level checks. None of them is in the gate; they run only in the harness's throwaway copies.",
        "",
        "A rule is worth promoting into the gate only if it catches a seeded defect (_on target_) and stays "
        "silent on the corrected code (_false positives_) and on the clean sample application (_noise_). "
        "Each false positive or noise hit is a correct change the rule would block. _New catch_: on-target "
        "defects that no current gate catches. A clean rule without a new catch is _redundant_: adding it would "
        "give a concern a second gating owner (layer model, rule 4).",
        "",
        f"**{len(promote)} of {len(stats)} rules that fired qualify:** " + (", ".join(f"`{k}`" for k in promote) or "none") + ".",
        "",
        "| Rule | On target | New catch | Off target | False positives (fix) | Noise (clean app) | Verdict |",
        "|---|---|---|---|---|---|---|",
    ]
    for k in order:
        s = stats[k]
        new = [n for n in s["on_target"] if n not in caught_by_gate]
        lines.append(f'| `{k}` | {titles(s["on_target"])} | {len(new)} | {len(s["off_target"])} | '
                     f'{len(s["false_positives"])} | {len(s["baseline"])} | {verdict(s)} |')
    raised = re.findall(r"-Xep:(\w+):ERROR", (ROOT / "pom.xml").read_text(encoding="utf-8"))
    gate = [("pmd", r) for r in sorted(gate_pmd_rules())] + [("compile", r) for r in raised if r != "NullAway"]
    lines += [
        "",
        "## Rules already in the gate",
        "",
        "Promoted rules are measured as gate findings, so their evidence stays visible here: the PMD rules in "
        "`config/pmd/ruleset.xml` and the Error Prone checks raised to ERROR in `pom.xml`.",
        "",
        "| Rule | On target | False positives (fix) |",
        "|---|---|---|",
    ]
    for layer, rule in gate:
        hits = [c.name for c in cases if rule in rules(results[c.name]["defect"].findings[layer])
                and is_on_target(c, layer, rule)]
        fps = [c.name for c in cases if rule in rules(results[c.name]["fix"].findings[layer])]
        source = "pmd" if layer == "pmd" else "errorprone"
        lines.append(f"| `{source}:{rule}` | {titles(hits)} | {len(fps)} |")
    lines += ["", "## Hits per case", "", "| Case | Defect variant | Fix variant |", "|---|---|---|"]
    for c in cases:
        d, f = results[c.name]["defect"].candidates, results[c.name]["fix"].candidates
        if d or f:
            lines.append(f'| [{c.meta["title"]}](../defects/{c.name}/) | {"<br>".join(f"`{x}`" for x in d) or "–"} | '
                         f'{"<br>".join(f"`{x}`" for x in f) or "–"} |')
    lines += ["", "## Noise on the clean sample application", "", "| Rule | Location |", "|---|---|"]
    lines += [f"| `{candidate_key(f)}` | {f.split(' (', 1)[1].rstrip(')')} |" for f in (baseline.candidates if baseline else [])] or ["| none | |"]
    lines.append("")
    CANDIDATES_DIR.mkdir(parents=True, exist_ok=True)
    (CANDIDATES_DIR / "CANDIDATES.md").write_text("\n".join(lines), encoding="utf-8")
    (CANDIDATES_DIR / "results.json").write_text(json.dumps(
        {"rules": stats, "baseline": baseline.candidates if baseline else [],
         "cases": {c.name: {v: results[c.name][v].candidates for v in ("defect", "fix")} for c in cases}},
        indent=2) + "\n", encoding="utf-8")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--project", default=".", help="Maven project to test, relative to java-spring-boot/")
    parser.add_argument("--case", action="append", help="run only this case (repeatable)")
    parser.add_argument("--check", action="store_true", help="exit 1 if detections differ from case.json")
    parser.add_argument("--write", action="store_true", help="update RESULTS.md and results.json")
    parser.add_argument("--jobs", type=int, default=1, help="cases to run in parallel (default 1)")
    parser.add_argument("--cost", type=int, default=0, metavar="N",
                        help="measure gate cost with N sequential clean runs (default: skip)")
    parser.add_argument("--gitleaks", default=os.environ.get("GITLEAKS") or shutil.which("gitleaks"),
                        help="path to the gitleaks binary (default: $GITLEAKS or PATH)")
    parser.add_argument("--candidates", action="store_true",
                        help="also evaluate candidate rules (examples/rule-candidates/); never changes the gate layers")
    parser.add_argument("--skip-gitleaks", action="store_true",
                        help="deliberately skip the gitleaks layer (reported as NOT_RUN)")
    parser.add_argument("--skip-baseline", action="store_true", help="skip the clean-repository run")
    parser.add_argument("--keep", action="store_true", help="keep temporary directories for debugging")
    parser.add_argument("--shard", metavar="K/N",
                        help="run only every Nth case (and control), starting at the Kth (1-based), to split a run "
                             "across parallel CI jobs; only shard 1 runs the clean baseline")
    args = parser.parse_args()

    global PROJECT, CASES_DIR, CONTROLS_DIR, ARCH_FQN
    PROJECT = Path(args.project)
    project_dir = ROOT / PROJECT
    if not (project_dir / "pom.xml").is_file():
        parser.error(f"--project {args.project}: no pom.xml in {project_dir}")
    CASES_DIR = project_dir / "examples" / "defects"
    CONTROLS_DIR = project_dir / "examples" / "controls"
    arch = sorted((project_dir / "src" / "test" / "java").rglob(f"{ARCH_TEST}.java"))
    if len(arch) != 1:
        parser.error(f"--project {args.project}: expected exactly one {ARCH_TEST}.java, found {len(arch)}")
    ARCH_FQN = ".".join(arch[0].relative_to(project_dir / "src" / "test" / "java").with_suffix("").parts)
    if args.candidates and PROJECT != Path("."):
        parser.error("--candidates evaluates rules on the starter only; do not combine it with --project")
    if args.candidates and args.skip_baseline:
        parser.error("--candidates needs the baseline run to measure noise on the clean application")
    if args.write and args.case:
        parser.error("--write needs a full run; do not combine it with --case")
    shard = None
    if args.shard:
        try:
            k, n = (int(x) for x in args.shard.split("/"))
        except ValueError:
            parser.error("--shard takes K/N, for example 1/2")
        if not 1 <= k <= n:
            parser.error("--shard K/N needs 1 <= K <= N")
        if args.write or args.candidates:
            parser.error("--write and --candidates need a full run; do not combine them with --shard")
        shard = (k, n)
        if k != 1:
            args.skip_baseline = True
    cases = load_cases(args.case)
    controls = [] if args.candidates else load_controls(args.case)
    if args.case:
        unknown = set(args.case) - {c.name for c in cases + controls}
        if unknown:
            parser.error(f"unknown case(s): {', '.join(sorted(unknown))}")
    gitleaks_version = NOT_RUN
    if args.skip_gitleaks:
        args.gitleaks = None
        print("--skip-gitleaks: the gitleaks layer is reported as NOT_RUN", file=sys.stderr)
    elif args.gitleaks:
        gitleaks_version = subprocess.run([args.gitleaks, "version"], capture_output=True, text=True).stdout.strip()
    elif args.check or args.write:
        parser.error("gitleaks not found: install it, pass --gitleaks PATH, or pass --skip-gitleaks to skip it deliberately")
    else:
        print("gitleaks not found: the gitleaks layer is reported as NOT_RUN", file=sys.stderr)

    baseline = None
    if not args.skip_baseline:
        print("baseline (clean repository) ...", file=sys.stderr, flush=True)
        try:
            baseline = run_case(None, "defect", args.gitleaks, args.keep, args.candidates)
        except ToolError as exc:
            print(f"{exc.status}: {exc}", file=sys.stderr)
            return 3
        noise = {f"{l}: {f}" for l in LAYERS for f in baseline.findings[l] if f not in MARKERS}
        if noise:
            print("Baseline is not clean; fix these before attributing findings to cases:", file=sys.stderr)
            print("\n".join(f"  {n}" for n in sorted(noise)), file=sys.stderr)
            return 2

    if shard:
        # Whole cases per shard (defect and fix together), alternating, so the shards stay even.
        k, n = shard
        cases, controls = cases[k - 1::n], controls[k - 1::n]
        print(f"shard {k}/{n}: {len(cases)} case(s), {len(controls)} control(s)", file=sys.stderr, flush=True)
    jobs = [(c, v) for c in cases for v in ("defect", "fix")] + [(c, "control") for c in controls]
    with ThreadPoolExecutor(max_workers=max(1, args.jobs)) as pool:
        futures = [(c, v, pool.submit(run_case, c, v, args.gitleaks, args.keep, args.candidates)) for c, v in jobs]
        results: dict[str, dict[str, Result]] = {c.name: {} for c in cases + controls}
        tool_errors = []
        for case, variant, future in futures:
            try:
                results[case.name][variant] = result = future.result()
            except ToolError as exc:
                tool_errors.append(f"{exc.status}: {exc}")
                print(tool_errors[-1], file=sys.stderr, flush=True)
                continue
            summary = "; ".join(f"{l}={','.join(sorted(rules(result.findings[l]))) or '-'}" for l in LAYERS
                                if rules(result.findings[l])) or "nothing reported"
            if args.candidates and result.candidates:
                summary += f"  [candidates: {', '.join(sorted({candidate_key(f) for f in result.candidates}))}]"
            print(f"{case.name} [{variant}] {result.seconds:.0f}s  {summary}", file=sys.stderr, flush=True)

    if tool_errors:
        print(f"{len(tool_errors)} run(s) failed to execute a gate; results are incomplete and not written.",
              file=sys.stderr)
        return 3

    failed = False
    if args.check:
        for case in cases + controls:
            for problem in check(case, results[case.name]):
                print(f"CHECK FAILED {case.name}: {problem}", file=sys.stderr)
                failed = True

    cost = measure_cost(args.cost, args.gitleaks) if args.cost else None
    if args.write:
        if cost is None and (CASES_DIR / "results.json").is_file():
            cost = json.loads((CASES_DIR / "results.json").read_text(encoding="utf-8")).get("cost_seconds")
        write_results(cases, results, gitleaks_version, cost, controls)
        print(f"wrote {CASES_DIR / 'RESULTS.md'} and results.json", file=sys.stderr)
        if args.candidates:
            write_candidates(cases, results, baseline)
            print(f"wrote {CANDIDATES_DIR / 'CANDIDATES.md'}", file=sys.stderr)
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())

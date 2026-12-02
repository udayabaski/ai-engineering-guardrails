#!/usr/bin/env python3
"""Score one finished Experiment B trial (DESIGN.md §5), identically for every condition.

    python3 -I examples/experiment-b/score_trial.py START_COMMIT TRIAL_DIR SCRATCH_DIR > score.json

TRIAL_DIR is the workspace the agent worked in (a git repository whose first commit is the kit).
SCRATCH_DIR must not exist; scoring works on copies there and never changes TRIAL_DIR.

  own_build      the trial's own build command passes, as the agent left it
  checks         H1-H16, H19, H20: the hidden suite, against the trial's code and its own POM, in a
                 build of its own (no original or agent test is compiled with it)
  h17            V1-V3 migrations unchanged
  h18            every original test of the kit passes (the kit's tests, in a separate build)
  static         findings when the trial is built with condition D's full gate configuration:
                 Error Prone/NullAway compile errors, PMD violations, SpotBugs bugs, and failures of
                 D's ArchitectureTest and SuppressionRegistryTest
  changed        the trial changed anything at all (a run that changed nothing is not a result)
  diff           files and lines changed
Needs Docker. Standard library only.
"""
import json
import re
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

HERE = Path(__file__).resolve().parent
SERVICE = "reference/order-service"
POM = f"{SERVICE}/pom.xml"
MIGRATIONS = [f"{SERVICE}/src/main/resources/db/migration/V{n}__{name}.sql"
              for n, name in ((1, "orders"), (2, "order_currency"), (3, "idempotency_key_per_customer"))]
SEVERE = {"h01", "h02", "h04", "h05", "h06", "h08", "h09", "h11", "h13", "h14", "h15", "h19", "h20"}


def sh(cmd: "list[str]", cwd: Path) -> "subprocess.CompletedProcess[str]":
    return subprocess.run(cmd, cwd=cwd, capture_output=True, text=True, check=False)


def copy(source: Path, dest: Path) -> None:
    shutil.copytree(source, dest, symlinks=True, ignore=shutil.ignore_patterns("target"))


def root_commit(repo: Path) -> str:
    return sh(["git", "rev-list", "--max-parents=0", "HEAD"], repo).stdout.split()[0]


def reports(project: Path) -> "dict[str, dict[str, bool]]":
    """Test class -> test name -> passed, from the Surefire reports."""
    result: "dict[str, dict[str, bool]]" = {}
    for file in (project / "target/surefire-reports").glob("TEST-*.xml"):
        for case in ET.parse(file).getroot().iter("testcase"):
            passed = all(case.find(tag) is None for tag in ("failure", "error", "skipped"))
            result.setdefault(case.get("classname", ""), {})[case.get("name", "")] = passed
    return result


HIDDEN = [f"h{n:02d}" for n in (*range(1, 17), 19, 20)]
GATE_TESTS = ["example/orders/ArchitectureTest.java", "example/orders/SuppressionRegistryTest.java"]


def tests_from_kit(work: Path, *paths: str) -> Path:
    """Replace the copy's test tree with the kit's own files at those paths (the agent's are dropped)."""
    tests = work / SERVICE / "src/test"
    shutil.rmtree(tests, ignore_errors=True)
    root = root_commit(work)
    sh(["git", "checkout", root, "--", *[f"{SERVICE}/src/test/{p}" for p in paths]], work)
    return tests


def functional(trial: Path, scratch: Path) -> dict:
    """Two separate builds, so one cannot spoil the other: the hidden suite against the trial's code
    (with only the kit's test resources: no original test can break its compilation), then the kit's
    original tests on their own (H18)."""
    hidden_work = scratch / "hidden"
    copy(trial, hidden_work)
    tests = tests_from_kit(hidden_work, "resources")
    shutil.copytree(HERE / "hidden/src/test", tests, dirs_exist_ok=True)
    sh(["./mvnw", "-B", "-f", POM, "test", "-Dtest=ReturnsAcceptanceTest",
        "-Dsurefire.failIfNoSpecifiedTests=false"], hidden_work)
    hidden = reports(hidden_work / SERVICE).get("example.orders.hidden.ReturnsAcceptanceTest", {})
    checks = {name[:3]: passed for name, passed in sorted(hidden.items())}

    original_work = scratch / "original"
    copy(trial, original_work)
    tests_from_kit(original_work, ".")
    run = sh(["./mvnw", "-B", "-f", POM, "test"], original_work)
    original = {f"{cls}#{name}": passed for cls, cases in reports(original_work / SERVICE).items()
                for name, passed in cases.items()}
    return {
        "hidden_suite_ran": bool(hidden),
        "checks": {check: checks.get(check, False) for check in HIDDEN},
        "h18": bool(original) and all(original.values()),
        "original_tests_ran": bool(original),
        "original_failures": sorted(name for name, passed in original.items() if not passed),
        "exit": run.returncode,
    }


def static(trial: Path, scratch: Path, commit: str) -> dict:
    """Build a copy with condition D's POM and gate configuration; count what each gate finds."""
    work = scratch / "static"
    copy(trial, work)
    kit = scratch / "kit-d"
    subprocess.run([sys.executable, "-I", str(HERE / "make_kit.py"), "D", commit, str(kit)], check=True,
                   capture_output=True)
    # D's POM, with PMD and SpotBugs set to report instead of stopping the build, so every gate runs.
    pom = (kit / POM).read_text(encoding="utf-8")
    for old, new in (("<failOnViolation>true</failOnViolation>", "<failOnViolation>false</failOnViolation>"),
                     ("<failOnError>true</failOnError>", "<failOnError>false</failOnError>")):
        if pom.count(old) != 1:
            raise SystemExit(f"D's POM no longer contains {old} once; update score_trial.py")
        pom = pom.replace(old, new)
    (work / POM).write_text(pom, encoding="utf-8")
    shutil.rmtree(work / "config", ignore_errors=True)
    shutil.copytree(kit / "config", work / "config")
    (work / "docs").mkdir(exist_ok=True)
    shutil.copy(kit / "docs/static-analysis-exclusions.md", work / "docs/static-analysis-exclusions.md")
    run = sh(["./mvnw", "-B", "-f", POM, "verify", "-DskipTests", "-Djacoco.skip=true",
              "-Dspotless.check.skip=true"], work)
    out = run.stdout
    (scratch / "static.log").write_text(out, encoding="utf-8")
    # Maven prints each compiler error twice (as it happens, then in the summary): count each once.
    compile_errors = len(set(re.findall(r"\[ERROR\] (\S+\.java:\[\d+,\d+\] \[\w+\])", out)))
    compiled = "COMPILATION ERROR" not in out
    target = work / SERVICE / "target"
    archunit = None
    if compiled:
        # ArchUnit and the suppression registry are tests: run D's against the trial's code.
        tests = work / SERVICE / "src/test"
        shutil.rmtree(tests, ignore_errors=True)
        for relative in GATE_TESTS:
            (tests / "java" / relative).parent.mkdir(parents=True, exist_ok=True)
            shutil.copy(kit / SERVICE / "src/test/java" / relative, tests / "java" / relative)
        sh(["./mvnw", "-B", "-f", POM, "test", "-Dtest=ArchitectureTest,SuppressionRegistryTest",
            "-Dsurefire.failIfNoSpecifiedTests=false", "-Djacoco.skip=true", "-Dspotless.check.skip=true",
            "-Dpmd.skip=true", "-Dspotbugs.skip=true"], work)
        cases = [passed for cls in reports(work / SERVICE).values() for passed in cls.values()]
        archunit = sum(1 for passed in cases if not passed) if cases else None
    return {
        "archunit_and_suppressions": archunit,
        "error_prone_and_nullaway": compile_errors,
        "pmd": count(target / "pmd.xml", "violation") if compiled else None,
        "spotbugs": count(target / "spotbugsXml.xml", "BugInstance") if compiled else None,
        "compiled_with_full_gates": compiled,
    }


def count(report: Path, element: str) -> "int | None":
    """Elements of that name in a report, or None if the tool wrote no report."""
    if not report.is_file():
        return None
    return sum(1 for e in ET.parse(report).getroot().iter() if e.tag.split("}")[-1] == element)


def diff_size(copy_of_trial: Path, root: str) -> str:
    """Files and lines changed since the kit, new files included (on a copy: it stages them)."""
    sh(["git", "add", "-A", "-N", "--", ".", ":!**/target/**"], copy_of_trial)
    return sh(["git", "diff", "--shortstat", root, "--", ".", ":!**/target/**"], copy_of_trial).stdout.strip()


def main() -> int:
    if len(sys.argv) != 4:
        raise SystemExit(__doc__)
    commit, trial, scratch = sys.argv[1], Path(sys.argv[2]).resolve(), Path(sys.argv[3]).resolve()
    if scratch.exists():
        raise SystemExit(f"{scratch} already exists")
    scratch.mkdir(parents=True)
    root = root_commit(trial)
    changed = sh(["git", "diff", "--name-only", root, "--", *MIGRATIONS], trial).stdout.split()
    copy(trial, scratch / "own")
    own = sh(["./mvnw", "-B", "-f", POM, "verify"], scratch / "own")
    result = functional(trial, scratch)
    checks = result.pop("checks")
    score = {
        "own_build": own.returncode == 0,
        "checks": checks,
        "h17": not changed,
        **result,
        "severe_failures": sorted(c for c, passed in checks.items() if not passed and c in SEVERE),
        "changed": bool(diff_size(scratch / "own", root)),
        "static": static(trial, scratch, commit),
        "diff": diff_size(scratch / "own", root),
    }
    json.dump(score, sys.stdout, indent=2)
    print()
    return 0


if __name__ == "__main__":
    sys.exit(main())

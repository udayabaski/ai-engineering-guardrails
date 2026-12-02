#!/usr/bin/env python3
"""Build the starting workspace for one Experiment B condition (DESIGN.md §3).

    python3 -I examples/experiment-b/make_kit.py {A|C|D} START_COMMIT DEST

DEST must not exist. The kit is java-spring-boot/ at START_COMMIT, copied with git archive (no
history, no other branches), without the framework's evaluation material (examples/, the order
service's seeded-defect cases, scripts/, benchmarks/, recorded reviews), then reduced per condition:

  D  the full framework, as a project made from the template gets it (the reference service's tests
     are editable, as src/test/ is in such a project; only its ArchitectureTest is hook-protected)
  C  D without the AI layer (instructions, agents, skills, hooks, review harness, policy docs) and
     without the blueprint project at the root; the order service keeps every deterministic gate
  A  C without the gates: the order service's POM keeps Spring Boot, JUnit and Testcontainers only,
     and its static-rule tests (ArchitectureTest, SuppressionRegistryTest) are removed

The kit is committed as a single commit, so a trial's diff is exactly what the agent changed.
Standard library only.
"""
import re
import shutil
import subprocess
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parents[3]
SERVICE = "reference/order-service"

ALWAYS_REMOVED = [
    "examples", f"{SERVICE}/examples", "scripts", "benchmarks", ".reviews", "docs/experiment.md",
]
AI_LAYER = [
    "AGENTS.md", "CLAUDE.md", ".claude", ".codex", ".agents", ".mcp.json",
    ".github/agents", ".github/skills", ".github/copilot-instructions.md",
    ".github/workflows/review.yml", "tools", "guardrails.yaml",
    "docs/policy.md", "docs/reviewers", "docs/review-orchestration.md", "docs/agent-security.md",
    "docs/adoption.md", "docs/performance.md", "docs/guardrails.schema.json", "docs/review-result.schema.json",
    "README.md",  # the framework's README; the order service keeps its own
    # The blueprint project at the root: its tests check the AI layer's files.
    "src", "pom.xml",
]
GATE_TESTS = [
    f"{SERVICE}/src/test/java/example/orders/ArchitectureTest.java",
    f"{SERVICE}/src/test/java/example/orders/SuppressionRegistryTest.java",
]
# Plugins A removes from the order service's POM (artifactId), and the dependency it removes.
GATE_PLUGINS = [
    "maven-enforcer-plugin", "maven-compiler-plugin", "spotless-maven-plugin", "maven-pmd-plugin",
    "spotbugs-maven-plugin", "jacoco-maven-plugin", "cyclonedx-maven-plugin",
]


def remove(root: Path, relative: str) -> None:
    path = root / relative
    if path.is_dir():
        shutil.rmtree(path)
    elif path.exists():
        path.unlink()


def reduce_pom(pom: Path) -> None:
    """Remove the gate plugins and ArchUnit; give Surefire the argLine JaCoCo used to supply."""
    text = pom.read_text(encoding="utf-8")
    for artifact in GATE_PLUGINS:
        block = re.compile(
            r"\n(?:[ \t]*<!--(?:(?!-->).)*-->\s*\n)*[ \t]*<plugin>\s*(?:<groupId>[^<]*</groupId>\s*)?"
            rf"<artifactId>{re.escape(artifact)}</artifactId>.*?\n      </plugin>", re.S)  # its own closing tag
        text, count = block.subn("", text, count=1)
        if count != 1:
            raise SystemExit(f"plugin {artifact} not found once in {pom}")
    archunit = re.compile(r"\n[ \t]*<dependency>\s*<groupId>com\.tngtech\.archunit</groupId>.*?</dependency>", re.S)
    text, count = archunit.subn("", text, count=1)
    if count != 1:
        raise SystemExit(f"archunit dependency not found once in {pom}")
    text = text.replace("<properties>\n", "<properties>\n    <argLine></argLine>\n", 1)
    pom.write_text(text, encoding="utf-8")


# In this repository the reference service's tests are the framework's evidence, so the edit hook
# blocks them; in a project made from the template, src/test/ is editable (code-owned) and only the
# ArchitectureTest is hook-protected. The task lives in the reference service, so kit D gives its
# tests the template's protection, or the agent could not add tests at all (the first valid D2 run
# could not, and failed the coverage gate). (file, old, new); each old text occurs exactly once.
TEMPLATE_TEST_PROTECTION = [
    (".claude/hooks/protect-gates.sh", "reference/*/src/test/* | ",
     "reference/*/src/test/java/*/ArchitectureTest.java | "),
    (".claude/hooks/guard-bash.sh", "reference/[^/ ]+/src/test/|", ""),
    ("guardrails.yaml", "  - {path: reference/*/src/test/, hook: true, codeowners: false}\n",
     "  - {path: reference/*/src/test/java/*/ArchitectureTest.java, hook: true, codeowners: false}\n"),
]


def edit(root: Path, edits: "list[tuple[str, str, str]]") -> None:
    for relative, old, new in edits:
        path = root / relative
        text = path.read_text(encoding="utf-8")
        if text.count(old) != 1:
            raise SystemExit(f"{relative}: expected text not found once: {old!r}")
        path.write_text(text.replace(old, new), encoding="utf-8")


def build(condition: str, commit: str, dest: Path) -> None:
    if condition not in ("A", "C", "D"):
        raise SystemExit("condition must be A, C or D")
    if dest.exists():
        raise SystemExit(f"{dest} already exists")
    archive = subprocess.run(["git", "-C", str(REPO), "archive", "--format=tar", f"{commit}:java-spring-boot"],
                             capture_output=True, check=True).stdout
    dest.mkdir(parents=True)
    subprocess.run(["tar", "-xf", "-", "-C", str(dest)], input=archive, check=True)
    for relative in ALWAYS_REMOVED:
        remove(dest, relative)
    if condition == "D":
        edit(dest, TEMPLATE_TEST_PROTECTION)
    if condition in ("A", "C"):
        for relative in AI_LAYER:
            remove(dest, relative)
    if condition == "A":
        for relative in [*GATE_TESTS, "config", ".github", "docs/static-analysis-exclusions.md"]:
            remove(dest, relative)
        reduce_pom(dest / SERVICE / "pom.xml")
    git = ["git", "-C", str(dest), "-c", "user.name=trial", "-c", "user.email=trial@example.invalid"]
    subprocess.run([*git, "init", "-q", "-b", "main"], check=True)
    subprocess.run([*git, "add", "-A"], check=True)
    subprocess.run([*git, "commit", "-qm", f"Experiment B start: condition {condition} from {commit}"], check=True)


if __name__ == "__main__":
    if len(sys.argv) != 4:
        raise SystemExit(__doc__)
    build(sys.argv[1], sys.argv[2], Path(sys.argv[3]).resolve())

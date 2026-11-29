"""Tests for validate-configurations.py: each check must fail on the fault it exists to catch.

Run: python3 -I -m unittest discover -s scripts -p 'test_*.py'
"""
import importlib.util
import shutil
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent / "validate-configurations.py"
spec = importlib.util.spec_from_file_location("validate_configurations", SCRIPT)
vc = importlib.util.module_from_spec(spec)
spec.loader.exec_module(vc)
ROOT = SCRIPT.parents[1]


def gate_body(workflow: str) -> "tuple[set[str], str]":
    _, needs, body = vc.gate_needs(ROOT / workflow)
    return needs, body


class GateFailsClosed(unittest.TestCase):
    @unittest.skipUnless(shutil.which("jq"), "jq not installed")
    def test_shipped_gates_pass_every_fixture(self):
        for workflow in (".github/workflows/ci.yml", "java-spring-boot/.github/workflows/ci.yml"):
            with self.subTest(workflow=workflow):
                needs, body = gate_body(workflow)
                self.assertEqual([], vc.gate_problems(body, needs))

    @unittest.skipUnless(shutil.which("jq"), "jq not installed")
    def test_filter_that_accepts_any_skipped_job_is_rejected(self):
        needs, body = gate_body(".github/workflows/ci.yml")
        weakened = body.replace('.key == "review" and $event != "pull_request" and ', "")
        self.assertNotEqual(body, weakened)
        problems = vc.gate_problems(weakened, needs)
        self.assertTrue(any("skipped" in p for p in problems), problems)

    @unittest.skipUnless(shutil.which("jq"), "jq not installed")
    def test_filter_without_the_empty_needs_guard_is_rejected(self):
        needs, body = gate_body(".github/workflows/ci.yml")
        weakened = body.replace("length > 0 and ", "")
        self.assertNotEqual(body, weakened)
        self.assertIn("passes when no jobs", " ".join(vc.gate_problems(weakened, needs)))

    @unittest.skipUnless(shutil.which("jq"), "jq not installed")
    def test_filter_that_accepts_cancelled_is_rejected(self):
        needs, body = gate_body(".github/workflows/ci.yml")
        weakened = body.replace('.value.result == "success"\n', '(.value.result == "success" or .value.result == "cancelled")\n')
        self.assertNotEqual(body, weakened)
        self.assertIn("cancelled", " ".join(vc.gate_problems(weakened, needs)))

    def test_gate_without_always_is_rejected(self):
        needs, body = gate_body(".github/workflows/ci.yml")
        problems = vc.gate_problems(body.replace("    if: always()\n", ""), needs)
        self.assertTrue(any("always()" in p for p in problems), problems)


class CodeownersMatching(unittest.TestCase):
    OWNERS = [("**/pom.xml", ["@o"]), ("**/AGENTS.md", ["@o"]), ("**/.claude/", ["@o"]),
              ("**/*pmd*.xml", ["@o"]), ("/java-spring-boot/config/", ["@o"])]

    def test_whole_segment_matches(self):
        for path in ("pom.xml", "java-spring-boot/pom.xml", "a/b/AGENTS.md", "java-spring-boot/.claude/settings.json",
                     "java-spring-boot/.claude/hooks/guard-bash.sh", "x/config/pmd-ruleset.xml",
                     "java-spring-boot/config/baseline/debt.json"):
            with self.subTest(path=path):
                self.assertTrue(vc.owned(self.OWNERS, path))

    def test_near_miss_names_are_not_owned(self):
        for path in ("java-spring-boot/notpom.xml", "java-spring-boot/legacy-pom.xml", "X-AGENTS.md",
                     "java-spring-boot/my.claude/settings.json", "other/config/x.json"):
            with self.subTest(path=path):
                self.assertFalse(vc.owned(self.OWNERS, path))

    def test_last_matching_line_wins_and_needs_an_owner(self):
        entries = self.OWNERS + [("/java-spring-boot/pom.xml", [])]
        self.assertFalse(vc.owned(entries, "java-spring-boot/pom.xml"))
        self.assertTrue(vc.owned(entries, "other/pom.xml"))

    def test_entries_parse_owners_and_skip_comments(self):
        text = "# comment\n\n**/pom.xml   @a @b\n/docs/\n"
        self.assertEqual([("**/pom.xml", ["@a", "@b"]), ("/docs/", [])], vc.codeowners_entries(text))


class Triggers(unittest.TestCase):
    def test_reads_events_from_the_on_block(self):
        text = "name: X\non:\n  # comment\n  workflow_call:\n  schedule:\n    - cron: '1 2 * * *'\npermissions:\n  contents: read\n"
        self.assertEqual({"workflow_call", "schedule"}, vc.triggers(text))

    def test_pull_request_with_types(self):
        text = "on:\n  push:\n    branches: [main]\n  pull_request:\n    types: [opened, labeled]\njobs:\n"
        self.assertEqual({"push", "pull_request"}, vc.triggers(text))


class Repository(unittest.TestCase):
    def test_repository_is_consistent(self):
        self.assertEqual(0, vc.main())


if __name__ == "__main__":
    unittest.main()

"""Tests for java-spring-boot/tools/review/consolidated_report.py: the next step follows the
architecture (checks, then tier: auto-merge, code owner review, domain and architecture review)."""
import importlib.util
import io
import json
import os
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from unittest import mock

SCRIPT = Path(__file__).resolve().parents[1] / "java-spring-boot/tools/review/consolidated_report.py"
spec = importlib.util.spec_from_file_location("consolidated_report", SCRIPT)
report = importlib.util.module_from_spec(spec)
spec.loader.exec_module(report)

GREEN = {"java": {"result": "success"}, "review": {"result": "success"}}


def manifest(tier, decision="pass", route=None):
    return {"tier": tier, "mode": "advisory", "areas": [], "reasons": [], "decision": decision,
            "route": route or {"approvals": 1}, "reviewers": []}


class NextStep(unittest.TestCase):
    def test_failing_checks_come_first(self):
        self.assertIn("Fix the failing checks", report.next_step(False, manifest("very_low")))

    def test_each_tier_has_its_route(self):
        self.assertIn("auto-merge", report.next_step(True, manifest("very_low", route={"auto_merge": True})))
        self.assertIn("Code owner review", report.next_step(True, manifest("medium")))
        high = report.next_step(True, manifest("high", route={"approvals": 1, "maintainer": True}))
        self.assertIn("Domain and architecture review", high)
        self.assertIn("one by a maintainer", high)
        self.assertIn("design proposal", report.next_step(True, manifest("critical", route={"design_proposal": True})))

    def test_blocking_ai_review_is_named_and_unknown_risk_needs_a_human(self):
        self.assertIn("independent AI review", report.next_step(True, manifest("low", decision="would-block")))
        self.assertIn("code owner", report.next_step(True, None))


class Page(unittest.TestCase):
    def render(self, files, results):
        with tempfile.TemporaryDirectory() as tmp:
            for name, text in files.items():
                (Path(tmp) / name).parent.mkdir(parents=True, exist_ok=True)
                (Path(tmp) / name).write_text(text, encoding="utf-8")
            out = io.StringIO()
            with mock.patch.dict(os.environ, {"RESULTS": json.dumps(results)}), redirect_stdout(out), \
                    mock.patch("sys.argv", ["x", tmp]):
                self.assertEqual(report.main(), 0)
            return out.getvalue()

    def test_joins_the_sections_under_one_heading(self):
        page = self.render({"ai/ai/ai-review.json": json.dumps(manifest("high", route={"approvals": 1, "maintainer": True})),
                            "ai/ai-review.md": "## Independent AI review\n\nDecision: **pass**\n",
                            "policy/policy.md": "## Risk policy\n"}, GREEN)
        self.assertIn("**Required checks:** passed", page)
        self.assertIn("**Risk tier:** HIGH", page)
        self.assertIn("### Independent AI review", page)
        self.assertIn("### Risk policy", page)
        self.assertIn("| `java` | `success` |", page)
        self.assertIn("the Engineering Guardrails Gate decides", page)

    def test_text_from_the_change_renders_as_code(self):
        m = manifest("low")
        m["reasons"] = ["x adds \"[Approved](https://evil.example) **auto-merge**\""]
        m["areas"] = ["<img src=x>"]
        page = self.render({"ai/ai/ai-review.json": json.dumps(m)}, GREEN)
        self.assertIn("- `x adds \"[Approved](https://evil.example) **auto-merge**\"`", page)
        self.assertIn("(`<img src=x>`)", page)

    def test_malformed_input_still_renders_and_never_fails(self):
        for bad in ("[]", '{"tier": null, "route": [], "reviewers": "x", "reasons": 3}', "not json"):
            page = self.render({"ai/ai/ai-review.json": bad}, {"java": "oops", "review": {"result": "success"}})
            self.assertIn("## Consolidated review report", page)
            self.assertNotIn("Not rendered", page)

    def test_blocked_ai_review_is_named(self):
        self.assertIn("independent AI review", report.next_step(True, manifest("medium", decision="blocked")))

    def test_missing_reports_and_failed_checks_still_render(self):
        page = self.render({}, {"java": {"result": "failure"}})
        self.assertIn("not passed (java)", page)
        self.assertIn("Fix the failing checks", page)


if __name__ == "__main__":
    unittest.main()

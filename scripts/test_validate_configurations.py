"""Tests for validate-configurations.py: each check must fail on the fault it exists to catch.

Run: python3 -I -m unittest discover -s scripts -p 'test_*.py'
"""
import re
import importlib.util
import io
import shutil
import subprocess
import tempfile
import unittest
from contextlib import redirect_stdout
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
        weakened = body.replace('.key == "review" and ($event | IN("pull_request", "pull_request_review") | not) and ', "")
        self.assertNotEqual(body, weakened)
        problems = vc.gate_problems(weakened, needs)
        self.assertTrue(any("skipped" in p for p in problems), problems)

    @unittest.skipUnless(shutil.which("jq"), "jq not installed")
    def test_filter_that_skips_the_review_on_a_review_event_is_rejected(self):
        needs, body = gate_body(".github/workflows/ci.yml")
        weakened = body.replace('IN("pull_request", "pull_request_review")', 'IN("pull_request")')
        self.assertNotEqual(body, weakened)
        self.assertIn("passes when review skipped on a review", " ".join(vc.gate_problems(weakened, needs)))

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

    @unittest.skipUnless(shutil.which("jq"), "jq not installed")
    def test_filter_that_special_cases_another_job_is_rejected(self):
        needs, body = gate_body(".github/workflows/ci.yml")
        weakened = body.replace('.value.result == "success"\n', '.value.result == "success" or .key == "security"\n')
        self.assertNotEqual(body, weakened)
        self.assertIn("security failure", " ".join(vc.gate_problems(weakened, needs)))

    def test_neutralised_gate_steps_are_rejected(self):
        needs, body = gate_body(".github/workflows/ci.yml")
        filter_end = body.rindex("'")
        weakenings = {
            "continue-on-error": body.replace("    timeout-minutes: 5\n", "    timeout-minutes: 5\n    continue-on-error: true\n"),
            "after its jq filter": body[: filter_end + 1] + " || true\n",
            "exactly one step": body + "      - run: echo ok\n",
            "RESULTS": body.replace("${{ toJSON(needs) }}", "'{\"java\":{\"result\":\"success\"}}'"),
            "not if": body.replace("      - name: Require every guardrail\n",
                                        "      - name: Require every guardrail\n        if: ${{ false }}\n"),
            "not if (on the dash line)": body.replace("      - name: Require every guardrail\n",
                                                       "      - if: ${{ false }}\n        name: Require every guardrail\n"),
            "shell": body.replace("        run: |\n", "        shell: true {0}\n        run: |\n"),
            "end before its filter": body.replace("        run: |\n", "        run: |\n          exit 0\n"),
        }
        for label, weakened in weakenings.items():
            expected = label.split(" (")[0]
            with self.subTest(weakening=label):
                self.assertNotEqual(body, weakened)
                self.assertIn(expected, " ".join(vc.gate_problems(weakened, needs)))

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


FIXTURE_CI = """name: CI
on:
  push:
    branches: [main]
  pull_request:
permissions:
  contents: read
jobs:
  build:
    name: Build
    uses: ./.github/workflows/build.yml
  gate:
    name: Engineering Guardrails Gate
    if: always()
    needs: [build]
    runs-on: ubuntu-latest
    timeout-minutes: 5
    steps:
      - name: Require every guardrail
        env:
          RESULTS: ${{ toJSON(needs) }}
          EVENT: ${{ github.event_name }}
        run: |
          echo "$RESULTS" | jq -e --arg event "$EVENT" '
            to_entries | length > 0 and all(.[]; .value.result == "success"
              or (.key == "review" and ($event | IN("pull_request", "pull_request_review") | not) and .value.result == "skipped"))'
"""
FIXTURE_BUILD = """name: Build
on:
  workflow_call:
permissions:
  contents: read
jobs:
  compile:
    name: Compile
    runs-on: ubuntu-latest
    steps:
      - run: echo build
"""


class WorkflowsOutsideTheGate(unittest.TestCase):
    """main() on a fixture repository: each fault must be reported."""

    def run_main(self, extra: "dict[str, str]", ruleset_check: str = "Engineering Guardrails Gate") -> str:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            files = {".github/workflows/ci.yml": FIXTURE_CI, ".github/workflows/build.yml": FIXTURE_BUILD,
                     ".github/CODEOWNERS": "/.github/ @o\n",
                     ".github/rulesets/main.json": '{"rules": [{"type": "required_status_checks", "parameters": '
                                                   '{"required_status_checks": [{"context": "%s"}]}}]}' % ruleset_check,
                     **extra}
            for name, text in files.items():
                (root / name).parent.mkdir(parents=True, exist_ok=True)
                (root / name).write_text(text, encoding="utf-8")
            saved = vc.ROOT
            vc.ROOT = root
            try:
                out = io.StringIO()
                with redirect_stdout(out):
                    code = vc.main()
            finally:
                vc.ROOT = saved
            return f"{code} {out.getvalue()}"

    @unittest.skipUnless(shutil.which("jq"), "jq not installed")
    def test_fixture_is_consistent(self):
        self.assertTrue(self.run_main({}).startswith("0 "))

    def test_workflow_with_its_own_pull_request_trigger(self):
        extra = {".github/workflows/scan.yml": "name: Scan\non:\n  pull_request:\npermissions:\n  contents: read\n"
                                               "jobs:\n  scan:\n    runs-on: ubuntu-latest\n    steps:\n      - run: echo\n"}
        self.assertIn("scan.yml: runs on push or pull_request outside ci.yml", self.run_main(extra))

    def test_workflow_on_reviews_or_the_merge_queue_outside_ci(self):
        for trigger in ("pull_request_review:\n    types: [submitted]\n", "merge_group:\n"):
            extra = {".github/workflows/scan.yml": "name: Scan\non:\n  " + trigger + "permissions:\n  contents: read\n"
                                                   "jobs:\n  scan:\n    runs-on: ubuntu-latest\n    steps:\n      - run: echo\n"}
            with self.subTest(trigger=trigger):
                self.assertIn("scan.yml: runs on push or pull_request outside ci.yml", self.run_main(extra))

    def test_inline_on_and_yaml_extension(self):
        extra = {".github/workflows/scan.yaml": "name: Scan\non: [push, pull_request]\npermissions:\n  contents: read\n"
                                                "jobs:\n  scan:\n    runs-on: ubuntu-latest\n    steps:\n      - run: echo\n"}
        self.assertIn("scan.yaml: on: is not a block mapping", self.run_main(extra))

    def test_reusable_workflow_not_called(self):
        extra = {".github/workflows/orphan.yml": FIXTURE_BUILD.replace("Build", "Orphan")}
        self.assertIn("orphan.yml: reusable workflow not called", self.run_main(extra))

    def test_labels_from_the_event_payload(self):
        build = FIXTURE_BUILD.replace("      - run: echo build\n", "      - run: echo build\n        env:\n"
                                      "          X: ${{ contains(github.event.pull_request.labels.*.name, 'a') }}\n")
        self.assertIn("reads labels from the event payload", self.run_main({".github/workflows/build.yml": build}))

    def test_approvals_step_that_drops_a_filter(self):
        shipped = (Path(__file__).resolve().parents[1] / ".github/workflows/review.yml").read_text(encoding="utf-8")
        self.assertNotIn("approvals step", self.run_main({".github/workflows/review.yml": shipped,
                         ".github/workflows/ci.yml": FIXTURE_CI.replace("./.github/workflows/build.yml",
                                                                         "./.github/workflows/review.yml")}))
        weakened = shipped.replace("[[ \"${login,,}\" == \"${PR_AUTHOR,,}\" ]] && continue\n", "") \
            .replace("PR_AUTHOR: ${{ github.event.pull_request.user.login }}", "") \
            .replace(" and .created_at == .updated_at", "")
        out = self.run_main({".github/workflows/review.yml": weakened})
        self.assertIn("no longer excludes the pull request author", out)
        self.assertIn("no longer drops edited comments", out)
        one_job = shipped.replace(' --evidence-dir "$RUNNER_TEMP/review-evidence"', "")
        self.assertIn("the gate must read reports from a separate evidence job",
                      self.run_main({".github/workflows/review.yml": one_job}))
        gate_job = shipped.index("Review coverage")
        java = "java-version: '25'  # the harness's; a project on 21 builds with it at release 21\n"
        cached = shipped[:gate_job] + shipped[gate_job:].replace(java, java + "          cache: maven\n", 1)
        self.assertIn("job review restores a cache", self.run_main({".github/workflows/review.yml": cached}))
        security = (Path(__file__).resolve().parents[1] / ".github/workflows/security.yml").read_text(encoding="utf-8")
        sbom_java = "java-version: ${{ inputs.java-version || '25' }}\n"
        cached_sbom = security.replace(sbom_java, sbom_java + "          cache: maven\n", 1)
        self.assertIn("restores a cache", self.run_main({".github/workflows/security.yml": cached_sbom}))
        no_evidence = shipped.replace("review.sh evidence", "echo skipped")
        self.assertIn("no job runs review.sh evidence", self.run_main({".github/workflows/review.yml": no_evidence}))
        ai = shipped.index("name: Independent AI review")
        from_head = shipped[:ai] + shipped[ai:].replace("github.event.pull_request.base.sha", "github.sha", 1)
        self.assertIn("no longer checks out the base commit", self.run_main({".github/workflows/review.yml": from_head}))
        writer = shipped[:ai] + shipped[ai:].replace("      contents: read\n", "      contents: write\n", 1)
        self.assertIn("has a write permission", self.run_main({".github/workflows/review.yml": writer}))
        ai_cache = shipped[:ai] + shipped[ai:].replace(java, java + "          cache: maven\n", 1)
        self.assertIn("job ai-review restores a cache", self.run_main({".github/workflows/review.yml": ai_cache}))
        leak = shipped.replace("          RISK_HEAD_SHA:", "          LEAK: ${{ secrets.AI_REVIEW_API_KEY }}\n          RISK_HEAD_SHA:", 1)
        self.assertIn("job policy reads a model key", self.run_main({".github/workflows/review.yml": leak}))
        head_harness = shipped[:ai] + shipped[ai:].replace("working-directory: trusted", "working-directory: pr")
        out = self.run_main({".github/workflows/review.yml": head_harness})
        self.assertIn("no longer runs the base commit's harness", out)
        self.assertIn("runs a step in the pull request's checkout", out)
        no_project = shipped[:ai] + shipped[ai:].replace("--project", "--repo", 1)
        self.assertIn("reads the pull request's project as data",
                      self.run_main({".github/workflows/review.yml": no_project}))
        # A comment naming the base commit does not stand in for checking it out.
        commented = shipped[:ai] + shipped[ai:].replace(
            "ref: ${{ github.event.pull_request.base.sha }}",
            "ref: ${{ github.event.pull_request.head.sha }} # github.event.pull_request.base.sha", 1)
        self.assertIn("no longer checks out the base commit",
                      self.run_main({".github/workflows/review.yml": commented}))
        unpathed = shipped[:ai] + shipped[ai:].replace("          path: trusted\n", "", 1)
        self.assertIn("no longer checks out the base commit into trusted/",
                      self.run_main({".github/workflows/review.yml": unpathed}))
        enters_pr = shipped[:ai] + shipped[ai:].replace(
            "          mkdir -p \"$RUNNER_TEMP/review-report\"\n",
            "          mkdir -p \"$RUNNER_TEMP/review-report\"\n          (cd ../../pr/java-spring-boot && ./mvnw -q test)\n", 1)
        self.assertIn("runs a step in the pull request's checkout",
                      self.run_main({".github/workflows/review.yml": enters_pr}))
        job_level = shipped[:ai] + shipped[ai:].replace(
            "    timeout-minutes: 38\n", "    timeout-minutes: 38\n    env:\n      K: ${{ secrets.AI_REVIEW_API_KEY }}\n", 1)
        self.assertIn("reads a model key outside the step that runs review.sh ai-review",
                      self.run_main({".github/workflows/review.yml": job_level}))
        build_step = shipped[:ai] + shipped[ai:].replace(
            "        continue-on-error: true\n",
            "        continue-on-error: true\n        env:\n          K: ${{ secrets.AI_REVIEW_API_KEY }}\n", 1)
        self.assertIn("reads a model key outside the step that runs review.sh ai-review",
                      self.run_main({".github/workflows/review.yml": build_step}))
        computed = shipped[:ai] + shipped[ai:].replace(
            "        continue-on-error: true\n",
            "        continue-on-error: true\n        env:\n          K: ${{ secrets[format('{0}_KEY', 'AI_REVIEW_API')] }}\n", 1)
        self.assertIn("reads a secret by index", self.run_main({".github/workflows/review.yml": computed}))
        # GitHub evaluates expressions on a shell comment line too.
        in_comment = shipped.replace("          RISK_HEAD_SHA:", "          X: |\n            # ${{ secrets.AI_REVIEW_API_KEY }}\n          RISK_HEAD_SHA:", 1)
        self.assertIn("job policy reads a model key", self.run_main({".github/workflows/review.yml": in_comment}))
        # Any edit to the key-holding job, even one no pattern anticipates, needs a reviewed digest.
        globbed = shipped[:ai] + shipped[ai:].replace(
            "          mkdir -p \"$RUNNER_TEMP/review-report\"\n",
            "          mkdir -p \"$RUNNER_TEMP/review-report\"\n          cd \"$GITHUB_WORKSPACE\"/p[r]/java-spring-boot && ./mvnw -B test\n", 1)
        self.assertIn("(independent AI review) changed", self.run_main({".github/workflows/review.yml": globbed}))
        self.assertNotIn("changed", self.run_main({".github/workflows/review.yml": shipped}))
        top_env = shipped.replace("permissions:\n  contents: read\njobs:\n",
                                  "permissions:\n  contents: read\nenv:\n  K: ${{ secrets.AI_REVIEW_API_KEY }}\njobs:\n", 1)
        self.assertIn("outside a job", self.run_main({".github/workflows/review.yml": top_env}))
        self.assertNotIn("outside a job", self.run_main({".github/workflows/review.yml": shipped}))
        for every in ("${{ join(secrets.*, ',') }}", "${{ toJSON (secrets) }}"):
            exposed = shipped.replace("          RISK_HEAD_SHA:", f"          ALL: {every}\n          RISK_HEAD_SHA:", 1)
            self.assertIn("exposes every secret", self.run_main({".github/workflows/review.yml": exposed}), every)
        unowned = self.run_main({".github/workflows/review.yml": shipped, ".github/CODEOWNERS": "/docs/ @o\n"})
        for path in ["scripts/validate-configurations.py", *vc.AI_REVIEW_JOB_SHA256]:
            unowned_all = self.run_main({path: (Path(__file__).resolve().parents[1] / path).read_text(encoding="utf-8"),
                                         ".github/CODEOWNERS": "/docs/ @o\n"})
            self.assertIn(f"{path} pins or holds the model key but is not owned", unowned_all)
        for leak in ("${{ secrets.ai_review_api_key }}", "${{ SECRETS.AI_REVIEW_API_KEY }}",
                     "\"echo 'a #' ${{ secrets.AI_REVIEW_API_KEY }}\"", "${{ secrets.OPENAI_API_KEY }}"):
            leaked = shipped.replace("          RISK_HEAD_SHA:", f"          LEAK: {leak}\n          RISK_HEAD_SHA:", 1)
            self.assertIn("job policy reads a model key", self.run_main({".github/workflows/review.yml": leaked}), leak)
        inherit = shipped.replace("          RISK_HEAD_SHA:", "          ALL: ${{ toJSON(secrets) }}\n          RISK_HEAD_SHA:", 1)
        self.assertIn("exposes every secret", self.run_main({".github/workflows/review.yml": inherit}))
        legacy = shipped.replace('.user.type == "User"', '.author_association == "MEMBER"')
        self.assertIn("filters approvals by author_association", self.run_main({".github/workflows/review.yml": legacy}))

    def test_only_the_review_call_in_ci_yml_may_pass_the_model_key(self):
        root = Path(__file__).resolve().parents[1]
        ci = (root / ".github/workflows/ci.yml").read_text(encoding="utf-8")
        review = (root / ".github/workflows/review.yml").read_text(encoding="utf-8")
        shipped = self.run_main({".github/workflows/ci.yml": ci, ".github/workflows/review.yml": review})
        self.assertNotIn("model key", shipped)
        leak = ci.replace("    uses: ./.github/workflows/java-spring-boot.yml\n",
                          "    uses: ./.github/workflows/java-spring-boot.yml\n    secrets:\n"
                          "      AI_REVIEW_API_KEY: ${{ secrets.AI_REVIEW_API_KEY }}\n", 1)
        self.assertIn("job java reads a model key",
                      self.run_main({".github/workflows/ci.yml": leak, ".github/workflows/review.yml": review}))
        renamed = ci.replace("      AI_REVIEW_API_KEY: ${{ secrets.AI_REVIEW_API_KEY }}",
                             "      OTHER: ${{ secrets.AI_REVIEW_API_KEY }}", 1)
        self.assertIn("job review reads a model key",
                      self.run_main({".github/workflows/ci.yml": renamed, ".github/workflows/review.yml": review}))
        inherit = ci.replace("      AI_REVIEW_API_KEY: ${{ secrets.AI_REVIEW_API_KEY }}", "    secrets: inherit", 1)
        self.assertIn("exposes every secret",
                      self.run_main({".github/workflows/ci.yml": inherit, ".github/workflows/review.yml": review}))

    def test_only_the_risk_tier_job_may_write_to_the_pull_request(self):
        root = Path(__file__).resolve().parents[1]
        ci = (root / ".github/workflows/ci.yml").read_text(encoding="utf-8")
        shipped = (root / ".github/workflows/review.yml").read_text(encoding="utf-8")

        def run(review: str, ci_text: str = ci) -> str:
            return self.run_main({".github/workflows/ci.yml": ci_text, ".github/workflows/review.yml": review})

        def tier_job(old: str, new: str) -> str:
            t, a = shipped.index("name: Risk tier"), shipped.index("name: Independent AI review")
            self.assertIn(old, shipped[t:a])
            return shipped[:t] + shipped[t:a].replace(old, new) + shipped[a:]

        def policy_job(old: str, new: str) -> str:
            p = shipped.index("name: Risk policy")
            self.assertIn(old, shipped[p:])
            return shipped[:p] + shipped[p:].replace(old, new, 1)

        clean = run(shipped)
        self.assertNotIn("Risk tier", clean)
        self.assertNotIn("write to the pull request", clean)
        self.assertNotIn("permissions", clean)
        # The job is pinned: any edit, even one no pattern anticipates, needs a reviewed digest.
        sneaky = tier_job('          bash tools/review/risk-label.sh "$OUT"\n',
                          '          bash tools/review/risk-label.sh "$OUT"\n          D=p; bash "$GITHUB_WORKSPACE/${D}r/x.sh"\n')
        self.assertIn("job risk-tier (Risk tier) changed; it can write to the pull request", run(sneaky))
        unpathed = tier_job("          ref: ${{ github.event.pull_request.head.sha }}\n          path: pr\n",
                            "          ref: ${{ github.event.pull_request.head.sha }}\n")
        self.assertIn("(Risk tier) changed", run(unpathed))
        # The pattern checks, each on its own.
        self.assertIn("(Risk tier) no longer checks out the base commit",
                      run(tier_job("github.event.pull_request.base.sha", "github.sha")))
        in_pr = run(tier_job("working-directory: trusted", "working-directory: pr"))
        self.assertIn("(Risk tier) no longer runs the base commit's harness", in_pr)
        self.assertIn("(Risk tier) runs a step in the pull request's checkout", in_pr)
        self.assertIn("(Risk tier) runs a step in the pull request's checkout",
                      run(tier_job('          mkdir -p "$OUT"\n',
                                   '          mkdir -p "$OUT"\n          (cd "$GITHUB_WORKSPACE/pr" && make)\n')))
        self.assertIn("(Risk tier) no longer reads the pull request's project as data",
                      run(tier_job("--project", "--repo")))
        self.assertIn("(Risk tier) restores a cache",
                      run(tier_job("java-version: '25'  # the harness's; a project on 21 builds with it at release 21\n", "java-version: '25'  # the harness's; a project on 21 builds with it at release 21\n          cache: maven\n")))
        self.assertIn("(Risk tier) restores a cache",
                      run(tier_job("      - name: Classify\n",
                                   "      - uses: actions/cache@0057852bfaa89a56745cba8c7296529d2fc39830 # v4\n"
                                   "        with:\n          path: ~/.m2\n          key: m2\n      - name: Classify\n")))
        self.assertIn("(Risk tier) leaves a token in a checkout",
                      run(tier_job("          persist-credentials: false\n          fetch-depth: 0\n",
                                   "          fetch-depth: 0\n")))
        self.assertIn("(Risk tier) has another write permission (contents)",
                      run(tier_job("      contents: read\n      pull-requests: write\n",
                                   "      contents: write\n      pull-requests: write\n")))
        self.assertIn("(Risk tier) reads a model key",
                      run(tier_job("          GH_TOKEN: ${{ github.token }}\n",
                                   "          GH_TOKEN: ${{ github.token }}\n          K: ${{ secrets.AI_REVIEW_API_KEY }}\n")))
        # Any other job: the policy job runs the pull request's harness.
        for grant in ("      pull-requests: write\n", "      issues: write\n", "        pull-requests: write\n"):
            self.assertIn("job policy (Risk tier) can write to the pull request",
                          run(policy_job("      pull-requests: read\n", grant)), grant)
        self.assertIn("job policy (Risk tier) can write to the pull request",
                      run(policy_job("      pull-requests: read\n", "      pull-requests: write  # review.sh pr-status\n")))
        # Shapes a line check would miss are refused outright.
        shapes = {
            "flow mapping": ("    permissions:\n      contents: read\n      pull-requests: read\n",
                             "    permissions: {contents: read, pull-requests: write}\n"),
            "write-all": ("    permissions:\n      contents: read\n      pull-requests: read\n",
                          "    permissions: write-all\n"),
            "quoted write-all": ("    permissions:\n      contents: read\n      pull-requests: read\n",
                                 '    permissions: "write-all"\n'),
            "quoted value": ("      pull-requests: read\n", '      pull-requests: "write"\n'),
            "quoted key": ("      pull-requests: read\n", '      "pull-requests": write\n'),
            "alias": ("    permissions:\n      contents: read\n      pull-requests: read\n",
                      "    permissions: *tier\n"),
        }
        for name, (old, new) in shapes.items():
            out = run(policy_job(old, new))
            self.assertTrue("writes permissions inline" in out or "is not `scope: read|write|none`" in out
                            or "YAML anchor" in out, f"{name}: {out}")
        for quoted in ('    "permissions": write-all\n', "    'permissions': {pull-requests: write}\n"):
            out = run(policy_job("    permissions:\n      contents: read\n      pull-requests: read\n", quoted))
            self.assertIn("writes permissions inline", out, quoted)
        # Structure a line check cannot read is refused, wherever it is.
        structure = {
            "one-line job": ("  risk-tier:\n", "  x: {runs-on: ubuntu-latest, permissions: write-all, steps: [{run: make}]}\n  risk-tier:\n",
                             "declares a job that is not"),
            "escaped key": ("    permissions:\n      contents: read\n      pull-requests: read\n",
                            '    "perm\\x69ssions": write-all\n', "quotes a key"),
            "complex key": ("    permissions:\n      contents: read\n      pull-requests: read\n",
                            "    ? permissions\n    : write-all\n", "uses a complex key"),
            "flow mapping": ("    runs-on: ubuntu-latest\n", "    runs-on: ubuntu-latest\n    env: {A: b}\n",
                             "uses a flow mapping"),
            "tab": ("    runs-on: ubuntu-latest\n", "    runs-on: ubuntu-latest\n\t   env:\n", "indents with a tab"),
        }
        for name, (old, new, problem) in structure.items():
            self.assertIn(problem, run(policy_job(old, new)), name)
        node_properties = {
            "tag on the key": "    !!str permissions: write-all\n",
            "anchor on the key": "    &p permissions: write-all\n",
            "tag on the value": "    permissions: !!str write-all\n",
        }
        for name, shape in node_properties.items():
            out = run(policy_job("    permissions:\n      contents: read\n      pull-requests: read\n", shape))
            self.assertTrue("not a plain `key: value`" in out or "YAML anchor" in out or "writes permissions inline" in out,
                            f"{name}: {out}")
        self.assertIn("not a plain `key: value`", run(policy_job("    permissions:\n      contents: read\n      pull-requests: read\n",
                                                                "    !!str permissions: write-all\n")))
        for value in ("    runs-on: !!str ubuntu-latest\n", "    runs-on: *runner\n", "    runs-on: &r ubuntu-latest\n"):
            out = run(policy_job("    runs-on: ubuntu-latest\n", value))
            self.assertIn("not a plain `key: value`", out, value)
        # A `key: |` inside a multi-line quoted string must not hide what follows it.
        for key in ("    !!str permissions: write-all\n", "    &p permissions: write-all\n",
                    '    "perm\\x69ssions": write-all\n'):
            for opening in ('    environment: "x\n   foo: |\n     y"\n', "    environment: 'x\n   foo: |\n     y'\n",
                            '    environment: "x\\"\n   foo: |\n     y"\n'):
                hidden = policy_job("    permissions:\n      contents: read\n      pull-requests: read\n", opening + key)
                self.assertIn("has a quoted value that does not end on its line", run(hidden), opening + key)
        # A block scalar on a list item ends at its key's column: sibling keys are read.
        sibling = policy_job("      - run: mkdir -p \"$RUNNER_TEMP/review-report\"\n",
                             "      - run: |\n          echo\n        with: {a: b}\n        env: &e\n          A: !!str x\n")
        out = run(sibling)
        self.assertIn("uses a flow mapping", out)
        self.assertIn("not a plain `key: value`", out)
        # Flow sequences are read element by element.
        for needs in ("    needs: [evidence, {a: b}]\n", "    needs: [!!str evidence]\n", "    needs: [evidence, *x]\n"):
            self.assertIn("flow sequence element", run(policy_job("    runs-on: ubuntu-latest\n",
                                                                  "    runs-on: ubuntu-latest\n" + needs)), needs)
        for item in ("      - !!str evidence\n", "      - ? evidence\n", "      - &a evidence\n", "      - *a\n"):
            self.assertIn("not a plain `key: value`", run(policy_job("    runs-on: ubuntu-latest\n",
                          "    runs-on: ubuntu-latest\n    needs:\n" + item)), item)
        self.assertNotIn("does not end on its line", run(policy_job("    runs-on: ubuntu-latest\n",
                         "    runs-on: ubuntu-latest\n    env:\n      A: \"a \\\" b\"\n      B: 'it''s'\n")))
        self.assertIn("quotes a key", run(policy_job("      - uses: actions/checkout@",
                                                     '      - "uses": actions/checkout@')))
        self.assertIn("indents with a tab", run(policy_job("    runs-on: ubuntu-latest\n",
                                                           "    runs-on: ubuntu-latest\n  \t  env:\n")))
        # A brace inside a value is not a flow mapping: one-line scripts and quoted strings are fine.
        fine = policy_job("      - run: mkdir -p \"$RUNNER_TEMP/review-report\"\n",
                          "      - run: mkdir -p \"${RUNNER_TEMP}/review-report\"\n        env:\n          A: 'x{y'\n")
        self.assertNotIn("flow mapping", run(fine))
        self.assertNotIn("not a plain", run(fine))
        self.assertIn("uses a flow mapping", run(policy_job("    runs-on: ubuntu-latest\n",
                                                            "    runs-on: ubuntu-latest\n    needs: [{a: b}]\n")))
        self.assertIn("uses a flow mapping", run(policy_job("    runs-on: ubuntu-latest\n",
                      "    runs-on: ubuntu-latest\n    steps:\n      - with: {a: b}\n")))
        # Run scripts are shell, not YAML: braces there are fine.
        self.assertNotIn("flow mapping", run(policy_job('          raw="$RUNNER_TEMP/reviews-raw.jsonl"\n',
                                                         '          raw="$RUNNER_TEMP/reviews-raw.jsonl"; f() { :; }\n')))
        # A copy of the job in a workflow the pin does not list is still pinned (as changed).
        t, a = shipped.index("  risk-tier:\n"), shipped.index("  ai-review:\n")
        label_wf = ("name: Label\non:\n  workflow_call:\npermissions:\n  contents: read\njobs:\n" + shipped[t:a])
        ci_label = ci.replace("  report:\n", "  label:\n    uses: ./.github/workflows/label.yml\n    permissions:\n"
                              "      contents: read\n      pull-requests: write\n  report:\n", 1)
        self.assertIn("label.yml: job risk-tier (Risk tier) changed",
                      self.run_main({".github/workflows/ci.yml": ci_label, ".github/workflows/review.yml": shipped,
                                     ".github/workflows/label.yml": label_wf}))
        # Never fail the check: every step has its own limit inside the job's.
        self.assertIn("(Risk tier) has a step without its own timeout-minutes",
                      run(tier_job("        timeout-minutes: 3\n        continue-on-error: true\n        with:\n",
                                   "        continue-on-error: true\n        with:\n")))
        self.assertIn("(Risk tier) has a step without its own timeout-minutes",
                      run(tier_job("        timeout-minutes: 12\n        continue-on-error: true\n",
                                   "        timeout-minutes: 12\n")))
        self.assertIn("(Risk tier) has step limits (29 min) that do not fit inside the job's timeout-minutes (29)",
                      run(tier_job("    timeout-minutes: 33\n", "    timeout-minutes: 29\n")))
        self.assertIn("(Risk tier) does not continue on error at job level",
                      run(tier_job("    continue-on-error: true\n    permissions:\n", "    permissions:\n")))
        anchored = tier_job("    permissions:\n", "    permissions: &prw\n")
        self.assertIn("YAML anchor", run(anchored))
        merged = policy_job("    permissions:\n      contents: read\n      pull-requests: read\n",
                            "    permissions:\n      <<: *prw\n")
        self.assertIn("YAML anchor", run(merged))
        # At workflow level, in any shape.
        for top in ("permissions:\n  contents: read\n  pull-requests: write\n",
                    "permissions:\n  contents: read\n  issues: write\n",
                    "permissions:\n    contents: read\n    pull-requests: write\n",
                    "permissions: write-all\n",
                    "permissions: {contents: read, pull-requests: write}\n"):
            edited = shipped.replace("permissions:\n  contents: read\njobs:\n", top + "jobs:\n", 1)
            self.assertNotEqual(edited, shipped)
            out = run(edited)
            self.assertTrue("grants write to the pull request at workflow level" in out
                            or "writes permissions inline" in out, f"{top!r}: {out}")
        # ci.yml grants it only to its call of review.yml, and no more than that.
        java = ci.replace("    uses: ./.github/workflows/java-spring-boot.yml\n",
                          "    uses: ./.github/workflows/java-spring-boot.yml\n    permissions:\n"
                          "      contents: read\n      pull-requests: write\n", 1)
        self.assertIn("job java (Risk tier) can write to the pull request", run(shipped, java))
        block = "      contents: read\n"
        self.assertIn(block, ci)
        wider = ci.replace("      pull-requests: write\n", "      pull-requests: write\n      issues: write\n", 1)
        self.assertIn("job review grants review.yml more than", run(shipped, wider))
        contents = ci.replace("    uses: ./.github/workflows/review.yml\n    permissions:\n      contents: read\n",
                              "    uses: ./.github/workflows/review.yml\n    permissions:\n      contents: write\n", 1)
        self.assertNotEqual(contents, ci)
        self.assertIn("job review grants review.yml more than", run(shipped, contents))
        self.assertIn("writes permissions inline", run(shipped, ci.replace(
            "    uses: ./.github/workflows/review.yml\n    permissions:\n", "    uses: ./.github/workflows/review.yml\n    permissions: write-all\n", 1)))

    def test_run_scripts_must_parse_and_continue_their_commands(self):
        build = FIXTURE_BUILD.replace("      - run: echo build\n",
                                      "      - run: |\n          tool --a x \\\\\n            --prefix y/\n")
        self.assertIn("doubled backslash splits the command", self.run_main({".github/workflows/build.yml": build}))
        fine = FIXTURE_BUILD.replace("      - run: echo build\n",
                                     "      - run: |\n          tool --a \"${{ github.sha }}\" \\\n            --prefix y/\n")
        self.assertNotIn("run script", self.run_main({".github/workflows/build.yml": fine}))
        broken = FIXTURE_BUILD.replace("      - run: echo build\n", "      - run: |\n          if true; then echo x\n")
        self.assertIn("does not parse", self.run_main({".github/workflows/build.yml": broken}))

    def test_the_harness_comes_only_from_this_repository_at_the_pinned_commit(self):
        repo = Path(__file__).resolve().parents[1]
        shipped = (repo / ".github/workflows/review.yml").read_text(encoding="utf-8")
        report = (repo / ".github/workflows/report.yml").read_text(encoding="utf-8")
        self.assertEqual([], vc.harness_problems(shipped))
        self.assertEqual([], vc.harness_problems(report))
        self.assertEqual(5, shipped.count("          path: harness\n"))
        fw = vc.FRAMEWORK_REPOSITORY
        ref = f"          ref: ${{{{ job.workflow_repository == '{fw}' && job.workflow_sha || 'unexpected-job-workflow' }}}}\n"
        only_called = f"        if: github.repository != '{fw}'\n"
        checkout = "harness/ other than at the caller-pinned commit"
        for weakened in (shipped.replace(ref, "          ref: ${{ job.workflow_sha }}\n", 1),
                         shipped.replace(ref, "          ref: ${{ job.workflow_sha || 'x' }}\n", 1),
                         shipped.replace(ref, "          ref: main\n", 1),
                         shipped.replace(f"          repository: {fw}\n", "          repository: ${{ job.workflow_repository }}\n", 1),
                         shipped.replace(only_called, "        if: job.workflow_repository != github.repository\n", 1),
                         shipped.replace(only_called, "", 1),
                         shipped.replace("          persist-credentials: false\n          repository:", "          repository:", 1),
                         # Same directory, other spellings: quoted, ./ and a trailing slash.
                         shipped.replace(ref, "          ref: main\n", 1).replace("          path: harness\n", "          path: './harness/'\n", 1),
                         shipped.replace(ref, "          ref: main\n", 1).replace("          path: harness\n", '          path: "harness"\n', 1)):
            self.assertIn(checkout, " ".join(vc.harness_problems(weakened)))
        # Another step writing into harness/, or another checkout of this repository.
        planted = shipped.replace("      - uses: actions/setup-java@", "      - uses: actions/download-artifact@x\n"
                                  "        with:\n          path: harness\n      - uses: actions/setup-java@", 1)
        self.assertIn("writes into harness/ with a step that is not the harness checkout",
                      " ".join(vc.harness_problems(planted)))
        second = shipped.replace("          path: harness\n", "          path: framework\n", 1)
        self.assertIn("checks out this repository or job.workflow_* into framework", " ".join(vc.harness_problems(second)))
        for weakened_report in (report.replace("github.event.pull_request.base.sha", "github.event.pull_request.head.sha"),
                                report.replace("job.workflow_sha || 'unexpected-job-workflow'", "job.workflow_sha")):
            self.assertIn("only the harness/ checkout and the report's may", " ".join(vc.harness_problems(weakened_report)))
        harness_env = f"          HARNESS: ${{{{ github.repository == '{fw}' && 'project/java-spring-boot' || 'harness/java-spring-boot' }}}}"
        for value in ("pr/java-spring-boot",
                      "${{ job.workflow_repository == github.repository && 'project/java-spring-boot' || 'harness/java-spring-boot' }}",
                      f"${{{{ github.repository == '{fw}' && 'pr/java-spring-boot' || 'harness/java-spring-boot' }}}}"):
            swapped = shipped.replace(harness_env, "          HARNESS: " + value, 1)
            self.assertIn("sets HARNESS to something other", " ".join(vc.harness_problems(swapped)))
        self.assertEqual([], vc.harness_problems(shipped.replace(harness_env, harness_env + "\n          # HARNESS: pr/x", 1)))
        out = self.run_main({".github/workflows/review.yml": shipped.replace(ref, "          ref: main\n", 1),
                             ".github/workflows/ci.yml": FIXTURE_CI.replace("./.github/workflows/build.yml",
                                                                             "./.github/workflows/review.yml")})
        self.assertIn("review.yml: checks out " + checkout, out)

    def test_jobs_that_run_the_harness_for_other_repositories_are_pinned(self):
        repo = Path(__file__).resolve().parents[1]
        shipped = (repo / ".github/workflows/review.yml").read_text(encoding="utf-8")
        report = (repo / ".github/workflows/report.yml").read_text(encoding="utf-8")
        self.assertEqual([], vc.platform_job_problems(".github/workflows/review.yml", shipped))
        self.assertEqual([], vc.platform_job_problems(".github/workflows/report.yml", report))
        # The bypasses a pattern rule misses: the caller's own review.sh first on PATH, or the harness
        # run against itself instead of the caller's project.
        gate = 'PATH="$GITHUB_WORKSPACE/$HARNESS/tools/review:$PATH" GUARDRAILS_PROJECT=. review.sh gate'
        self.assertEqual(1, shipped.count(gate))
        for edited, job in ((shipped.replace(gate, 'PATH="$GITHUB_WORKSPACE/project/java-spring-boot/tools/review:$PATH" '
                                                   'GUARDRAILS_PROJECT=. review.sh gate'), "review"),
                            (shipped.replace(gate, 'PATH="$GITHUB_WORKSPACE/$HARNESS/tools/review:$PATH" review.sh gate'), "review"),
                            (shipped.replace("review.sh evidence", "review.sh  evidence"), "evidence"),
                            (shipped.replace("review.sh policy", "review.sh  policy"), "policy")):
            self.assertIn(f"job {job} changed", " ".join(vc.platform_job_problems(".github/workflows/review.yml", edited)))
        self.assertIn("job report changed", " ".join(vc.platform_job_problems(
            ".github/workflows/report.yml", report.replace("base.sha", "head.sha"))))
        self.assertIn("job policy is missing", " ".join(vc.platform_job_problems(
            ".github/workflows/review.yml", shipped.replace("\n  policy:\n", "\n  policy-renamed:\n"))))
        out = self.run_main({".github/workflows/report.yml": report.replace("base.sha", "head.sha"),
                             ".github/workflows/ci.yml": FIXTURE_CI.replace("./.github/workflows/build.yml",
                                                                             "./.github/workflows/report.yml")})
        self.assertIn("report.yml: job report changed", out)

    def test_scheduled_workflows_give_every_input_a_fallback(self):
        repo = Path(__file__).resolve().parents[1]
        for name in ("security.yml", "codeql.yml"):
            text = (repo / ".github/workflows" / name).read_text(encoding="utf-8")
            events = vc.triggers(text)
            self.assertIn("schedule", events, name)
            self.assertEqual([], vc.schedule_input_problems(text, events), name)
            bare = text.replace("${{ inputs.project-path || 'java-spring-boot' }}", "${{ inputs.project-path }}", 1)
            self.assertIn("uses inputs.project-path without a fallback", " ".join(vc.schedule_input_problems(bare, events)), name)
        quality = (repo / ".github/workflows/quality.yml").read_text(encoding="utf-8")
        self.assertEqual([], vc.schedule_input_problems(quality, vc.triggers(quality)))
        self.assertIn("uses inputs.java-version without a fallback",
                      " ".join(vc.schedule_input_problems(quality, vc.triggers(quality) | {"schedule"})))
        self.assertEqual([], vc.schedule_input_problems("x: ${{ inputs.a || 'b' }}\n# ${{ inputs.c }}\n", {"schedule"}))

    def test_every_job_that_reads_the_project_path_checks_it(self):
        repo = Path(__file__).resolve().parents[1]
        check = vc.PROJECT_PATH_CHECK
        for name in ("quality.yml", "security.yml", "codeql.yml", "review.yml"):
            text = (repo / ".github/workflows" / name).read_text(encoding="utf-8")
            self.assertEqual([], vc.project_path_problems(text), name)
            jobs = [j for j in vc.workflow_jobs(text) if "inputs.project-path" in vc.without_comments(j)]
            self.assertTrue(jobs, name)
            for job in jobs:
                job_id = re.match(r"[\w-]+", job).group(0)
                for weakened in (job.replace(check, "true"),
                                 job.replace(check, "# " + check),
                                 re.sub(r"PROJECT: \$\{\{ inputs\.project-path[^}]*\}\}", "PROJECT: .", job)):
                    self.assertIn(f"job {job_id} uses inputs.project-path without the project path check",
                                  " ".join(vc.project_path_problems(text.replace(job, weakened))), f"{name} {job_id}")
        quality = (repo / ".github/workflows/quality.yml").read_text(encoding="utf-8")
        step = "      - name: Check the project path\n        id: project-path\n"
        self.assertIn(step, quality)
        bypasses = {
            "if: false": quality.replace(step, step + "        if: false\n"),
            "continue-on-error": quality.replace(step, step + "        continue-on-error: true\n"),
            "no id": quality.replace(step, "      - name: Check the project path\n"),
            "not first": quality.replace(step, "      - run: echo first\n" + step),
            "upload after a failed check": quality.replace(" && steps.project-path.outcome == 'success'", ""),
            "failure()": quality.replace("if: always() && steps.project-path.outcome == 'success'", "if: failure()"),
            "!success()": quality.replace("if: always() && steps.project-path.outcome == 'success'",
                                          "if: ${{ !success() }}"),
            "a block scalar": quality.replace("if: always() && steps.project-path.outcome == 'success'",
                                              "if: >-\n          always()"),
            "|| instead of &&": quality.replace("always() && steps.project-path", "always() || steps.project-path"),
            "success() == false": quality.replace("if: always() && steps.project-path.outcome == 'success'",
                                                  "if: success() == false"),
            "!(success())": quality.replace("if: always() && steps.project-path.outcome == 'success'",
                                            "if: ${{ !(success()) }}"),
            "ALWAYS()": quality.replace("if: always() && steps.project-path.outcome == 'success'", "if: ALWAYS()"),
            "!Success()": quality.replace("if: always() && steps.project-path.outcome == 'success'",
                                          "if: ${{ !Success() }}"),
            "${{ }} beside success()": quality.replace("if: always() && steps.project-path.outcome == 'success'",
                                                       "if: success() && ${{ always() }}"),
            "success() beside ${{ }}": quality.replace("if: always() && steps.project-path.outcome == 'success'",
                                                       "if: ${{ always() }} && success()"),
            "the check beside ${{ }}": quality.replace("if: always() && steps.project-path",
                                                       "if: ${{ always() }} && steps.project-path"),
            "two ${{ }} around success()": quality.replace(
                "if: always() && steps.project-path.outcome == 'success'",
                "if: ${{ github.event_name == 'push' }} && success() && ${{ always() }}"),
            "a stray }} after ${{ }}": quality.replace("if: always() && steps.project-path.outcome == 'success'",
                                                       "if: ${{ always() }} && success() }}"),
            "a stray }}": quality.replace("if: always() && steps.project-path.outcome == 'success'",
                                          "if: success() && always() }}"),
            "if: | keeps a newline": quality.replace("if: always() && steps.project-path.outcome == 'success'",
                                                     "if: |\n          ${{ success() && always() }}"),
            "if: > keeps a newline": quality.replace("if: always() && steps.project-path.outcome == 'success'",
                                                     "if: >\n          ${{ success() && always() }}"),
            "keys after a wider '- '": quality.replace(
                "      - uses: actions/upload-artifact@cf430e030ddbb5b0abf93d22962f4752f3646cd9 # v7.0.2\n"
                "        if: always() && steps.project-path.outcome == 'success'\n",
                "      -   uses: actions/upload-artifact@cf430e030ddbb5b0abf93d22962f4752f3646cd9 # v7.0.2\n"
                "          if: always()\n"),
            "Failure() in a term": quality.replace("if: always() && steps.project-path.outcome == 'success'",
                                                   "if: Failure() && github.event_name == 'push'"),
        }
        for what, text in bypasses.items():
            self.assertNotEqual(quality, text, what)
            self.assertIn("job verify", " ".join(vc.project_path_problems(text)), what)
        for spelled in ("if: >-\n          always() &&\n          steps.project-path.outcome == 'success'",
                        "if: ${{ always() && steps.project-path.outcome == 'success' }}",
                        # Requiring success() at the top level keeps the implicit guard.
                        "if: success() && github.event_name == 'push'", "if: ${{ SUCCESS() }}",
                        "if: success ( ) && github.event_name == 'push'",
                        "if: >-\n          ${{ always() && steps.project-path.outcome == 'success' }}",
                        "if: github.event_name == 'push'"):
            self.assertEqual([], vc.project_path_problems(
                quality.replace("if: always() && steps.project-path.outcome == 'success'", spelled)), spelled)
        self.assertEqual("always() && x", vc.step_condition("uses: a\n        if: >-\n          always() &&\n          x\n        with:\n          p: 1\n"))
        self.assertEqual(["always()", "a == 'x || y'", "(b || c)"], vc.top_level_terms("${{ always() && a == 'x || y' && (b || c) }}"))
        self.assertEqual([], vc.top_level_terms("always() || (a && b)"))
        # One ${{ }} around the whole value: no second ${{ or }} inside it, even in a string literal.
        for mixed in ("${{ a }} && ${{ b }}", "${{ a }} && b }}", "${{ a ${{ b }}", "${{ contains(x, '${{') }}"):
            self.assertIsNone(vc.WHOLE_EXPRESSION.fullmatch(mixed), mixed)
        self.assertEqual("always() && x", vc.step_condition(
            "  uses: a\n          if: >-\n            always() &&\n            x\n          with:\n            p: 1\n"))
        self.assertEqual("${{ x }}\n", vc.step_condition("uses: a\n        if: |\n          ${{ x }}\n"))
        self.assertEqual("${{ x }}", vc.step_condition("uses: a\n        if: |-\n          ${{ x }}\n"))
        self.assertIsNone(vc.STATUS_FUNCTION.search("hassuccess() && notalways ()"), "only whole function names")
        self.assertEqual("", vc.step_condition("uses: a\n        with:\n          if: always()\n"))
        self.assertEqual("always()", vc.step_condition("  uses: a\n          if: always()\n          with:\n            p: 1\n"))
        self.assertEqual("", vc.step_condition("  uses: a\n          with:\n            if: always()\n"))
        # Every spelling of the input counts as reading it.
        plain = "name: X\non:\n  workflow_call:\njobs:\n  x:\n    runs-on: ubuntu-latest\n    steps:\n      - run: echo %s\n"
        for spelling in ("${{ inputs.project-path }}", "${{ inputs['project-path'] }}", '${{ INPUTS["project-path"] }}',
                         "${{ Inputs.Project-Path }}", "${{ inputs . project-path }}"):
            self.assertIn("job x uses inputs.project-path without the project path check",
                          " ".join(vc.project_path_problems(plain % spelling)), spelling)
        self.assertEqual([], vc.project_path_problems(plain % "${{ inputs.project-paths }}"))
        out = self.run_main({".github/workflows/quality.yml": quality.replace(check, "true"),
                             ".github/workflows/ci.yml": FIXTURE_CI.replace("./.github/workflows/build.yml",
                                                                             "./.github/workflows/quality.yml")})
        self.assertIn("quality.yml: job verify uses inputs.project-path without the project path check", out)

    def test_main_requires_fallbacks_in_scheduled_workflows(self):
        repo = Path(__file__).resolve().parents[1]
        security = (repo / ".github/workflows/security.yml").read_text(encoding="utf-8")
        bare = security.replace("${{ inputs.project-path || 'java-spring-boot' }}", "${{ inputs.project-path }}", 1)
        ci = FIXTURE_CI.replace("./.github/workflows/build.yml", "./.github/workflows/security.yml")
        self.assertIn("security.yml: uses inputs.project-path without a fallback",
                      self.run_main({".github/workflows/security.yml": bare, ".github/workflows/ci.yml": ci}))
        self.assertNotIn("without a fallback",
                         self.run_main({".github/workflows/security.yml": security, ".github/workflows/ci.yml": ci}))

    def test_every_pinned_platform_workflow_is_code_owned(self):
        repo = Path(__file__).resolve().parents[1]
        for path in sorted({path for path, _ in vc.PLATFORM_JOB_SHA256}):
            out = self.run_main({path: (repo / path).read_text(encoding="utf-8"), ".github/CODEOWNERS": "/docs/ @o\n"})
            self.assertIn(f"{path} pins or holds the model key but is not owned", out)
            owned = self.run_main({path: (repo / path).read_text(encoding="utf-8"), ".github/CODEOWNERS": "/.github/ @o\n"})
            self.assertNotIn(f"{path} pins or holds the model key but is not owned", owned)

    def test_only_the_two_known_checkouts_may_name_this_repository(self):
        repo = Path(__file__).resolve().parents[1]
        report = (repo / ".github/workflows/report.yml").read_text(encoding="utf-8")
        fw = vc.FRAMEWORK_REPOSITORY
        head = "name: X\non:\n  workflow_call:\npermissions:\n  contents: read\njobs:\n  x:\n    runs-on: ubuntu-latest\n    steps:\n"
        only_repository = head + f"      - uses: actions/checkout@x\n        with:\n          repository: {fw}\n"
        only_sha = head + "      - uses: actions/checkout@x\n        with:\n          ref: ${{ job.workflow_sha }}\n"
        for text in (only_repository, only_sha):
            self.assertIn("checks out this repository or job.workflow_* into the workspace",
                          " ".join(vc.harness_problems(text)))
        moved = report.replace("          sparse-checkout: java-spring-boot/tools/review\n",
                               "          sparse-checkout: java-spring-boot/tools/review\n          path: x\n", 1)
        self.assertNotEqual(report, moved)
        self.assertIn("checks out this repository or job.workflow_* into x", " ".join(vc.harness_problems(moved)))
        for line in vc.REPORT_CHECKOUT:
            self.assertIn(line + "\n", report, line)
            dropped = report.replace(line + "\n", "", 1)
            self.assertIn("only the harness/ checkout and the report's may", " ".join(vc.harness_problems(dropped)), line)

    def test_uncached_verdict_jobs_install_maven_with_retries_first(self):
        repo = Path(__file__).resolve().parents[1]
        fetch = "run: tools/fetch-maven.sh"
        for name in ("codeql.yml", "security.yml"):
            shipped = (repo / ".github/workflows" / name).read_text(encoding="utf-8")
            job = next(j for j in vc.workflow_jobs(shipped) if any(m in j for m in vc.VERDICT_MARKERS))
            self.assertEqual([], vc.maven_fetch_problems(job), name)
            for weakened in (job.replace(fetch, "run: echo skipped"),
                             job.replace(fetch, "run: echo tools/fetch-maven.sh"),
                             job.replace(fetch, "run: tools/fetch-maven.sh || true"),
                             job.replace(fetch, fetch + "\n        continue-on-error: true"),
                             job.replace(fetch, fetch + "\n        if: false"),
                             job.replace("- name: Download Maven", "- if: false\n        name: Download Maven")):
                self.assertIn("runs mvnw without a cache", " ".join(vc.maven_fetch_problems(weakened)), name)
        steps = "analyze:\n    steps:\n%s      - uses: github/codeql-action/analyze@x\n"
        for weakened in ("      - run: ./mvnw -B -q compile\n      - run: tools/fetch-maven.sh\n",
                         "      # - run: tools/fetch-maven.sh\n      - run: ./mvnw -B -q compile\n",
                         "      - run: |\n          ./mvnw -B -q compile\n          tools/fetch-maven.sh\n"):
            self.assertIn("runs mvnw without a cache", " ".join(vc.maven_fetch_problems(steps % weakened)))
        self.assertEqual([], vc.maven_fetch_problems(
            steps % "      - run: tools/fetch-maven.sh\n      - run: ./mvnw -B -q compile\n"))
        checkout = FIXTURE_BUILD.replace("      - run: echo build\n", "      - run: ./mvnw -B -q compile\n"
                                         "      - uses: github/codeql-action/analyze@" + "0" * 40 + "\n")
        self.assertIn("job compile runs mvnw without a cache",
                      self.run_main({".github/workflows/build.yml": checkout}))

    def test_review_script_installs_maven_with_retries_before_building(self):
        shipped = (Path(__file__).resolve().parents[1] / "java-spring-boot/tools/review/review.sh").read_text(encoding="utf-8")
        self.assertEqual([], vc.review_script_problems(shipped))
        fetch = "  tools/fetch-maven.sh\n"
        build = next(line for line in shipped.splitlines(keepends=True) if "./mvnw" in line)
        for weakened in (shipped.replace(fetch, ""),
                         shipped.replace(fetch, "  # tools/fetch-maven.sh\n"),
                         shipped.replace(fetch, "").replace(build, build + fetch),
                         shipped.replace(fetch, "  tools/fetch-maven.sh || true\n"),
                         shipped.replace(fetch, "  if false; then\n  tools/fetch-maven.sh\n  fi\n"),
                         shipped.replace(fetch, "  echo tools/fetch-maven.sh\n")):
            self.assertIn("runs mvnw without", " ".join(vc.review_script_problems(weakened)))
        out = self.run_main({"java-spring-boot/tools/review/review.sh": "#!/bin/bash\n./mvnw -B -q test-compile\n"})
        self.assertIn("review.sh: runs mvnw without tools/fetch-maven.sh", out)

    def test_required_check_naming_a_reusable_caller(self):
        self.assertIn("required check 'Build' matches no job", self.run_main({}, ruleset_check="Build"))


class Triggers(unittest.TestCase):
    def test_reads_events_from_the_on_block(self):
        text = "name: X\non:\n  # comment\n  workflow_call:\n  schedule:\n    - cron: '1 2 * * *'\npermissions:\n  contents: read\n"
        self.assertEqual({"workflow_call", "schedule"}, vc.triggers(text))

    def test_inline_forms_are_not_block_mappings(self):
        for text in ("on: pull_request\njobs:\n", "on: [push, pull_request]\njobs:\n"):
            with self.subTest(text=text):
                self.assertIsNone(vc.triggers(text))

    def test_pull_request_with_types(self):
        text = "on:\n  push:\n    branches: [main]\n  pull_request:\n    types: [opened, labeled]\njobs:\n"
        self.assertEqual({"push", "pull_request"}, vc.triggers(text))


class CommittedBuildOutput(unittest.TestCase):
    @unittest.skipUnless(shutil.which("git"), "git not installed")
    def test_tracked_target_files_are_reported(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            planted = root / "java-spring-boot/target/test-classes/x/ReviewCli.class"
            planted.parent.mkdir(parents=True)
            planted.write_bytes(b"\xca\xfe")
            (root / "java-spring-boot/pom.xml").write_text("<project/>")
            (root / "pom.xml").write_text("<project/>")
            (root / "src/main/java/target").mkdir(parents=True)  # a package named target is fine
            (root / "src/main/java/target/Ok.java").write_text("class Ok {}")
            subprocess.run(["git", "init", "-q", str(root)], check=True)
            subprocess.run(["git", "-C", str(root), "add", "-f", "."], check=True)
            problems = vc.committed_build_output(root)
            self.assertEqual(1, len(problems))
            self.assertIn("java-spring-boot/target/test-classes/x/ReviewCli.class", problems[0])


class Repository(unittest.TestCase):
    def test_repository_is_consistent(self):
        self.assertEqual(0, vc.main())


if __name__ == "__main__":
    unittest.main()

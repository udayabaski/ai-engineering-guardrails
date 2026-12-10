"""The generator refuses a --platform pin it cannot stand behind, before it creates anything.

The pin checks run against a throwaway repository with its own history (commits from before the
platform workflows, before platform mode, on main, and after main), so they never depend on how
deep this repository is cloned. The happy path (a platform-mode project that passes its own gate)
is generated and verified by the Compatibility job in .github/workflows/java-spring-boot.yml.
Run: python3 -m unittest discover -s scripts -p 'test_*.py'
"""
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
FRAMEWORK_URL = "https://github.com/udayabaski/ai-engineering-guardrails.git"


def run(cwd: Path, *args: str) -> subprocess.CompletedProcess:
    return subprocess.run(list(args), cwd=cwd, capture_output=True, text=True, timeout=120)


class PlatformPinRefusals(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        root = Path(cls.tmp.name) / "framework"
        (root / "scripts").mkdir(parents=True)
        shutil.copy(REPO / "scripts/new-java-project.sh", root / "scripts")
        (root / "java-spring-boot").mkdir()
        (root / "java-spring-boot/README.md").write_text("blueprint\n")
        git = ["git", "-c", "user.name=t", "-c", "user.email=t@example.invalid"]

        def commit(message: str) -> str:
            run(root, *git, "add", "-A")
            run(root, *git, "commit", "-qm", message)
            return run(root, "git", "rev-parse", "HEAD").stdout.strip()

        run(root, "git", "init", "-q", "-b", "main")
        workflows = root / ".github/workflows"
        workflows.mkdir(parents=True)
        for name in ("quality", "security", "codeql", "review"):
            (workflows / f"{name}.yml").write_text("name: x\n")
        cls.before_workflows = commit("four of the five platform workflows")
        (workflows / "report.yml").write_text("name: x\n")
        cls.before_platform_mode = commit("the platform workflows, no platform mode")
        caller = root / "java-spring-boot/src/test/java/example/guardrails/PlatformCaller.java"
        caller.parent.mkdir(parents=True)
        caller.write_text("class PlatformCaller {}\n")
        shutil.copytree(REPO / "scripts/platform", root / "scripts/platform")
        cls.on_main = commit("platform mode")
        (root / "later.txt").write_text("x\n")
        cls.after_main = commit("not on main yet")
        run(root, "git", "remote", "add", "origin", FRAMEWORK_URL)
        run(root, "git", "update-ref", "refs/remotes/origin/main", cls.on_main)
        cls.root = root

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def generate(self, *args: str) -> "tuple[int, str, bool]":
        target = Path(self.tmp.name) / "svc"
        shutil.rmtree(target, ignore_errors=True)
        result = run(self.root, "bash", "scripts/new-java-project.sh", "--group", "com.acme", "--artifact", "svc",
                     "--dir", str(target), "--no-git", *args)
        created = target.exists()
        shutil.rmtree(target, ignore_errors=True)
        return result.returncode, result.stdout + result.stderr, created

    def assertRefused(self, message: str, *args: str) -> None:
        code, out, created = self.generate(*args)
        self.assertNotEqual(0, code, out)
        self.assertIn(message, out)
        self.assertFalse(created, "nothing is created for a refused pin")

    def assertAccepted(self, *args: str) -> None:
        # The pin checks pass and generation starts (the throwaway blueprint then cannot build).
        code, out, _ = self.generate(*args)
        self.assertIn("Creating svc", out)

    def test_only_a_full_lowercase_commit_sha(self):
        sha = self.on_main
        for ref in ("main", "v0.1.0", sha[:12], sha[:39], sha + "0", sha.upper(), ""):
            with self.subTest(ref=ref):
                self.assertRefused("--platform must be a full 40-character commit SHA", "--platform", ref)

    def test_not_for_the_essential_profile(self):
        self.assertRefused("--platform needs --profile standard or enterprise", "--platform", self.on_main,
                           "--profile", "essential")

    def test_a_commit_this_repository_has(self):
        self.assertRefused("is not a commit in this repository", "--platform", "0" * 40)

    def test_not_before_the_platform_workflows(self):
        self.assertRefused("predates the platform workflows", "--platform", self.before_workflows)

    def test_not_before_platform_mode(self):
        self.assertRefused("predates platform mode", "--platform", self.before_platform_mode)

    def test_only_a_commit_on_this_repositorys_main(self):
        self.assertAccepted("--platform", self.on_main)
        self.assertRefused("is not on origin/main", "--platform", self.after_main)
        self.assertAccepted("--platform", self.after_main, "--allow-unreleased-platform")

    def test_origin_must_be_this_repository(self):
        try:
            for url in ("https://github.com/someone/ai-engineering-guardrails.git",
                        "https://github.com/udayabaski/ai-engineering-guardrails-fork.git",
                        "https://example.com/udayabaski/ai-engineering-guardrails.git"):
                run(self.root, "git", "remote", "set-url", "origin", url)
                with self.subTest(url=url):
                    self.assertRefused("origin is not github.com/udayabaski/ai-engineering-guardrails",
                                       "--platform", self.on_main)
            for url in ("git@github.com:udayabaski/ai-engineering-guardrails.git",
                        "https://github.com/udayabaski/ai-engineering-guardrails"):
                run(self.root, "git", "remote", "set-url", "origin", url)
                with self.subTest(url=url):
                    self.assertAccepted("--platform", self.on_main)
        finally:
            run(self.root, "git", "remote", "set-url", "origin", FRAMEWORK_URL)

    def test_cannot_check_without_origin_main(self):
        run(self.root, "git", "update-ref", "-d", "refs/remotes/origin/main")
        try:
            self.assertRefused("origin/main does not resolve", "--platform", self.on_main)
        finally:
            run(self.root, "git", "update-ref", "refs/remotes/origin/main", self.on_main)


class GeneratedReadme(unittest.TestCase):
    def test_names_the_java_version_asked_for(self):
        with tempfile.TemporaryDirectory() as tmp:
            for java in ("21", "25"):
                target = Path(tmp) / f"svc{java}"
                result = run(REPO, "bash", "scripts/new-java-project.sh", "--group", "com.acme", "--artifact", "svc",
                             "--dir", str(target), "--profile", "essential", "--java", java, "--no-git")
                self.assertEqual(0, result.returncode, result.stdout + result.stderr)
                readme = (target / "README.md").read_text(encoding="utf-8")
                with self.subTest(java=java):
                    self.assertIn(f"Java {java} / Spring Boot service", readme)
                    self.assertIn(f"Requires JDK {java}.", readme)


if __name__ == "__main__":
    unittest.main()

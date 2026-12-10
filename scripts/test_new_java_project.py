"""The generator refuses a --platform pin it cannot stand behind, before it creates anything.

The happy path (a platform-mode project that passes its own gate) is generated and verified by the
Compatibility job in .github/workflows/java-spring-boot.yml; these are the refusals.
Run: python3 -m unittest discover -s scripts -p 'test_*.py'
"""
import subprocess
import tempfile
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
GENERATOR = REPO / "scripts/new-java-project.sh"
# Merge commits on main: one from before the platform workflows (#40) and one from before platform
# mode (#41). A shallow clone may not have them; those cases are skipped there.
BEFORE_WORKFLOWS = "34fe075d23bd39d1b40933f156cfeddb648dfe4c"
BEFORE_PLATFORM_MODE = "cd5435e49cb8f7f466f0c5b13135c8736e56c0f8"


def git(*args: str) -> subprocess.CompletedProcess:
    return subprocess.run(["git", "-C", str(REPO), *args], capture_output=True, text=True)


def has_commit(sha: str) -> bool:
    return git("cat-file", "-e", f"{sha}^{{commit}}").returncode == 0


class PlatformPinRefusals(unittest.TestCase):
    def generate(self, *args: str) -> "tuple[int, str, bool]":
        with tempfile.TemporaryDirectory() as tmp:
            target = Path(tmp) / "svc"
            result = subprocess.run(
                ["bash", str(GENERATOR), "--group", "com.acme", "--artifact", "svc", "--dir", str(target),
                 "--no-git", *args],
                capture_output=True, text=True, timeout=120)
            return result.returncode, result.stderr, target.exists()

    def assertRefused(self, message: str, *args: str) -> None:
        code, err, created = self.generate(*args)
        self.assertNotEqual(0, code, err)
        self.assertIn(message, err)
        self.assertFalse(created, "nothing is created for a refused pin")

    def test_only_a_full_lowercase_commit_sha(self):
        head = git("rev-parse", "HEAD").stdout.strip()
        for ref in ("main", "v0.1.0", head[:12], head[:39], head + "0", head.upper(), ""):
            with self.subTest(ref=ref):
                self.assertRefused("--platform must be a full 40-character commit SHA", "--platform", ref,
                                   "--profile", "standard")

    def test_not_for_the_essential_profile(self):
        head = git("rev-parse", "HEAD").stdout.strip()
        self.assertRefused("--platform needs --profile standard or enterprise", "--platform", head,
                           "--profile", "essential")

    def test_a_commit_this_repository_has(self):
        self.assertRefused("is not a commit in this repository", "--platform", "0" * 40)

    @unittest.skipUnless(has_commit(BEFORE_WORKFLOWS), "history not fetched")
    def test_not_before_the_platform_workflows(self):
        self.assertRefused("predates the platform workflows", "--platform", BEFORE_WORKFLOWS)

    @unittest.skipUnless(has_commit(BEFORE_PLATFORM_MODE), "history not fetched")
    def test_not_before_platform_mode(self):
        self.assertRefused("predates platform mode", "--platform", BEFORE_PLATFORM_MODE)

    def test_a_commit_not_on_main_needs_the_explicit_opt_out(self):
        head = git("rev-parse", "HEAD").stdout.strip()
        main = git("rev-parse", "--verify", "-q", "origin/main")
        if main.returncode != 0:
            self.assertRefused("cannot check that", "--platform", head)
        elif git("merge-base", "--is-ancestor", head, "origin/main").returncode != 0:
            self.assertRefused("is not on origin/main", "--platform", head)
        else:
            self.skipTest("HEAD is on origin/main")


if __name__ == "__main__":
    unittest.main()

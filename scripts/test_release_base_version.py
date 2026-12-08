#!/usr/bin/env python3
"""Regression tests for the version step of scripts/check_local.sh."""
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().with_name("release_base_version.sh")

# Stands in for `gh pr view --json author -q .author.login`.
FAKE_GH = """#!/bin/sh
if [ -z "$FAKE_PR_AUTHOR" ]; then
  echo "no pull requests found" >&2
  exit 1
fi
echo "$FAKE_PR_AUTHOR"
"""


class ReleaseBaseVersionTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        tmp = Path(self.tmp.name)
        bin_dir = tmp / "bin"
        bin_dir.mkdir()
        gh = bin_dir / "gh"
        gh.write_text(FAKE_GH)
        gh.chmod(0o755)
        self.env = {
            **os.environ,
            "PATH": f"{bin_dir}{os.pathsep}{os.environ['PATH']}",
            "GIT_CONFIG_GLOBAL": os.devnull,
            "GIT_CONFIG_NOSYSTEM": "1",
            "GIT_AUTHOR_NAME": "Test",
            "GIT_AUTHOR_EMAIL": "test@example.com",
            "GIT_COMMITTER_NAME": "Test",
            "GIT_COMMITTER_EMAIL": "test@example.com",
        }
        self.repo = tmp / "repo"
        self.git(tmp, "init", "-q", "--bare", "-b", "main", "origin.git")
        self.git(tmp, "init", "-q", "-b", "main", "repo")
        self.git(self.repo, "remote", "add", "origin", str(tmp / "origin.git"))
        self.commit("1.0.0")
        self.git(self.repo, "push", "-q", "origin", "main")
        self.git(self.repo, "checkout", "-q", "-b", "update")
        self.commit("1.0.1")

    def git(self, cwd, *args):
        subprocess.run(["git", *args], cwd=cwd, env=self.env, check=True)

    def commit(self, version):
        (self.repo / "VERSION").write_text(f"{version}\n")
        self.git(self.repo, "add", "VERSION")
        self.git(self.repo, "commit", "-q", "-m", version)

    def run_script(self, author=""):
        env = {**self.env, "FAKE_PR_AUTHOR": author}
        result = subprocess.run(
            ["bash", str(SCRIPT)], cwd=self.repo, env=env, capture_output=True, text=True, check=True
        )
        return result.stdout.strip(), result.stderr

    def test_branch_without_pull_request_requires_increase(self):
        self.assertEqual(self.run_script()[0], "1.0.0")

    def test_maintainer_pull_request_requires_increase(self):
        self.assertEqual(self.run_script("maintainer")[0], "1.0.0")

    def test_dependabot_pull_request_skips_increase(self):
        for author in ("app/dependabot", "dependabot[bot]"):
            with self.subTest(author=author):
                base, message = self.run_script(author)
                self.assertEqual(base, "")
                self.assertIn("Dependabot pull request", message)

    def test_commit_on_main_skips_increase(self):
        self.git(self.repo, "checkout", "-q", "main")
        self.assertEqual(self.run_script()[0], "")


if __name__ == "__main__":
    unittest.main()

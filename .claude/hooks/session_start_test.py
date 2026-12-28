"""Tests of session-start.sh. Run: python3 .claude/hooks/session_start_test.py"""

import json
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

HOOK = Path(__file__).resolve().with_name("session-start.sh").as_posix()


def commit(repo, subject):
    subprocess.run(
        ["git", "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "--allow-empty", "-m", subject],
        cwd=repo, check=True, capture_output=True,
    )


def run_hook(test, repo):
    """The context that the hook adds to a session in this repository."""
    result = subprocess.run(
        [shutil.which("bash"), HOOK], check=False, cwd=repo, capture_output=True, encoding="utf-8",
        env=dict(os.environ, PYTHONIOENCODING="cp1252"),
    )
    test.assertEqual(0, result.returncode, result.stderr)
    return json.loads(result.stdout)["hookSpecificOutput"]["additionalContext"]


class SessionStartTest(unittest.TestCase):
    def test_the_last_commits_are_a_list(self):
        with tempfile.TemporaryDirectory() as repo:
            subjects = ["first", "Návěst & \\n stays"]
            subprocess.run(["git", "init", "-q", repo], check=True, capture_output=True)
            for subject in subjects:
                commit(repo, subject)
            context = run_hook(self, repo)
        commits = context.split("**Last 5 commits:**\n")[1].split("\n\n")[0].splitlines()
        self.assertEqual(subjects[::-1], [line.split(" ", 2)[2] for line in commits])
        self.assertTrue(all(line.startswith("- ") for line in commits), commits)

    def test_a_changed_file_with_a_name_that_is_not_ascii_is_counted(self):
        with tempfile.TemporaryDirectory() as repo:
            subprocess.run(["git", "init", "-q", repo], check=True, capture_output=True)
            # The hook compares HEAD with HEAD~5, so six commits are the least.
            for number in range(5):
                commit(repo, f"c{number}")
            Path(repo, "core").mkdir()
            for name in ("Plain.kt", "Návěst.kt"):
                Path(repo, "core", name).write_text("x", encoding="utf-8")
            subprocess.run(["git", "add", "core"], cwd=repo, check=True, capture_output=True)
            commit(repo, "files")
            context = run_hook(self, repo)
        self.assertIn("- :core -- 2 files (core/Návěst.kt,core/Plain.kt)", context)


if __name__ == "__main__":
    unittest.main()

"""Tests of session-start.sh. Run: python3 .claude/hooks/session_start_test.py"""

import json
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

HOOK = Path(__file__).resolve().with_name("session-start.sh").as_posix()


class SessionStartTest(unittest.TestCase):
    def test_the_last_commits_are_a_list(self):
        with tempfile.TemporaryDirectory() as repo:
            subjects = ["first", "Návěst & \\n stays"]
            subprocess.run(["git", "init", "-q", repo], check=True, capture_output=True)
            for subject in subjects:
                subprocess.run(
                    ["git", "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "--allow-empty",
                     "-m", subject],
                    cwd=repo, check=True, capture_output=True,
                )
            result = subprocess.run(
                [shutil.which("bash"), HOOK], check=False, cwd=repo, capture_output=True, encoding="utf-8",
                env=dict(os.environ, PYTHONIOENCODING="cp1252"),
            )
        self.assertEqual(0, result.returncode, result.stderr)
        context = json.loads(result.stdout)["hookSpecificOutput"]["additionalContext"]
        commits = context.split("**Last 5 commits:**\n")[1].split("\n\n")[0].splitlines()
        self.assertEqual(subjects[::-1], [line.split(" ", 2)[2] for line in commits])
        self.assertTrue(all(line.startswith("- ") for line in commits), commits)


if __name__ == "__main__":
    unittest.main()

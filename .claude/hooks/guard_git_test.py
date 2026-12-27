#!/usr/bin/env python3
"""Tests of guard_git.py. Run: python3 .claude/hooks/guard_git_test.py

Each case feeds one Bash tool call to the guard in a throwaway git repository and checks the exit code:
2 = blocked, 0 = allowed.
"""

import json
import os
import subprocess
import sys
import tempfile
import unittest

GUARD = os.path.join(os.path.dirname(os.path.abspath(__file__)), "guard_git.py")


def sh(args, cwd):
    subprocess.run(args, cwd=cwd, check=True, capture_output=True, text=True)


class GuardTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        cls.repo = os.path.join(cls.tmp.name, "repo")
        cls.other = os.path.join(cls.tmp.name, "other")
        for path in (cls.repo, cls.other):
            os.makedirs(path)
            sh(["git", "init", "-q", "-b", "develop"], path)
            sh(["git", "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "--allow-empty", "-m", "base"], path)
        sh(["git", "checkout", "-q", "-b", "feature"], cls.repo)
        sh(["git", "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "--allow-empty", "-m", "work"], cls.repo)
        sh(["git", "branch", "passed"], cls.repo)
        sh(["git", "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "--allow-empty", "-m", "more"], cls.repo)
        sh(["git", "tag", "v1"], cls.repo)
        passed = subprocess.run(
            ["git", "rev-parse", "passed"], cwd=cls.repo, check=True, capture_output=True, text=True
        ).stdout.strip()
        stamps = os.path.join(cls.repo, ".git", "gate-stamps")
        os.makedirs(stamps)
        with open(os.path.join(stamps, passed), "w", encoding="utf-8") as handle:
            handle.write("mode=full\n")
        cls.query = os.path.join(cls.repo, "close.graphql")
        with open(cls.query, "w", encoding="utf-8") as handle:
            handle.write("mutation { closeIssue(input: {issueId: \"x\"}) { issue { id } } }\n")

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def code(self, command, cwd=None):
        call = {"tool_name": "Bash", "tool_input": {"command": command}, "cwd": cwd or self.repo}
        env = dict(os.environ, CLAUDE_PROJECT_DIR=self.repo)
        result = subprocess.run(
            [sys.executable, GUARD], input=json.dumps(call), capture_output=True, text=True, env=env
        )
        if result.returncode == 2:
            self.assertIn("Blocked by", result.stderr)
        return result.returncode

    def assert_blocked(self, command, cwd=None):
        self.assertEqual(2, self.code(command, cwd), command)

    def assert_allowed(self, command, cwd=None):
        self.assertEqual(0, self.code(command, cwd), command)

    def test_push_needs_a_gate_pass(self):
        self.assert_blocked("git push")
        self.assert_blocked("git push origin feature")
        self.assert_blocked("git push -u origin feature")
        self.assert_blocked("rtk git push origin feature")
        self.assert_blocked("git push origin HEAD")
        self.assert_blocked("git push origin HEAD:refs/heads/feature")
        self.assert_blocked(f"git -C {self.repo} push origin feature", cwd=self.other)
        self.assert_blocked(f"cd {self.repo} && git push origin feature", cwd=self.other)
        self.assert_blocked("echo start; git push origin feature 2>&1 | tail -3")
        self.assert_blocked("JAVA_HOME=/x git push origin feature")
        self.assert_blocked("bash -c 'git push origin feature'")
        self.assert_blocked("git push origin no-such-branch")

    def test_push_with_a_gate_pass(self):
        self.assert_allowed("git push origin passed")
        self.assert_allowed("git push -u origin passed")
        self.assert_allowed("git push --force-with-lease origin passed")
        self.assert_allowed("rtk git push origin passed:refs/heads/passed")
        self.assert_allowed("git push --dry-run origin feature")
        self.assert_allowed("git push origin v1")
        self.assert_allowed("git push origin --tags")

    def test_protected_branches_and_force(self):
        self.assert_blocked("git push origin develop")
        self.assert_blocked("git push origin passed:develop")
        self.assert_blocked("git push origin passed:refs/heads/main")
        self.assert_blocked("git push --force origin passed")
        self.assert_blocked("git push -f origin passed")
        self.assert_blocked("git push origin +passed")
        self.assert_blocked("git push origin --delete passed")
        self.assert_blocked("git push origin :passed")
        self.assert_blocked("git push --all origin")

    def test_other_repositories_are_not_checked(self):
        self.assert_allowed("git push origin develop", cwd=self.other)
        self.assert_allowed(f"cd {self.other} && git push --force", cwd=self.repo)

    def test_merge_and_close_are_owner_only(self):
        self.assert_blocked("gh pr merge 1 --squash")
        self.assert_blocked("rtk gh pr merge 1")
        self.assert_blocked("gh -R owner/repo pr merge 1")
        self.assert_blocked("gh pr close 1")
        self.assert_blocked("gh issue close 1 --comment done")
        self.assert_blocked("gh stack merge")
        self.assert_blocked("gh api -X PUT repos/o/r/pulls/1/merge")
        self.assert_blocked("gh api --method PUT repos/o/r/pulls/1/merge-async -f merge_method=squash")
        self.assert_blocked("gh api -X PATCH repos/o/r/issues/1 -f state=closed")
        self.assert_blocked("gh api -X DELETE repos/o/r/git/refs/heads/x")
        self.assert_blocked("gh api graphql -f query='mutation { closeIssue(input: {issueId: \"x\"}) { issue { id } } }'")
        self.assert_blocked(f"gh api graphql -F query=@{self.query}")
        self.assert_blocked("gh api graphql -F query=@- <<'EOF'\nmutation { mergePullRequest(input: {}) { clientMutationId } }\nEOF")

    def test_reading_stays_allowed(self):
        self.assert_allowed("gh pr view 1 --json state")
        self.assert_allowed("gh pr list --search 'merge in:title'")
        self.assert_allowed("gh api repos/o/r/pulls/1/merge")
        self.assert_allowed("gh api graphql -f query='query { viewer { login } }'")
        self.assert_allowed("gh api -X PATCH repos/o/r/issues/1 -f title='closed loop'")
        self.assert_allowed("gh issue comment 1 --body 'ready for gh pr merge by the owner'")
        self.assert_allowed("git commit -m 'explain git push --force and gh pr close'")
        self.assert_allowed("cat > note.txt <<'EOF'\ngit push origin develop\nit's done\nEOF")
        self.assert_allowed("git log --oneline -5 && git status")

    def test_pull_requests_stay_drafts(self):
        self.assert_blocked("gh pr create --title t --body b")
        self.assert_allowed("gh pr create --draft --title t --body b")
        self.assert_blocked("gh pr ready 1")
        self.assert_allowed("gh pr ready 1 --undo")
        self.assert_blocked("gh stack submit --auto --open")
        self.assert_blocked("gh stack sync")

    def test_gradle_is_not_killed_by_pattern(self):
        self.assert_blocked("pkill -f gradle")
        self.assert_blocked("killall -9 GradleDaemon")
        self.assert_allowed("kill 12345")
        self.assert_allowed("pkill -f ollama")


if __name__ == "__main__":
    unittest.main()

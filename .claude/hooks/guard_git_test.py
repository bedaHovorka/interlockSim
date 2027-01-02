#!/usr/bin/env python3
"""Tests of guard_git.py. Run: python3 .claude/hooks/guard_git_test.py

Each case feeds one Bash tool call to the guard in a throwaway git repository and checks the exit code:
2 = blocked, 0 = allowed.
"""

import io
import json
import os
import posixpath
import re
import shlex
import shutil
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock

sys.dont_write_bytecode = True
import guard_git

GUARD = os.path.join(os.path.dirname(os.path.abspath(__file__)), "guard_git.py")
WRAPPER = Path(__file__).resolve().with_name("guard-git.sh")

# A stand-in for gh: `gh stack view --json` prints the file that a test wrote with stack().
FAKE_GH = """\
import sys
from pathlib import Path

if sys.argv[1:] != ["stack", "view", "--json"]:
    sys.exit(f"fake gh: unexpected {sys.argv[1:]}")
sys.stdout.buffer.write(Path(__file__).with_name("view.json").read_bytes())
"""

# Runs the guard with the stand-in in place of gh. A `#!` file named gh does not start from Python on
# Windows, and a real gh must never be called.
RUNNER = """\
import runpy
import subprocess
import sys

guard, fake = sys.argv[1:]
real_run = subprocess.run


def run(args, **options):
    if args[0] == "gh":
        args = [sys.executable, fake, *args[1:]]
    return real_run(args, **options)


subprocess.run = run
runpy.run_path(guard, run_name="__main__")
"""


def sh(args, cwd):
    return subprocess.run(args, cwd=cwd, check=True, capture_output=True, encoding="utf-8").stdout.strip()


class GuardTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        # Forward slashes in every path of a command (posixpath.join): Bash eats a backslash, and Python
        # on Windows reads both.
        cls.root = Path(cls.tmp.name).as_posix()
        cls.repo = posixpath.join(cls.root, "repo")
        cls.other = posixpath.join(cls.root, "other")
        for path in (cls.repo, cls.other):
            os.makedirs(path)
            sh(["git", "init", "-q", "-b", "develop"], path)
            sh(["git", "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "--allow-empty", "-m", "base"], path)
        sh(["git", "checkout", "-q", "-b", "feature"], cls.repo)
        sh(["git", "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "--allow-empty", "-m", "work"], cls.repo)
        sh(["git", "branch", "passed"], cls.repo)
        sh(["git", "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "--allow-empty", "-m", "more"], cls.repo)
        sh(["git", "tag", "v1"], cls.repo)
        passed = sh(["git", "rev-parse", "passed"], cls.repo)
        stamps = os.path.join(cls.repo, ".git", "gate-stamps")
        os.makedirs(stamps)
        with open(os.path.join(stamps, passed), "w", encoding="utf-8") as handle:
            handle.write("mode=full\n")
        cls.query = posixpath.join(cls.repo, "close.graphql")
        with open(cls.query, "w", encoding="utf-8") as handle:
            handle.write("mutation { closeIssue(input: {issueId: \"x\"}) { issue { id } } }\n")
        payloads = {
            "draft.json": '{"summary": "s", "description": "d"}',
            "published.json": '{"summary": "s", "state": "published"}',
            "closed.json": '{"summary": "s", "state": "clos\\u0065d"}',
            "text.json": "not JSON",
        }
        for name, text in payloads.items():
            Path(cls.repo, name).write_text(text, encoding="utf-8")
        tools = Path(cls.tmp.name, "tools")
        tools.mkdir()
        cls.view = tools / "view.json"
        cls.fake_gh = tools / "fake_gh.py"
        cls.fake_gh.write_text(FAKE_GH, encoding="utf-8")
        cls.runner = tools / "runner.py"
        cls.runner.write_text(RUNNER, encoding="utf-8")

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def code_of_input(self, raw, **variables):
        """The exit code of the guard for these bytes on stdin."""
        env = dict(os.environ, CLAUDE_PROJECT_DIR=self.repo, **variables)
        result = subprocess.run(
            [sys.executable, self.runner, GUARD, self.fake_gh], check=False, input=raw, capture_output=True, env=env
        )
        self.reason = result.stderr.decode("utf-8", errors="replace")
        self.assertNotIn("Traceback", self.reason)
        if result.returncode == 2:
            self.assertIn("Blocked by", self.reason)
        return result.returncode

    def code(self, command, cwd=None, **variables):
        call = {"tool_name": "Bash", "tool_input": {"command": command}, "cwd": cwd or self.repo}
        # As Claude Code sends it: UTF-8, not \u escapes.
        return self.code_of_input(json.dumps(call, ensure_ascii=False).encode("utf-8"), **variables)

    def stack(self, view):
        text = view if isinstance(view, str) else json.dumps(view, ensure_ascii=False)
        self.view.write_text(text, encoding="utf-8")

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

    def test_reading_and_drafting_an_advisory_is_allowed(self):
        collection = "repos/o/r/security-advisories"
        for path in (
            collection,
            f"/{collection}",
            f"{collection}?state=draft",
            f"{collection}/GHSA-x",
            f"/{collection}/GHSA-x?per_page=1",
            "'repos/{owner}/{repo}/security-advisories'",
            f"https://api.github.com/{collection}/GHSA-x",
            "orgs/o/security-advisories",
        ):
            self.assert_allowed(f"gh api {path}")
            self.assert_allowed(f"gh api -X GET {path}")
        self.assert_allowed(f'gh api "{collection}/$ID" --jq .state')
        for path in (
            collection,
            f"/{collection}",
            "'repos/{owner}/{repo}/security-advisories'",
            f"https://api.github.com/{collection}",
        ):
            self.assert_allowed(f"gh api {path} --input draft.json")
            self.assert_allowed(f"gh api -X POST {path} --input={self.repo}/draft.json")
        self.assert_allowed(f"gh api -X=GET {collection}/GHSA-x")

    def test_a_draft_advisory_needs_a_payload_file(self):
        collection = "repos/o/r/security-advisories"
        self.assert_blocked(f"gh api -X POST {collection} -f summary=a -f description=b")
        self.assertIn("--input <file>", self.reason)
        self.assert_blocked(f"gh api {collection} -F description=d")

    def test_a_payload_file_named_twice_is_explained(self):
        collection = "repos/o/r/security-advisories"
        self.assert_blocked(f"gh api {collection} --input draft.json && cat draft.json")
        self.assertIn("named more than once", self.reason)

    def test_a_half_written_advisory_path_with_a_variable_is_blocked(self):
        for word in ("$X", "${X}", "$(echo advisories)"):
            self.assert_blocked(f'X=advisories; gh api -X PATCH "repos/o/r/security-{word}/GHSA-x"')
        self.assert_allowed('gh api "repos/o/r/security-$X/GHSA-x"')
        self.assert_allowed('gh api -X POST "repos/o/security-tools/issues/$N/comments" -f body=b')

    def test_a_repository_option_does_not_hide_the_endpoint(self):
        for option in ("-R o/r", "--repo o/r"):
            self.assert_blocked(f"gh {option} api repos/o/r/pulls/1/merge -X PUT")
            self.assert_blocked(f"gh {option} api repos/o/r/git/refs/heads/develop -X DELETE")
            self.assert_blocked(f"gh api {option} repos/o/r/pulls/1/merge -X PUT")

    def test_an_advisory_is_published_and_closed_by_the_owner_only(self):
        collection = "repos/o/r/security-advisories"
        one = f"{collection}/GHSA-x"
        for path in (
            one,
            f"/{one}",
            f"{one}?a=1",
            "'repos/{owner}/{repo}/security-advisories/GHSA-x'",
            f"https://api.github.com/{one}",
            "repos/o/r/Security%2DAdvisories/GHSA-x",
            "repos/o/graphql/security-advisories/GHSA-x",
        ):
            for method in ("PATCH", "PUT", "DELETE"):
                self.assert_blocked(f"gh api -X {method} {path} -f summary=s")
            self.assertIn("only the owner publishes or closes", self.reason)
        for command in (
            f"gh api -XPATCH {one} -f state=published",
            f"gh api --method=PATCH {one} --input draft.json",
            f"gh api -iX PATCH {one} -f state=published",
            f"gh api -iXPATCH {one}",
            f"gh api -X PATCH {collection} --input draft.json",
            # POST anywhere but on the collection of one repository
            f"gh api -X POST {one}/cve",
            f"gh api {one}/forks --input draft.json",
            f"gh api {collection}/reports --input draft.json",
            "gh api orgs/o/security-advisories --input draft.json",
            f"gh api '{collection}?state=published' --input draft.json",
            # a payload that publishes or closes
            f"gh api {collection} --input published.json",
            f"gh api {collection} --input closed.json",
            f"gh api {collection} --input draft.json --input published.json",
            f"gh api {collection} --input draft.json -f state=published",
            f"gh api {collection} -f summary=s -f state=published",
            f"gh api {collection} -F state=closed",
            f"gh api {collection} --field=state=Published",
            f"gh api {collection} -fstate=published",
            f"gh api {collection} -f=state=published",
            # a payload that the guard cannot read
            f"gh api -X POST {collection}",
            f"gh api {collection} --input -",
            f"gh api {collection} --input - <<'EOF'\n{{\"summary\": \"s\"}}\nEOF",
            f"cat draft.json | gh api {collection} --input -",
            f"gh api {collection} --input /dev/stdin <<<'{{}}'",
            f"gh api {collection} --input gone.json",
            f"gh api {collection} --input text.json",
            f'gh api {collection} --input "$PAYLOAD"',
            f"gh api {collection} --input $(ls draft.json)",
            f"gh api {collection} --input <(cat draft.json)",
            f"cp published.json draft.json && gh api {collection} --input draft.json",
            f'gh api {collection} -f "$FIELD"',
            f'gh api {collection} -f state="$STATE"',
            f"gh api {collection} --input draft.json $FLAGS",
            'gh api "repos/o/$REPO/security-advisories" --input draft.json',
            # a method or an endpoint that the guard cannot read
            f'gh api -X "$M" {one}',
            f"gh api -X $(echo PATCH) {one}",
            f"gh api {one} $FLAGS",
            f"gh api $FLAGS {one}",
            f'EP={one}; gh api -X PATCH "$EP" -f state=published',
            'A=security-advisories; gh api -X PATCH "repos/o/r/$A/GHSA-x" -f state=published',
            f"bash -c 'gh api -X PATCH {one} -f state=published'",
            f"sh -c 'gh api -X PATCH {one} \"'",
        ):
            self.assert_blocked(command)

    def test_a_bundle_or_an_equals_sign_does_not_hide_the_method(self):
        self.assert_blocked("gh api -iX PUT repos/o/r/pulls/1/merge")
        self.assert_blocked("gh api -X=DELETE repos/o/r/git/refs/heads/x")

    def test_an_attached_field_with_an_h_is_not_read_as_help(self):
        self.assert_blocked("gh api -X PATCH repos/o/r/security-advisories/GHSA-x -fhtml=1")
        self.assert_blocked("gh api -X PUT repos/o/r/pulls/1/merge -fhtml=1")
        self.assert_allowed("gh api --help")

    def test_options_in_front_of_api_are_read(self):
        advisory = "repos/o/r/security-advisories/GHSA-x"
        for options in ("-X PATCH", "-XPATCH", "--method=PATCH", "-f state=published", "-R o/r -X DELETE"):
            self.assert_blocked(f"gh {options} api {advisory}")
        self.assert_blocked("gh -X PUT api repos/o/r/pulls/1/merge")
        self.assert_allowed(f"gh -X GET api {advisory}")
        self.assert_allowed("gh pr view api")
        self.assert_allowed("gh pr comment 1 --body api")

    def test_an_ansi_c_string_is_an_unreadable_word(self):
        one = "repos/o/r/security-advisories/GHSA-x"
        for endpoint in (f"$'{one}'", "repos/o/r/$'security-advisories'/GHSA-x", r"$'repos/o/r/security\x2dadvisories/x'"):
            self.assert_blocked(f"gh api -X PATCH {endpoint} -f state=published")
        self.assert_blocked(f"gh api {one} $'-XPATCH'")
        self.assert_allowed(f"gh api $'{one}'")

    def test_an_unreadable_ansi_c_endpoint_is_explained(self):
        self.assert_blocked("gh api -X PATCH $'repos/o/r/issues/1' -f title=t")
        self.assertIn("cannot read the endpoint", self.reason)
        self.assertIn("plain string", self.reason)
        self.assert_blocked("gh api -X PATCH repos/o/r/security-advisories/GHSA-x $'-i'")
        self.assertIn("only the owner publishes or closes", self.reason)

    def test_a_get_or_a_draft_with_words_that_bash_can_change_is_blocked(self):
        collection = "repos/o/r/security-advisories"
        one = f"{collection}/GHSA-x"
        for command in (
            f"EP='{one} -X PATCH -f state=published'; gh api $EP",
            f"gh api {collection}/$ID",
            f"H='a -X PATCH'; gh api {one} -H $H",
            f"gh api {one} --jq=$Q",
            f"gh api {one} --jq $(echo . -XPATCH)",
            f'gh api {one} "-$F"',
            f'A=({one} -XPATCH); gh api "${{A[@]}}" # {collection}',
            f"gh api {one} {{-X,PATCH}} -f{{state=published,a=b}}",
            f"gh api {one} -{{XPATCH,i}}",
            f"gh api {{-XPATCH,{one}}}",
            "gh api -X PATCH repos/o/r/security-{advisories,x}/GHSA-x -f state=published",
            "gh api -X PUT repos/o/r/pulls/1/{merge,x}",
            f"gh api {one} second-word",
            f"gh api {one} --unknown-option",
        ):
            self.assert_blocked(command)
        for command in (
            f"gh api '{one}'",
            f'gh api "{collection}/$ID" -i --paginate --silent -q "$Q" -H "$H"',
            f"gh api {one} --jq '{{a: .a, b: .b}}'",
            "gh api repos/{owner}/{repo}/security-advisories",
            "gh api repos/o/r/pulls/$N/comments",
        ):
            self.assert_allowed(command)

    def test_an_unreadable_text_with_gh_and_api_is_blocked(self):
        # No word of the list is in this path: only "gh" and "api" together block it.
        self.assert_blocked('''bash -c "gh api -X PATCH repos/o/r/security%2Dadvisories/GHSA-x 'x"''')
        self.assertIn("could not read a part", self.reason)

    def test_an_unquoted_variable_on_an_advisory_read_says_to_quote_it(self):
        collection = "repos/{owner}/{repo}/security-advisories"
        for command in (f"gh api {collection}/$ID", f"gh api {collection}/GHSA-x --jq $Q"):
            self.assert_blocked(command)
            self.assertIn("in double quotes", self.reason, command)
        # Quotes do not help here.
        for command in (
            f"gh api -X PATCH {collection}/$ID",
            f'gh api {collection} "${{A[@]}}"',
            f"gh api {collection}/GHSA-x $FLAGS",
            f"gh api {collection}/$ID --unknown-option",
        ):
            self.assert_blocked(command)
            self.assertNotIn("in double quotes", self.reason, command)

    def test_braces_that_bash_does_not_expand_are_allowed(self):
        for command in (
            "gh api repos/{owner}/{repo}/compare/develop...HEAD",
            "gh api repos/{owner}/{repo}/compare/${A}...${B}",
            "gh api repos/{owner}/{repo}/issues?labels=a,b",
            "gh api repos/{owner}/{repo}/issues/1/comments -f x=${L:-a,b}",
            "gh api repos/{owner}/{repo}/x -f x=${L:-{a,b}}",
            "gh api repos/{owner}/x,y/${B}",
        ):
            self.assert_allowed(command)

    def test_braces_that_bash_expands_are_blocked(self):
        for word in (
            "{a,b}",
            "{1..3}",
            "{{a},b}",
            "{a},b}",
            r"\${a,b}",
            '"$"{a,b}',
            "x${A}{a,b}",
            '{a,"{"}',
            '{a","b}',
            "{${B},a}",
            "{a,${B}}",
            "{a,${L:-\\}}}",
            "${L:-'{'}{a,b}",
            '$""{a,b}',
            "$''{a,b}",
        ):
            self.assert_blocked(f"gh api repos/o/r/x -f a={word}")
            self.assertIn("brace", self.reason, word)

    def test_a_brace_that_is_open_where_the_guard_cuts_the_word_is_blocked(self):
        # The guard cuts a word at a blank, `(`, `<` or `;`, also inside `$((...))`, `<(...)` and `${...}`,
        # where Bash does not. So it does not see the closing brace.
        for words in (
            "{-XPUT,repos/o/r/pulls/$((1))/merge}",
            "{-XPUT,repos/o/r/pulls/1/merge,<(true)}",
            "{-XPUT,repos/o/r/pulls/1/merge${L:- }}",
            "{-XPUT,repos/o/r/pulls/1/merge${L:-(}}",
            "{-XPATCH,repos/o/r/pulls/$((1)),-fstate=closed}",
            "{-XPUT,repos/o/r/pulls/1/merge\\\n}",
            # Bash does not expand this one. The guard cannot tell it from the others: accepted.
            "repos/o/r/x -f x={a,b'}'",
        ):
            self.assert_blocked(f"gh api {words}")

    def test_a_quoted_dollar_in_front_of_a_brace_is_no_parameter(self):
        self.assert_blocked('gh api $""{-XPUT,repos/o/r/pulls/1/merge}')

    def test_a_control_character_is_read_as_a_part_of_its_word(self):
        # The guard marks characters with control characters. One in the command must stay a character
        # of its word, as in Bash: without it `#` starts a comment, `\` escapes `;` and `$'` opens a string.
        for mark in "\x01\x02\x03\x04":
            for command in (
                f"echo {mark}# ; gh pr merge 1",
                f"echo \\{mark};gh pr merge 1",
                f"echo ${mark}'a\\';gh pr merge 1 #'",
            ):
                self.assert_blocked(command)

    def test_many_braces_do_not_run_into_the_hook_timeout(self):
        # Claude Code lets a call through when the hook takes 60 s. The limit is generous for a slow CI
        # machine: a guard that reads these in linear time needs less than 1 s.
        for filler in ("{" * 100_000, "${" * 50_000, "{}" * 50_000, "{a}" * 33_000):
            for tail, expected in (("", 0), ("; gh pr merge 1", 2)):
                start = time.monotonic()
                self.assertEqual(expected, self.code(f"echo {filler}{tail}"), filler[:6])
                self.assertLess(time.monotonic() - start, 20, filler[:6])

    def test_many_api_calls_do_not_run_into_the_hook_timeout(self):
        start = time.monotonic()
        self.assert_allowed("gh api $x;" * 80_000)
        self.assertLess(time.monotonic() - start, 20)

    def test_a_bundle_of_short_options_does_not_hide_the_method(self):
        one = "repos/o/r/security-advisories/GHSA-x"
        for option in ("-sXPOST", "-isX POST", "-siX POST", "-isXPOST", "-siX=POST"):
            self.assert_blocked(f"gh api {option} {one}/cve")
        for option in ("-sXPUT", "-siX PUT"):
            self.assert_blocked(f"gh api {option} repos/o/r/pulls/1/merge")
        self.assert_blocked(f"gh api -ifstate=published {one}")
        self.assert_allowed(f"gh api -iXGET {one}")
        self.assert_allowed(f"gh api -i=false {one}")  # "false" is not a bundle with -f

    def test_the_equals_and_bundle_spellings_that_gh_accepts_are_read(self):
        issue = "repos/o/r/issues/1"
        one = "repos/o/r/security-advisories/GHSA-x"
        ref = "repos/o/r/git/refs/heads/x"
        for command in (
            f"gh api -f=state=closed {issue}",
            f"gh api -F=state=closed {issue}",
            f"gh api -if state=closed {issue}",
            f"gh api -if=state=closed {issue}",
            f"gh api -X=DELETE {ref}",
            f"gh api -iX=DELETE {ref}",
            f"gh api -f=state=published {one}",
            f"gh api -if state=published {one}",
            f"gh api -X=DELETE {one}",
        ):
            self.assert_blocked(command)
        for command in (f"gh api -X=GET {one}", f"gh api -X GET -if per_page=1 {issue}", f"gh api {one} -iX=GET"):
            self.assert_allowed(command)

    def test_variable_words_in_front_of_api_are_blocked(self):
        one = "repos/o/r/security-advisories/GHSA-x"
        for command in (
            f"FLAGS='-X PATCH'; gh $FLAGS api {one} -f state=published",
            f"FLAGS='-X PATCH'; gh $FLAGS api {one}",
            f"gh $X PATCH api {one}",
            f'gh "$FLAG" api {one}',
            f"gh $(echo -XPATCH) api {one}",
            f"gh {{-X,PATCH}} api {one}",
            "gh $FLAGS api repos/o/r/pulls/1/merge",
        ):
            self.assert_blocked(command)
        self.assert_allowed("gh pr comment $N --body api")

    def test_a_crash_of_the_guard_blocks_every_gh_api_call(self):
        def code_of_crash(command):
            call = json.dumps({"tool_input": {"command": command}}).encode()
            with (
                mock.patch.object(sys, "stdin", io.TextIOWrapper(io.BytesIO(call), encoding="utf-8")),
                mock.patch.object(sys, "stderr", io.TextIOWrapper(io.BytesIO(), encoding="utf-8")),
                mock.patch.object(guard_git, "check_command", side_effect=RuntimeError("boom")),
            ):
                return guard_git.main()

        for command in (
            "gh api -X PATCH repos/o/r/security%2Dadvisories/GHSA-x -f state=published",
            "GH.EXE -X PUT a''pi repos/o/r/x",
        ):
            self.assertEqual(2, code_of_crash(command), command)
        self.assertEqual(0, code_of_crash("git log"))

    def test_the_wrapper_blocks_gh_api_when_python_does_not_answer(self):
        broken = self.path_with_python("exit 1")
        for command in (
            "gh api -X PATCH repos/o/r/security%2Dadvisories/GHSA-x -f state=published",
            "GH.EXE $FLAGS api repos/o/r/x",
            'g"h" a\\pi repos/o/r/x',
            "gh\napi repos/o/r/x",
        ):
            raw = json.dumps({"tool_input": {"command": command}}).encode()
            self.assertEqual(2, self.code_of_wrapper(raw, broken), (command, self.reason))
        for command in ("gh pr view 1", "cat docs/api.md", "echo high api"):
            raw = json.dumps({"tool_input": {"command": command}}).encode()
            self.assertEqual(0, self.code_of_wrapper(raw, broken), (command, self.reason))

    def test_the_wrapper_reads_a_long_call_in_time(self):
        broken = self.path_with_python("exit 1")
        # Quotes, and line breaks, which are `\\n` in the JSON of the call.
        for filler in ("''" * 200_000, "\n" * 300_000):
            command = f"echo {filler}; g'h' api repos/o/r/x"
            raw = json.dumps({"tool_input": {"command": command}}).encode()
            start = time.monotonic()
            self.assertEqual(2, self.code_of_wrapper(raw, broken))
            self.assertLess(time.monotonic() - start, 20)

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

    def test_normal_command_forms_are_not_blocked(self):
        self.assert_allowed("git push origin passed 2>&1")
        self.assert_allowed("git push origin passed 2>&1 | tail -3")
        self.assert_allowed("git push origin passed # push it")
        self.assert_allowed("# don't merge\ngit log")
        self.assert_allowed("gh api repos/o/r/issues/1/comments -f body='we set state=closed here'")
        self.assert_allowed(
            "gh api graphql -f query='mutation { addPullRequestReviewThreadReply(input: {body: \"x\"})"
            " { comment { id } } }' -f note='closeIssue(now)'"
        )
        self.assert_allowed("gh api 'repos/o/r/issues?state=closed'\ngh api repos/o/r/issues/1/comments -f body=hi")
        self.assert_allowed("gh pr create --draft=true --title t --body b")
        self.assert_allowed("gh pr create -dt x")
        self.assert_allowed("gh pr merge --help")
        self.assert_allowed("rtk grep gh pr merge")
        self.assert_allowed("timeout 5 cat gh pr merge")
        self.assert_allowed("cat > note.txt <<'END-MSG'\nit's a push to develop\nEND-MSG")
        self.assert_allowed("echo $((1 + 2)) && git status")
        self.assert_allowed("git commit -m 'use `gh pr merge` and $(git push origin develop) later'")
        self.assert_allowed("echo \"$(git log --oneline -1)\" && git status")

    def test_a_push_after_a_step_that_moves_the_branch(self):
        self.assert_blocked("git commit --allow-empty -m x && git push origin passed")
        self.assert_blocked("git checkout develop && git push")
        self.assert_blocked("gh stack rebase && gh stack push")

    def test_a_push_that_the_guard_cannot_read(self):
        self.assert_blocked('for b in passed; do git push origin "$b"; done')
        self.assert_blocked("cd $SOME_UNSET_DIR && git push origin passed", cwd=self.other)
        self.assert_blocked("D=x; cd $D && git push origin passed", cwd=self.other)
        self.assert_blocked('git -C "$W" push origin passed', cwd=self.other)
        self.assert_blocked('cd "$(git rev-parse --show-toplevel)" && git push origin passed', cwd=self.other)
        self.assert_blocked('git push origin "$(git branch --show-current)"')
        self.assert_blocked("cd - && git push origin passed", cwd=self.other)

    def test_directory_changes_are_followed(self):
        self.assert_blocked(f"cd -- {self.repo} && git push origin develop", cwd=self.other)
        self.assert_blocked(f"(cd {self.other} && ls); git push origin develop")
        self.assert_blocked(f"pushd {self.other}; popd; git push origin develop")
        self.assert_allowed(f"(cd {self.repo} && ls); git push origin develop", cwd=self.other)

    def test_substitutions_comments_and_wrappers_do_not_hide_a_command(self):
        self.assert_blocked('out="$(git push origin develop 2>&1)"')
        self.assert_blocked('url="$(gh pr create --title x --body y)"')
        self.assert_blocked("echo `gh pr merge 1`")
        self.assert_blocked("# don't push\ngit push origin develop\n# it's done")
        self.assert_blocked("# don't wait\ngh pr create --title x")
        self.assert_blocked("echo 'explain <<EOF'\ngit push origin develop")
        self.assert_blocked("env -u X gh pr merge 1")
        self.assert_blocked("sudo -u beda git push origin develop")
        self.assert_blocked("time -p git push origin develop")
        self.assert_blocked("stdbuf -oL git push origin develop")
        self.assert_blocked("setsid git push origin develop")
        self.assert_blocked("bash <<'EOF'\ngh pr merge 1\nEOF")
        self.assert_blocked("git push origin passed:heads/develop")

    def test_more_merge_and_close_routes(self):
        self.assert_blocked("gh pr new --title x --body y")
        self.assert_blocked("gh api -X POST repos/o/r/merges -f base=develop -f head=x")
        self.assert_blocked("gh api -X PATCH repos/o/r/git/refs/heads/develop -f sha=1")
        self.assert_blocked('gh api graphql -f query="$(cat close.graphql)"')
        self.assert_blocked("pgrep -f gradle | xargs kill")
        self.assert_blocked("kill $(pgrep -f gradle)")
        self.assert_allowed("pgrep -f gradle")

    def test_second_review_round_normal_forms(self):
        self.assert_allowed(
            "git commit -m \"$(cat <<'EOF'\nFix guard\n\n1) block `git push origin develop`\nEOF\n)\""
        )
        self.assert_allowed("x=$(grep -c ')' f) && git push origin passed")
        self.assert_allowed(
            "gh api graphql -f query=\"$(cat <<'EOF'\nmutation { resolveReviewThread(input: {threadId: \"x\"})"
            " { thread { isResolved } } }\nEOF\n)\""
        )
        self.assert_allowed("gh pr comment 1 --body $'it\\'s ready'")
        self.assert_allowed("cat > f <<\\EOF\nit's a new push\nEOF")
        self.assert_allowed("git tag v9 && git push origin v9")
        self.assert_allowed("git checkout -- f && git push origin passed")
        self.assert_allowed(f"git -C {self.other} commit -m x; git push origin passed")
        self.assert_allowed("git push origin passed > >(tee /tmp/guard-test.log) 2>&1")
        self.assert_allowed("pgrep -f gradle; echo 'I do not kill it'")
        self.assert_allowed("git push --help")
        self.assert_allowed("echo $((1 << 2))\ngit status")
        self.assert_allowed(f"cd {self.other} && out=$(git push origin develop)")

    def test_second_review_round_misses(self):
        self.assert_blocked("git commit -m x && out=$(git push origin passed 2>&1)")
        self.assert_blocked("out=$(git commit -m x) && git push origin passed")
        self.assert_blocked("bash -c 'git commit -am x' && git push origin passed")
        self.assert_blocked("gh stack add -Am msg b2 && git push origin passed")
        self.assert_blocked("git checkout develop && git push origin HEAD")
        self.assert_blocked(f"cd {self.repo} && out=$(git push origin develop 2>&1)", cwd=self.other)
        self.assert_blocked("echo $((1 << 2))\ngit push origin develop")
        self.assert_blocked(f"(cd {self.other}; ls)>/dev/null; git push origin develop")
        self.assert_blocked("git worktree add ../zz foo && cd ../zz && git push origin develop")
        self.assert_blocked("cd /nonexistent-dir-xyz; git push origin develop")
        self.assert_blocked("gh api graphql --field=query='mutation{closeIssue(input:{})}'")
        self.assert_blocked("gh api graphql -fquery='mutation{closeIssue(input:{})}'")
        self.assert_blocked(
            "gh api graphql -f query=\"$(cat <<'EOF'\nmutation { closeIssue(input: {}) { issue { id } } }\nEOF\n)\""
        )
        self.assert_blocked("gh api -X PATCH repos/o/r/issues/1 -fstate=closed")
        self.assert_blocked("gh api -X PATCH repos/o/r/issues/1 --field=state=closed")
        self.assert_blocked("echo '{\"state\":\"closed\"}' | gh api -X PATCH repos/o/r/issues/1 --input -")
        self.assert_blocked("ps aux | grep gradle | awk '{print $2}' | xargs kill")

    def test_copilot_review_cases(self):
        self.assert_blocked("git push --repo=origin passed:develop")
        self.assert_blocked("git push --repo origin passed")
        payload = posixpath.join(self.repo, "close.json")
        with open(payload, "w", encoding="utf-8") as handle:
            handle.write('{"state": "closed"}')
        self.assert_blocked(f"gh api -X PATCH repos/o/r/issues/1 --input={payload}")
        self.assert_blocked(f"gh api -X PATCH repos/o/r/issues/1 --input {payload}")
        self.assert_blocked(f"gh api graphql --field=query=@{self.query}")
        self.assert_blocked(f"(cd {self.other} && printf done); git push origin develop")

    def test_a_payload_file_that_cannot_be_read(self):
        missing = posixpath.join(self.root, "missing.json")
        self.assert_blocked(f"gh api repos/o/r/issues/1 -X PATCH --input={missing}")
        self.assert_blocked(f"gh api repos/o/r/issues/1 -X PATCH --input {missing}")
        self.assert_blocked(f"gh api graphql -F query=@{missing}")
        # The command line writes the file itself: the guard reads the text of the line.
        written = "cat > {0} <<'EOF'\n{1}\nEOF\ngh api repos/o/r/issues/1 -X PATCH --input {0}"
        self.assert_allowed(written.format(missing, '{"title": "x"}'))
        self.assert_blocked(written.format(missing, '{"state": "closed"}'))
        # Standard input: a heredoc or the text of the command line is all that the guard can read.
        mutation = 'mutation { closeIssue(input: {issueId: "1"}) { clientMutationId } }'
        self.assert_blocked(f"echo '{mutation}' | gh api graphql -F query=@-")
        self.assert_blocked("gh api repos/o/r/issues/1 -X PATCH --input /dev/stdin <<'EOF'\n{\"state\": \"closed\"}\nEOF")
        self.assert_allowed("gh api repos/o/r/issues/1 -X PATCH --input - <<'EOF'\n{\"title\": \"x\"}\nEOF")
        self.assert_blocked(f"gh api repos/o/r/issues/1 --input=@{missing}")
        self.assert_blocked(f"gh api repos/o/r/issues/1 -Fquery=@{missing}")
        # The other spellings of the standard input are the same pipe: the heredoc holds the payload.
        self.assert_blocked("gh api repos/o/r/issues/1 -X PATCH --input /dev/fd/0 <<'EOF'\n{\"state\": \"closed\"}\nEOF")
        self.assert_blocked("gh api repos/o/r/issues/1 -X PATCH --input /proc/self/fd/0 <<'EOF'\n{\"state\": \"closed\"}\nEOF")

    def test_a_relative_payload_with_an_unfollowable_directory(self):
        good = posixpath.join(self.root, "good")
        os.mkdir(good)
        with open(os.path.join(good, "payload.json"), "w", encoding="utf-8") as handle:
            handle.write('{"title": "x"}')
        saved = os.getcwd()
        try:
            os.chdir(good)
            # A relative file under a readable directory is checked: the file is there.
            self.assert_allowed("gh api repos/o/r/issues/1 -X PATCH --input=payload.json", cwd=good)
            # After a cd the guard cannot follow, the guard itself would read the file from its own
            # working directory: it must refuse instead of checking a file by its name only.
            self.assert_blocked("cd $NOWHERE && gh api repos/o/r/issues/1 -X PATCH --input=payload.json", cwd=good)
        finally:
            os.chdir(saved)

    def test_a_payload_that_is_not_a_plain_file_or_too_big(self):
        if not hasattr(os, "mkfifo") or getattr(os, "geteuid", lambda: 1)() == 0:
            self.skipTest("needs a POSIX user who is not root")
        fifo = posixpath.join(self.root, "payload.fifo")
        os.mkfifo(fifo)
        # The stat comes before the open: the guard must not wait on a socket or a pipe.
        self.assert_blocked(f"gh api repos/o/r/issues/1 -X PATCH --input={fifo}")
        no_access = posixpath.join(self.root, "no-access.json")
        with open(no_access, "w", encoding="utf-8") as handle:
            handle.write('{"title": "x"}')
        os.chmod(no_access, 0)
        try:
            self.assert_blocked(f"gh api repos/o/r/issues/1 -X PATCH --input={no_access}")
        finally:
            os.chmod(no_access, 0o644)
        big = posixpath.join(self.root, "big.json")
        with open(big, "w", encoding="utf-8") as handle:
            handle.write("x" * 1000001)
        self.assert_blocked(f"gh api repos/o/r/issues/1 -X PATCH --input={big}")
        exact = posixpath.join(self.root, "exact.json")
        with open(exact, "w", encoding="utf-8") as handle:
            handle.write("x" * 1000000)
        self.assert_allowed(f"gh api repos/o/r/issues/1 -X PATCH --input={exact}")

    def test_push_without_a_branch_name_follows_the_git_config(self):
        sh(["git", "checkout", "-q", "passed"], self.repo)
        try:
            self.assert_allowed("git push origin")
            sh(["git", "config", "remote.origin.push", "refs/heads/passed:refs/heads/develop"], self.repo)
            self.assert_blocked("git push origin")
            self.assert_blocked("git push")
            self.assert_allowed("git push origin passed")
        finally:
            subprocess.run(["git", "config", "--unset-all", "remote.origin.push"], cwd=self.repo, check=False)
            sh(["git", "checkout", "-q", "feature"], self.repo)

    def test_second_copilot_review(self):
        self.assert_blocked("cat <<EOF\n$(gh pr close 1)\nEOF")
        self.assert_blocked("cat > f <<EOF\nit's `gh pr merge 1`\nEOF")
        self.assert_allowed("cat <<'EOF'\n$(gh pr close 1) and `gh pr merge 1`\nEOF")
        self.assert_allowed("cat <<EOF\nit's \\$(gh pr close 1), $HOME and $(date)\nEOF\ngit status")
        self.assert_blocked('W=/x; cd "$W" && gh stack push')
        self.assert_blocked('cd "$W" && gh stack submit --auto')
        work = os.path.join(self.repo, "work")
        os.makedirs(work, exist_ok=True)
        with open(os.path.join(work, "payload.json"), "w", encoding="utf-8") as handle:
            handle.write('{"state": "closed"}')
        self.assert_blocked("cd work && gh api -X PATCH repos/o/r/issues/1 --input payload.json")
        self.assert_blocked(
            "cat > new.json <<'EOF'\n{\"state\": \"closed\"}\nEOF\ngh api -X PATCH repos/o/r/issues/1 --input new.json"
        )
        self.assert_blocked("gh pr create --title t --body '- Updated docs'")
        self.assert_blocked("gh pr create -t 'add d' -b '-d'")
        self.assert_allowed("gh pr create -d -t x -b '- Updated docs'")
        self.assert_allowed("gh pr create --draft --title t --body '- Updated docs'")

    def test_stack_link_takes_no_branch_names(self):
        self.assert_allowed("gh stack link 41 42 43")
        self.assert_allowed("gh stack link --base feature 41 42")
        self.assert_allowed("gh stack link --base=feature 7 48")
        self.assert_allowed("gh stack link https://github.com/o/r/pull/41 https://github.com/o/r/pull/42/")
        self.assert_allowed("gh stack link --help")
        self.assert_allowed("gh stack link feature passed", cwd=self.other)
        self.assert_blocked("gh stack link feature passed")
        self.assert_blocked("gh stack link 41 passed")
        self.assert_blocked("gh stack link --base develop 41 feature")
        self.assert_blocked('gh stack link 41 "$BRANCH"')
        self.assert_blocked("gh stack link 41 $(git branch --show-current)")
        self.assert_blocked('cd "$W" && gh stack link feature passed', cwd=self.other)
        self.assert_blocked('cd "$W" && gh stack link 41 42', cwd=self.other)
        self.assertIn("cannot follow the directory", self.reason)
        sh(["git", "branch", "4711"], self.repo)
        try:
            self.assert_blocked("gh stack link 41 4711")
        finally:
            sh(["git", "branch", "-D", "4711"], self.repo)
        self.assert_blocked("git switch -c 4712 && gh stack link 41 4712")
        self.assert_blocked("git switch --create 4712 && gh stack link 41 4712")
        self.assert_blocked("git switch --create=4712 && gh stack link 41 4712")
        self.assert_blocked("git switch --force-create 4712 && gh stack link 41 4712")
        self.assert_blocked("git checkout --orphan=4712 && gh stack link 41 4712")
        self.assert_blocked("git branch wip && gh stack link 7 wip")
        self.assert_blocked("git branch -m gone wip && gh stack link 7 wip")
        self.assert_allowed("git switch -c 4712 && gh stack link 41 42")
        self.assert_allowed("git switch feature && gh stack link 41 42")
        self.assert_allowed("git checkout -b wip start && gh stack link 41 42")
        self.assert_blocked("gh stack link 'unbalanced")
        self.assert_allowed("gh stack link 41 https://github.com/o/r/pull/42/files 'https://github.com/o/r/pull/43?x=1'")
        self.assert_blocked("PR=42; gh stack link 7 $PR")
        self.assertIn("shell variable", self.reason)

    def test_an_unreadable_text_still_counts_as_a_commit_or_a_switch(self):
        # A delimiter with a space, and `<<1`: the guard cannot split the quoted text of the inner shell.
        for tag, end in (("<<'END MSG'", "END MSG"), ("<<1", "1")):
            commit = f"git commit -F - {tag}\nit's fixed\n{end}"
            with self.subTest(tag=tag):
                self.assert_blocked(f'bash -c "{commit}" && git push origin passed')
                self.assert_blocked(f'eval "{commit}" && git push origin passed')
                self.assert_blocked(f'env -S "{commit}" && git push origin passed')
                self.assert_blocked(f'bash -c "{commit}"; gh stack push')
        switch = "git checkout develop <<'A B'\nit's\nA B"
        self.assert_blocked(f'bash -c "{switch}" && git push')
        self.assert_allowed(f'bash -c "{switch}" && git push origin passed')
        self.assert_allowed("bash -c \"cat <<'A B'\nit's\nA B\" && git push origin passed")

    def test_an_unreadable_text_still_counts_as_a_gh_step_that_moves_the_branch(self):
        add = "gh stack add x -m foo <<'A B'\nit's\nA B"
        self.assert_blocked(f'bash -c "{add}" && git push origin passed')
        sh(["git", "checkout", "-q", "passed"], self.repo)
        try:
            self.assert_allowed("git push")
            up = "gh stack up <<'A B'\nit's\nA B"
            self.assert_blocked(f'bash -c "{up}" && git push')
            self.assertIn("moves the branch", self.reason)
            self.assert_allowed(f'bash -c "{up}" && git push origin passed')
        finally:
            sh(["git", "checkout", "-q", "feature"], self.repo)

    def test_an_unreadable_hyphenated_git_word_counts_as_a_commit(self):
        # A `git-` program of a text that cannot be read counts as its git step, like the readable
        # `git-commit` form does (check_program strips the prefix there the same way).
        commit = "git-commit -m it's"
        self.assert_blocked(f'bash -c "{commit}" && git push origin passed')
        self.assertIn("moves the branch", self.reason)
        # A `git-` word that moves no branch does not stop the stamped push.
        self.assert_allowed('bash -c "git-log --oneline it\'s" && git push origin passed')

    def test_a_cd_in_an_unreadable_eval_leaves_the_directory_unknown(self):
        text = "cd elsewhere; cat <<'A B'\nit's\nA B"
        self.assert_blocked(f'eval "{text}"; git push origin passed')
        self.assertIn("cannot follow the directory", self.reason)
        self.assert_allowed(f'bash -c "{text}"; git push origin passed')

    def test_a_shift_in_arithmetic_is_no_heredoc(self):
        shifts = (
            "x=$((1<<n))", "((x=1<<n))", "(( x = (1<<n) + 1 ))", "x=$(((1<<n)+1))", "x=$[1<<n]", "a[1<<n]=2",
            "a[1<<n]+=2", "echo ${a[1<<n]}", "y=$(echo $((1<<n)))", "for ((i=0; i<(1<<n); i++)); do :; done",
            "cat <<EOF\n$(echo $((1<<n)))\nEOF",
        )
        for shift in shifts:
            with self.subTest(shift=shift):
                self.assert_blocked(f"{shift}\ngit push origin develop")
                self.assert_allowed(f"{shift}\ngit push origin passed")

    def test_an_unbalanced_double_paren_checks_the_line_behind_it(self):
        # `x=((1<<n` never closes with `))` and has no `)` behind: the whole tail counts as arithmetic
        # (a `<<` there hides no heredoc), so the following lines are read as commands again.
        for shift in ("x=((1<<n", "((1<<n"):
            with self.subTest(shift=shift):
                self.assert_blocked(f"{shift}\ngit push origin develop")
                self.assert_allowed(f"{shift}\ngit push origin passed")

    def test_a_region_with_a_paren_behind_it_pins_the_owner_reason(self):
        # A `)` behind end opens the region too (`((a); (b))` is one region now, not two subshells), so the
        # reason is the owner one and not the heredoc one: this fails on the old `))`-adjacency check.
        self.assert_blocked("(( 1<<n ); (3))\ngit push origin develop")
        self.assertIn("belongs to the owner", self.reason)
        self.assert_allowed("(( 1<<n ); (3))\ngit push origin passed")

    def test_a_heredoc_without_an_end_line_hides_no_command(self):
        self.assert_blocked("cat <<EOF\ngit push origin develop")
        self.assertIn("no end line", self.reason)
        # No word of the list is in this path: only "gh" and "api" together block it.
        self.assert_blocked("cat <<EOF\ngh api -X PATCH repos/o/r/security%2Dadvisories/GHSA-x")
        self.assertIn("no end line", self.reason)
        self.assert_blocked('cat <<E"O"F\nx\nEOF\ngit push origin develop')
        self.assert_blocked("x=$(cat <<EOF\nhi\nEOF)\ngit push origin develop")
        self.assert_allowed("cat <<EOF\nhello")

    def test_normal_heredocs_still_pass(self):
        for command in (
            "git commit -F - <<'EOF'\nExplain git push origin develop\nit's done\nEOF",
            'git commit -F - <<"EOF"\nit\'s a push\nEOF',
            "git commit -F - <<-EOF\n\tit's a push\n\tEOF\ngit status",
            "x=$(cat <<'EOF'\nit's a push\nEOF\n)",
            "git commit -m \"$(cat <<'EOF'\nit's a push\nEOF\n)\"",
            "((cat <<'EOF'\nit's a push\nEOF\n); ls)",
            "cat <<A <<B\npush\nA\nmerge\nB",
            "git commit -m 'push, merge and close'",
        ):
            with self.subTest(command=command):
                self.assert_allowed(command)

    def test_a_missing_folder_is_named_as_a_cause(self):
        commands = (
            "eval 'cd gone-folder-here'; git push origin passed",
            "git -C gone-folder-here push origin passed",
            "cd gone-folder-here; gh stack push",
            "cd gone-folder-here; gh stack link 41 42",
            "cd gone-folder-here; gh api -X PATCH repos/o/r/issues/1 --input payload.json",
        )
        for command in commands:
            with self.subTest(command=command):
                self.assert_blocked(command)
                self.assertIn("a folder that is not there", self.reason)

    def test_stack_sync_names_the_way_out(self):
        self.assert_blocked("gh stack sync")
        self.assertIn("--force-with-lease", self.reason)
        self.assertNotIn("gh stack push", self.reason)

    def test_stack_commands_do_not_mark_ready(self):
        self.assert_blocked("gh stack link --open 41 42")
        self.assert_blocked("gh stack link 41 42 --open=true")
        self.assert_blocked("gh stack submit --auto --open=true")
        self.assert_allowed("gh stack link --open=false 41 42")
        self.assert_blocked("gh pr create --draft=0 --title t --body b")
        self.assert_blocked("gh pr create --draft --draft=false --title t --body b")
        self.assert_blocked("gh pr create -d=false --title t --body b")
        self.assert_blocked("gh pr create -dt title --draft=false --body b")
        self.assert_blocked("gh pr create -d -t x -b y --draft=false")
        self.assert_allowed("gh pr create -dt title -b b")
        self.assert_allowed("gh pr create --draft=false -dt title -b b")
        self.assert_blocked("gh stack link --open=false --open 41 42")

    def test_stack_push_checks_the_open_rows_only(self):
        def row(name, merged=False, queued=False):
            return {"name": name, "isMerged": merged, "isQueued": queued}

        self.stack({"trunk": "feature", "currentBranch": "passed", "branches": [row("passed")]})
        self.assert_allowed("gh stack push")
        self.assert_allowed("gh stack submit --auto")
        self.stack({"trunk": "develop", "branches": [row("feature", merged=True), row("passed")]})
        self.assert_allowed("gh stack push")
        self.stack({"trunk": "develop", "branches": [row("feature", queued=True), row("passed")]})
        self.assert_allowed("gh stack push")
        self.stack({"trunk": "passed", "branches": [row("passed"), row("feature")]})
        self.assert_blocked("gh stack push")
        self.stack({"trunk": "develop", "branches": [row("passed", merged=True)]})
        self.assert_allowed("gh stack push")
        self.stack({"trunk": "develop", "branches": [row("passed")]})
        self.assert_blocked("git checkout feature && gh stack push")
        self.assert_blocked("gh stack checkout 7 && gh stack push")
        self.assert_blocked("git switch feature && gh stack submit --auto")
        self.assert_blocked("gh stack link 7 42 && gh stack push")
        self.assert_allowed("gh stack push && gh stack link 7 42")
        self.assert_blocked("out=$(gh stack link 7 42) && gh stack push")
        for unknown in ("", "[]", "{}", {"branches": []}, {"branches": ["passed"]}, {"branches": [{"title": "x"}]}):
            self.stack(unknown)
            self.assert_blocked("gh stack push")

    def test_a_git_bash_drive_path_is_a_windows_path_only_on_windows(self):
        for path, windows in (("/c/x/y", "C:/x/y"), ("/C/x", "C:/x"), ("/d", "D:/"), ("/c/", "C:/")):
            self.assertEqual(windows, guard_git.native_path(path, "win32"))
            self.assertEqual(path, guard_git.native_path(path, "linux"))
        for path in ("C:/x", "c/x", "/tmp/x", "/dev/stdin", "x/c/y", "//c/x"):
            self.assertEqual(path, guard_git.native_path(path, "win32"))

    def test_every_path_of_a_command_is_converted(self):
        # Stands in for Windows on any system: the drive q is the temporary folder.
        convert = guard_git.native_path

        def native(path):
            return convert(path, "win32").replace("Q:", self.root, 1)

        def blocked(command, cwd=self.repo):
            try:
                guard_git.check_command(command, guard_git.Line(cwd, [], command))
            except guard_git.Block:
                return True
            return False

        Path(self.root, "title.json").write_text('{"title": "x"}', encoding="utf-8")
        Path(self.root, "closed.json").write_text('{"state": "closed"}', encoding="utf-8")
        patch = "gh api -X PATCH repos/o/r/issues/1"
        with mock.patch.object(guard_git, "native_path", native), \
                mock.patch.dict(os.environ, CLAUDE_PROJECT_DIR=self.repo):
            self.assertFalse(blocked("cd /q/other && git push origin develop"))
            self.assertFalse(blocked("pushd /q/other; git push origin develop"))
            self.assertFalse(blocked("git -C /q/other push origin develop"))
            self.assertFalse(blocked("git -C /q/repo push origin passed", cwd=self.other))
            self.assertTrue(blocked("cd /q/repo && git push origin develop", cwd=self.other))
            self.assertTrue(blocked("cd /q/missing && git push origin passed"))
            self.assertFalse(blocked(f"{patch} --input /q/title.json"))
            self.assertFalse(blocked(f"cd $NOWHERE && {patch} --input /q/title.json"))
            self.assertTrue(blocked(f"{patch} --input /q/closed.json"))
            self.assertTrue(blocked(f"{patch} --input /q/missing.json"))
            self.assertTrue(blocked("gh api graphql -F query=@/q/repo/close.graphql"))
            self.assertEqual(self.other, guard_git.call_directory("/q/other"))
            self.assertIsNone(guard_git.call_directory("/q/missing"))

    @unittest.skipUnless(sys.platform == "win32", "/c/x is a drive path only on Windows")
    def test_git_bash_paths_on_windows(self):
        drive, _, rest = self.other.partition(":")
        for letter in (drive.lower(), drive.upper()):
            self.assert_allowed(f"cd /{letter}{rest} && git push origin develop")
            self.assert_allowed(f"git -C /{letter}{rest} push origin develop")

    def test_the_call_and_the_output_of_programs_are_utf_8(self):
        cp1252 = {"PYTHONIOENCODING": "cp1252"}
        sh(["git", "branch", "větev", "passed"], self.repo)
        try:
            self.assertEqual(0, self.code("git push origin větev", **cp1252), self.reason)
        finally:
            sh(["git", "branch", "-D", "větev"], self.repo)
        # A locale that cannot decode the answer of gh.
        ascii_locale = {"LC_ALL": "C", "PYTHONUTF8": "0", "PYTHONCOERCECLOCALE": "0"}
        rows = [{"name": "merged-č", "isMerged": True}, {"name": "passed"}]
        self.stack({"branches": rows})
        self.assertEqual(0, self.code("gh stack push", **ascii_locale), self.reason)
        self.view.write_bytes(b'{"branches": [{"name": "\xff", "isMerged": true}, {"name": "passed"}]}')
        self.assertEqual(0, self.code("gh stack push"), self.reason)

    def test_a_call_that_is_not_readable(self):
        forms = (
            '["%s"]',
            '"%s"',
            "not JSON: %s",
            '{"tool_input": "%s"}',
            '{"tool_input": ["%s"]}',
            '{"tool_input": null, "description": "%s"}',
            '{"tool_input": {"command": ["%s"]}}',
            '{"tool_input": {"command": null, "description": "%s"}}',
            '{"tool_input": ["x\\n%s"]}',
        )
        # Nothing but the JSON line break stands before the word.
        self.assertEqual(2, self.code_of_input(b'{"tool_input": ["x\\npush"]}'))
        for form in forms:
            self.assertEqual(2, self.code_of_input((form % "git push").encode()), form)
            self.assertEqual(0, self.code_of_input((form % "git log").encode()), form)
        self.assertEqual(2, self.code_of_input(b"[" * 100000 + b"push"))
        for empty in (b"", b"{}", b'{"tool_input": {}}'):
            self.assertEqual(0, self.code_of_input(empty), empty)

    def test_a_call_from_a_directory_that_is_none(self):
        for cwd in (["x"], 7, posixpath.join(self.root, "gone")):
            self.assert_blocked("git push origin passed", cwd=cwd)
            self.assertIn("cannot follow the directory", self.reason)
            self.assert_blocked("git push origin develop", cwd=cwd)
            self.assert_allowed("git log --oneline -1", cwd=cwd)
        # No cwd at all: the directory of the guard is the one of the call.
        for call in ({}, {"cwd": None}, {"cwd": ""}):
            call["tool_input"] = {"command": "git log"}
            self.assertEqual(0, self.code_of_input(json.dumps(call).encode()), self.reason)

    def test_the_reason_is_utf_8(self):
        sh(["git", "branch", "větev-č"], self.repo)
        try:
            self.assert_blocked_in_cp1252("git push origin větev-č")
        finally:
            sh(["git", "branch", "-D", "větev-č"], self.repo)
        self.assertIn("větev-č", self.reason)

    def assert_blocked_in_cp1252(self, command):
        self.assertEqual(2, self.code(command, PYTHONIOENCODING="cp1252"), self.reason)

    def code_of_wrapper(self, raw, path):
        """The exit code of guard-git.sh for these bytes, with `path` as PATH."""
        result = subprocess.run(
            [shutil.which("bash"), WRAPPER.as_posix()], check=False, input=raw, capture_output=True,
            env=dict(os.environ, CLAUDE_PROJECT_DIR=self.repo, PATH=path),
        )
        self.reason = result.stderr.decode("utf-8", errors="replace")
        if result.returncode == 2:
            self.assertIn("Blocked by", self.reason)
        return result.returncode

    def path_with_python(self, script):
        """PATH with a stand-in for python3 in front: a Bash script with this text."""
        folder = tempfile.mkdtemp(dir=self.root)
        fake = Path(folder, "python3")
        fake.write_text(f"#!/usr/bin/env bash\n{script}\n", encoding="utf-8", newline="\n")
        fake.chmod(0o755)
        return folder + os.pathsep + os.environ["PATH"]

    def test_every_spelling_of_a_program_is_read(self):
        push = "push origin develop"
        for command in (
            f"git.exe {push}",
            f"GIT {push}",
            f"Git.EXE {push}",
            f"git.cmd {push}",
            f"/usr/bin/git.exe {push}",
            f"'C:\\Program Files\\Git\\cmd\\git.exe' {push}",
            f'"C:\\Program Files\\Git\\cmd\\GIT.EXE" {push}',
            f"\\git {push}",
            f'"git" {push}',
            f"'gi't {push}",
            f"$'git' {push}",
            "git-push origin develop",
            "gh.exe pr merge 1",
            "GH pr merge 1",
            "gh.exe pr create --title t --body b",
            f"RTK git {push}",
            "BASH.EXE -c 'git push origin develop'",
            "ENV git push origin develop",
            "XARGS.exe gh pr merge 1",
            "PKILL.exe -f gradle",
            "GIT.exe commit -m x && git push origin passed",
        ):
            self.assert_blocked(command)

    def test_wrappers_are_followed(self):
        for command in (
            "winpty git push origin develop",
            "winpty.exe -Xallow-non-tty -- gh pr merge 1",
            "busybox sh -c 'git push origin develop'",
            "command -p git push origin develop",
            "env -S 'git push origin develop'",
            "env -S'gh pr merge 1'",
            "env --split-string='gh pr merge 1'",
            "sudo --user beda git push origin develop",
            "nice --adjustment 5 git push origin develop",
            "nohup time timeout -k 1 5 stdbuf -oL git push origin develop",
            "cmd //c git push origin develop",
            "cmd /c 'git push origin develop'",
            "cmd.exe /C git push origin develop",
            "cmd //s //c 'git log && gh pr merge 1'",
            "CMD /k gh pr merge 1",
            'cmd //c"gh pr merge 1"',
            "cmd //c 'git push' origin develop",
            "cmd //c '@git push origin develop'",
            "cmd //c call git push origin develop",
            "cmd //c '\"C:\\Program Files\\Git\\cmd\\git.exe\" push origin develop'",
            "cmd //c 'C:\\tools\\git.exe push origin develop'",
            "cmd //c 'C:\\Program Files\\Git\\cmd\\git.exe' push origin develop",
            "cmd //c start git push origin develop",
            "cmd //c 'start \"\" /b git push origin develop'",
            "cmd //c 'start \"a title\" gh pr merge 1'",
            "start //wait gh pr merge 1",
            "cmd <<'EOF'\ngit push origin develop\nEOF",
            "powershell -c 'git push origin develop'",
            "powershell.exe -NoProfile -Command git push origin develop",
            "pwsh -COMMAND 'gh pr merge 1'",
            "PowerShell -comm 'gh pr merge 1'",
            "pwsh //c 'gh pr merge 1'",
            "powershell -ExecutionPolicy Bypass -c 'gh pr merge 1'",
            "powershell -ep Bypass git push origin develop",
            "powershell git push origin develop",
            "powershell -c \"& 'C:\\Program Files\\Git\\cmd\\git.exe' push origin develop\"",
            "powershell -c '& {git push origin develop}'",
            "powershell -c 'Get-ChildItem; git push origin develop'",
            "pwsh -c 'iex \"gh pr merge 1\"'",
            "pwsh - <<'EOF'\ngh pr merge 1\nEOF",
            "pwsh -c '$out = git push origin develop'",
            "pwsh -c '$env:X=git push origin develop'",
            "powershell -Command: git push origin develop",
            "pwsh -c:git push origin develop",
            "powershell -c: 'git push origin develop'",
            "pwsh -Command:'git push origin develop'",
            'powershell -File: "x; git push origin develop"',
            "cmd //k <<'EOF'\ngit push origin develop\nEOF",
        ):
            self.assert_blocked(command)
        for flag in ("-EncodedCommand", "-encodedcommand", "-enc", "-ec", "-e", "-En", "//e", "-EncodedCommand:", "-ec:"):
            self.assert_blocked(f"powershell {flag} ZwBpAHQA")
            self.assertIn("EncodedCommand", self.reason)

    def test_a_directory_change_behind_a_wrapper(self):
        away = "git push origin develop"
        # The wrapper runs another process: the shell stays where it was.
        self.assert_blocked(f"winpty cd {self.other}; {away}")
        self.assert_blocked(f"busybox cd {self.other}; {away}")
        self.assert_blocked(f"cmd //c cd {self.other}; {away}")
        self.assert_blocked(f"CD {self.other}; {away}")
        # Inside the wrapper the change counts, in the words of cmd and PowerShell too.
        for change in ("cd", "cd /d", "CD /D", "chdir"):
            self.assert_blocked(f"cmd //c '{change} {self.repo} && {away}'", cwd=self.other)
        self.assert_blocked(f"pwsh -c 'Set-Location {self.repo}; {away}'", cwd=self.other)
        self.assert_blocked(f"pwsh -wd {self.repo} -c '{away}'", cwd=self.other)
        self.assert_blocked(f"cmd //c start //d {self.repo} git push origin develop", cwd=self.other)
        # A folder of another repository does not take the place of the one of the shell.
        self.assert_blocked(f"pwsh -wd {self.other} -c '{away}'")
        self.assert_blocked(f"cmd //c start //D {self.other} git push origin develop")
        # Even a change to another repository: the guard does not follow it, so the directory is unknown.
        self.assert_blocked(f"cmd //c 'cd /d {self.other} && {away}'")

    def test_a_cd_of_another_program_does_not_move_the_shell(self):
        push = "git push origin develop"
        for wrapper in (
            "env", "sudo", "nohup", "setsid", "timeout 5", "nice", "ionice", "stdbuf -oL", "xargs", "ENV", "SUDO",
            "NOHUP", "env.exe", "timeout.exe 5", "rtk", "rtk.exe", "sudo --user x", "nice --adjustment 5", "TIME",
            "time.exe", "COMMAND", "BUILTIN", "EXEC", "/usr/bin/time", "coproc",
        ):
            self.assert_blocked(f"{wrapper} cd {self.other}; {push}")
            self.assert_blocked(f"{wrapper} cd {self.other} && {push}")
        self.assert_blocked(f"env -S 'cd {self.other}'; {push}")
        # These are part of the shell, so their `cd` counts.
        for wrapper in ("command", "builtin", "time"):
            self.assert_allowed(f"{wrapper} cd {self.other} && {push}")

    def test_a_directory_change_in_cmd_or_powershell_is_unknown(self):
        repo, push = self.repo, "git push origin develop"
        for command in (
            f"cmd /c 'pushd {repo} && {push}'",
            f"cmd /c 'PUSHD {repo} && {push}'",
            f"cmd /c 'call cd {repo} && {push}'",
            f"cmd /c 'cd/d {repo} && {push}'",
            f"cmd /c 'cd {repo} && git push origin passed'",
            f"pwsh -c 'Push-Location {repo}; {push}'",
            f"pwsh -c 'Set-Location -Path:{repo}; {push}'",
            f"pwsh <<'EOF'\nsl {repo}\n{push}\nEOF",
            "cmd /c 'cd && git push origin passed'",
            f"start /d {repo} {push}",
            f"start /D{repo} {push}",
            f"env -C {repo} {push}",
            f"env --chdir={repo} {push}",
            f"env -C{repo} {push}",
            f"sudo -D {repo} {push}",
            f"sudo --chdir {repo} {push}",
        ):
            self.assert_blocked(command, cwd=self.other)
        for command in (f"env -C {self.root}/gone {push}", f"sudo --chdir={self.root}/gone {push}"):
            self.assert_blocked(command, cwd=self.other)
            self.assertIn("cannot follow the directory", self.reason)
        # A folder of another repository does not take the place of the one of the shell.
        self.assert_blocked(f"env -C {self.other} {push}")
        self.assert_blocked(f"sudo -D {self.other} {push}")
        self.assert_allowed("cmd /c 'cd x && dir'")
        self.assert_allowed("cmd /c git push origin passed")

    def test_text_that_the_guard_cannot_read_does_not_end_the_check(self):
        close = "gh api -X PATCH repos/o/r/pulls/1 -f state=closed"
        for first in (
            'cmd //c "echo don\'t"',
            'powershell -c "Write-Host it\'s"',
            "cmd //c 'dir \"C:\\x y\\\"'",
            'env -S "it\'s"',
            'bash -c "echo don\'t"',
            'eval "echo don\'t"',
        ):
            self.assert_blocked(f"{first}; {close}")
            self.assert_blocked(f"{first}; gh api -X DELETE repos/o/r/git/refs/heads/x")
            # A text without a risky word: the rest of the line is judged on its own.
            self.assert_allowed(f"{first}; git push origin passed")
        for command in (
            'cmd //c "git push origin develop \'"',
            'powershell -c "gh pr merge 1; echo it\'s"',
            'env -S "gh pr merge 1 \'"',
            'bash -c "gh pr merge 1 \'"',
            "cmd //c \"gh api -X DELETE x '\"",
            "cmd //c \"gh api -f state=closed '\"",
        ):
            self.assert_blocked(command)
            self.assertIn("could not read", self.reason)

    def test_the_outer_quotes_of_a_cmd_line(self):
        for command in (
            "cmd //c '\"git push origin develop\"'",
            "cmd /s /c '\"git push origin develop\"'",
            "cmd /c '\"git\" push origin develop'",
            "cmd //c @git push origin develop",
            "cmd /d/c git push origin develop",
            "cmd /q/d/c 'gh pr merge 1'",
        ):
            self.assert_blocked(command)

    def test_what_a_wrapper_did_counts_for_the_rest_of_the_line(self):
        for wrapper in ("winpty", "start", "cmd //c", "pwsh -c", "env"):
            self.assert_blocked(f"{wrapper} git commit -m x && git push origin passed")

    def test_the_forms_of_options_and_names(self):
        push = "git push origin develop"
        for command in (
            "git.bat push origin develop",
            "git.com push origin develop",
            f"env -a x {push}",
            f"ionice --class 3 {push}",
            f"stdbuf --output L {push}",
            f"env -iS '{push}'",
            f"env -S '-i {push}'",
            f"env -S '-u X {push}'",
        ):
            self.assert_blocked(command)
        for command in (
            # PUSHD, POPD and EVAL are no builtins of the shell.
            f"pushd {self.other}; POPD; {push}",
            "EVAL 'git push origin develop'",
            "powershell -File 'gh pr merge 1.ps1'",
            "echo $'x; gh pr merge 1'",
        ):
            self.assert_allowed(command)
        self.assert_blocked(f"PUSHD {self.other}; {push}")
        self.assert_blocked("pwsh <<'EOF'\ngh pr merge 1\nEOF")
        self.assertIn("owner-only", self.reason)
        self.assert_blocked(f"pwsh -WorkingDirectory {self.repo} -c '{push}'", cwd=self.other)

    def test_the_stdin_body_of_a_wrapper_counts_for_the_rest_of_the_line(self):
        # cmd reads its commands from stdin without /c and with a bare /k, pwsh without a switch. What the
        # body does counts for the rest of the line.
        for wrapper in ("cmd", "cmd //k", "pwsh"):
            self.assert_blocked(f"{wrapper} <<'EOF'\ngit commit --allow-empty -m x\nEOF\ngit push origin passed")
        self.assert_allowed("cmd <<'EOF'\ngit log -1\nEOF\ngit push origin passed")
        self.assert_blocked("cmd <<'EOF'\ngit switch -c 4712\nEOF\ngh stack link 41 4712")
        self.assert_blocked("cmd <<'EOF'\ngh stack link 7 42\nEOF\ngh stack push")
        self.assertIn("changes the rows", self.reason)

    def test_a_cd_of_eval_moves_the_rest_of_the_line(self):
        # eval runs in this shell: after its cd the push is checked where the shell stands, like after a
        # plain cd (a foreign checkout is not this repository's).
        self.assert_allowed(f"eval 'cd {self.other}'; git push origin develop")
        self.assert_allowed(f"eval 'cd {self.other}'; git push origin passed")
        self.assert_blocked(f"eval 'cd {self.repo}/docs'; git push origin gone")
        # A cd that the guard cannot resolve leaves the directory unknown, so a push cannot pass.
        self.assert_blocked("eval 'cd gone-folder-here'; git push origin passed")
        self.assertIn("cannot follow the directory", self.reason)

    def test_normal_commands_behind_other_spellings(self):
        for command in (
            "git.exe status",
            "git.exe push origin passed",
            "winpty python x.py",
            "winpty git push origin passed",
            "cmd //c dir",
            "cmd /c 'dir C:\\x && git log'",
            "powershell -c \"Get-ChildItem\"",
            "powershell -NoProfile -ExecutionPolicy Bypass -Command 'git status'",
            "powershell -File x.ps1",
            "git commit -m 'winpty git push, cmd /c gh pr merge 1 and GIT.EXE push origin develop'",
            "cat GIT",
            "grep git.exe\\ push notes.txt",
            "grep 'git.exe push' notes.txt",
            "echo powershell -enc x",
            "env -u X git log",
            "powershell -ExecutionPolicy:Bypass -c 'git log'",
            "start notepad.exe",
            "pwsh -w Hidden -c 'git push origin passed'",
            "start " * 40 + "notepad.exe",
        ):
            self.assert_allowed(command)

    def test_the_wrapper_passes_the_answer_of_the_guard_on(self):
        path = os.environ["PATH"]
        for command, code in (("git push origin develop", 2), ("git push origin passed", 0), ("git log", 0)):
            call = {"tool_input": {"command": command}, "cwd": self.repo}
            self.assertEqual(code, self.code_of_wrapper(json.dumps(call).encode(), path), self.reason)
        # The stand-in shows that the call reaches Python as it came.
        seen = posixpath.join(self.root, "stdin-of-python")
        self.assertEqual(0, self.code_of_wrapper(b'{"a": "b\\n"}', self.path_with_python(f"cat >{shlex.quote(seen)}")))
        self.assertEqual(b'{"a": "b\\n"}\n', Path(seen).read_bytes())

    def test_the_wrapper_blocks_when_python_does_not_answer(self):
        empty = tempfile.mkdtemp(dir=self.root)
        broken = [empty] + [self.path_with_python(f"exit {code}") for code in (1, 49, 127)]
        risky = (
            b'{"tool_input": {"command": "git push"}}',
            b'{"tool_input": {"command": "x\\npush"}}',
            b'{"tool_input": {"command": "x\\tmerge\\r"}}',
            b"x\x00push",
            b"first line\nclose",
            b'{"tool_input": {"command": "gh api -X PATCH repos/o/r/security-advisories/GHSA-x"}}',
        )
        harmless = (b'{"tool_input": {"command": "git log"}}', b"pushed renewal", b"git_push", b"pu\x00sh", b"")
        for path in broken:
            for raw in risky:
                self.assertEqual(2, self.code_of_wrapper(raw, path), (raw, self.reason))
            for raw in harmless:
                self.assertEqual(0, self.code_of_wrapper(raw, path), (raw, self.reason))

    def test_the_wrapper_knows_the_risky_words_of_the_guard(self):
        words = re.search(r"^RISKY_WORDS='([^']+)'$", WRAPPER.read_text(encoding="utf-8"), re.MULTILINE)
        self.assertIsNotNone(words)
        self.assertEqual(guard_git.RISKY_WORDS.pattern, rf"\b({words[1]})\b")


if __name__ == "__main__":
    unittest.main()

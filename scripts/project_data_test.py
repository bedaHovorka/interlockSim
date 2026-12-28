#!/usr/bin/env python3
"""Tests of project_data.py. Run: python3 scripts/project_data_test.py

A fake `gh` answers from a small model of GitHub (issues and pull requests), so no test touches the
network. A runner puts it in the place of `gh` inside Python: a `#!` file does not start on Windows.
"""

import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "project_data.py")
sys.path.insert(0, os.path.dirname(SCRIPT))
sys.dont_write_bytecode = True  # The gate needs a clean tree.
import project_data

# Runs the script as `python project_data.py ...` does, with `gh` replaced by the fake.
RUNNER = '''
import runpy, subprocess, sys
real_run = subprocess.run
fake, script = sys.argv[1:3]
def run(command, *args, **kwargs):
    if command[0] == "gh":
        command = [sys.executable, fake, *command[1:]]
    return real_run(command, *args, **kwargs)
subprocess.run = run
sys.argv = sys.argv[2:]
runpy.run_path(script, run_name="__main__")
'''

FAKE_GH = '''import json, os, re, sys
world = json.load(open(os.environ["FAKE_WORLD"], encoding="utf-8"))
with open(os.environ["FAKE_WORLD"] + ".calls", "a", encoding="utf-8") as calls:
    calls.write(" ".join(sys.argv[1:3]) + "\\n")
args = dict(a.split("=", 1) for a in sys.argv if re.match(r"^(query|number|after|head|base)=", a))
if "above:pullRequests" in args["query"]:
    def part(field, name):
        nodes = [{"number": p["number"], "title": p["title"]} for p in world["pullRequest"].values()
                 if name and p[field] == name and p["state"] != "CLOSED"]
        return {"nodes": nodes[:2], "totalCount": len(nodes)}
    print(json.dumps({"data": {"repository": {
        "above": part("baseRefName", args["head"]), "under": part("headRefName", args.get("base")),
        "beside": part("baseRefName", args.get("base"))}}}))
    sys.exit(0)
query, number, after = args["query"], args["number"], int(args.get("after") or 0)
kind = "issue" if "issue(number" in query else "pullRequest"
item = world[kind].get(number)
if item is None or world.get("fail"):
    print("gh: Could not resolve to an item", file=sys.stderr)
    sys.exit(1)
if after and world.get("fail_page"):
    print("gh: HTTP 502", file=sys.stderr)
    sys.exit(1)
if world.get("not_json"):
    print("<html>")
    sys.exit(0)
SIZE = 100
if world.get("null"):
    print(json.dumps({"data": {"repository": None}}))
    sys.exit(0)
answer = {}
for name, value in item.items():
    if isinstance(value, list):
        page = value[after:after + SIZE]
        more = after + SIZE < len(value)
        answer[name] = {"nodes": page, "pageInfo": {"hasNextPage": more, "endCursor": str(after + SIZE)}}
    else:
        answer[name] = value
print(json.dumps({"data": {"repository": {kind: answer}}}))
'''

REPO = "bedaHovorka/interlockSim"


def ref(number, repo=REPO):
    return {"number": number, "repository": {"nameWithOwner": repo}}


class ProjectDataTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.base = Path(tmp.name)
        self.fake_gh = self.base / "fake_gh.py"
        self.fake_gh.write_text(FAKE_GH, encoding="utf-8")
        self.world = {"issue": {}, "pullRequest": {}}

    def issue(self, number, state="OPEN", labels=("agent",), milestone=None, body="", subs=()):
        self.world["issue"][str(number)] = {
            "number": number, "title": f"Issue {number}", "state": state, "body": body,
            "labels": [{"name": name} for name in labels],
            "milestone": {"title": milestone} if milestone else None,
            "closedByPullRequestsReferences": [], "timelineItems": [],
            "subIssues": [{"number": n, "subIssuesSummary": {"total": 0}} for n in subs],
        }

    def pull(self, number, closes=(), mentions=(), title=None, created="2026-12-23T00:00:00Z",
             merged="2026-12-24T00:00:00Z", state=None, draft=False, labels=("agent",),
             milestone=None, ci=("SUCCESS", 5), repo=REPO, base="develop"):
        head = {"statusCheckRollup": {"state": ci[0], "contexts": {"totalCount": ci[1]}} if ci else None}
        pull = {
            "number": number, "title": title or f"Change {number}",
            "state": state or ("MERGED" if merged else "OPEN"), "isDraft": draft,
            "createdAt": created, "mergedAt": merged, "baseRefName": base, "headRefName": f"branch-{number}",
            "labels": [{"name": name} for name in labels],
            "milestone": {"title": milestone} if milestone else None,
            "closingIssuesReferences": [ref(n) for n in closes],
            "commits": [{"commit": head}],
        }
        self.world["pullRequest"][str(number)] = pull
        brief = {key: pull[key] for key in ("number", "title", "state", "createdAt", "mergedAt")}
        brief["repository"] = {"nameWithOwner": repo}
        for n in closes:
            if str(n) in self.world["issue"]:
                self.world["issue"][str(n)]["closedByPullRequestsReferences"].append(ref(number))
        for n in {*closes, *mentions}:
            if str(n) in self.world["issue"]:
                self.world["issue"][str(n)]["timelineItems"].append({"source": brief})

    def run_script(self, *args):
        world = self.base / "world.json"
        world.write_text(json.dumps(self.world), encoding="utf-8")
        env = dict(os.environ, FAKE_WORLD=str(world))
        return subprocess.run(
            [sys.executable, "-c", RUNNER, self.fake_gh, SCRIPT, *map(str, args)],
            check=False, capture_output=True, encoding="utf-8", env=env,
        )

    def cell(self, out, name):
        """The value column of the line that starts with this name."""
        for line in out.splitlines():
            cells = [part.strip() for part in line.strip("|").split(" | ")]
            if cells[0] == name:
                return cells[1]
        self.fail(f"no line '{name}' in:\n{out}")

    # order

    def test_order_counts_linked_pulls_and_days(self):
        self.issue(1, state="CLOSED")
        self.issue(2, state="CLOSED")
        self.pull(10, closes=[1], created="2026-12-23T05:53:00Z", merged="2026-12-24T03:07:00Z")
        self.pull(11, closes=[1, 2], created="2026-12-23T18:20:00Z", merged="2026-12-24T03:07:30Z")
        result = self.run_script("order", 1, 2)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("2", self.cell(result.stdout, "Pull requests, counted"))
        self.assertEqual("0.9", self.cell(result.stdout, "Days, counted"))
        self.assertEqual("2026-12-23 05:53Z", self.cell(result.stdout, "First opened"))
        self.assertEqual("0 of 2", self.cell(result.stdout, "Issues open now"))

    def test_last_merge_is_the_latest_one_not_the_highest_number(self):
        self.issue(1, state="CLOSED")
        self.pull(10, closes=[1], created="2026-12-23T00:00:00Z", merged="2026-12-27T00:00:00Z")
        self.pull(11, closes=[1], created="2026-12-23T12:00:00Z", merged="2026-12-24T00:00:00Z")
        result = self.run_script("order", 1)
        self.assertEqual("2026-12-27 00:00Z", self.cell(result.stdout, "Last merge"))
        self.assertEqual("4.0", self.cell(result.stdout, "Days, counted"))

    def test_shared_pull_is_not_counted_and_names_the_other_issues(self):
        self.issue(1)
        self.pull(10, closes=[1])
        self.pull(18, closes=[1, 77], created="2026-11-01T00:00:00Z")
        result = self.run_script("order", 1)
        self.assertEqual("1", self.cell(result.stdout, "Pull requests, counted"))
        self.assertEqual("1.0", self.cell(result.stdout, "Days, counted"))
        self.assertIn("shared", result.stdout)
        self.assertIn("#77", result.stdout)

    def test_all_pages_of_a_large_pull_are_read(self):
        self.issue(1)
        self.issue(500)
        # Issue 500 is on the second page. If only page one was read, #18 would look complete.
        numbers = list(range(1, 101)) + [500]
        for n in numbers[1:100]:
            self.issue(n)
        self.pull(18, closes=numbers)
        result = self.run_script("order", *numbers[:100])
        self.assertEqual("0", self.cell(result.stdout, "Pull requests, counted"))
        self.assertIn("#500", result.stdout)

    def test_failed_page_gives_no_result(self):
        self.issue(1)
        self.pull(18, closes=[1, *range(200, 320)])
        self.world["fail_page"] = True
        result = self.run_script("order", 1)
        self.assertEqual(2, result.returncode)
        self.assertEqual("", result.stdout)
        self.assertIn("502", result.stderr)

    def test_pull_with_the_issue_in_its_title_but_no_link_is_unchecked(self):
        self.issue(1)
        self.pull(10, closes=[1])
        self.pull(12, mentions=[1], title="Docs (#9, #1)", merged="2026-12-25T00:00:00Z")
        self.pull(13, mentions=[1], title="Other (#12)")
        result = self.run_script("order", 1)
        self.assertEqual("1", self.cell(result.stdout, "Pull requests, counted"))
        self.assertEqual("2 (unchecked)", self.cell(result.stdout, "Pull requests with the not linked ones"))
        self.assertEqual("2.0 (unchecked)", self.cell(result.stdout, "Days with the not linked ones"))
        self.assertIn("Only mentioned, not counted: #13", result.stdout)

    def test_pull_of_another_repository_is_left_out(self):
        self.issue(1)
        self.pull(12, mentions=[1], title="Engine (#1)", repo="bedaHovorka/kdisco")
        result = self.run_script("order", 1)
        self.assertNotIn("#12", result.stdout)

    def test_open_pull_leaves_the_merge_open(self):
        self.issue(1)
        self.pull(10, closes=[1])
        self.pull(11, closes=[1], merged=None)
        result = self.run_script("order", 1)
        self.assertEqual("2", self.cell(result.stdout, "Pull requests, counted"))
        self.assertTrue(self.cell(result.stdout, "Last merge").startswith("open"))
        self.assertIn("to now", self.cell(result.stdout, "Days, counted"))

    def test_pull_closed_without_a_merge_is_not_counted(self):
        self.issue(1)
        self.pull(10, closes=[1], merged=None, state="CLOSED")
        result = self.run_script("order", 1)
        self.assertEqual("0", self.cell(result.stdout, "Pull requests, counted"))
        self.assertEqual("open", self.cell(result.stdout, "Days, counted"))
        self.assertIn("closed without a merge", result.stdout)

    def test_parent_stands_for_itself_and_its_sub_issues(self):
        self.issue(1876, state="CLOSED", subs=[1881, 1882, 1883])
        for n in (1881, 1882, 1883):
            self.issue(n, state="CLOSED")
        self.pull(1884, closes=[1876, 1881, 1882, 1883])
        self.pull(1885, closes=[1881])
        self.pull(1886, closes=[1882])
        self.pull(1887, closes=[1883])
        result = self.run_script("order", "--parent", 1876)
        self.assertEqual("4", self.cell(result.stdout, "Pull requests, counted"))
        self.assertIn("#1876, #1881, #1882, #1883", result.stdout)

    def test_sub_issues_of_a_sub_issue_are_named(self):
        self.issue(1, subs=[2])
        self.issue(2)
        self.world["issue"]["1"]["subIssues"][0]["subIssuesSummary"]["total"] = 3
        result = self.run_script("order", "--parent", 1)
        self.assertIn("#2 has 3 sub-issues of its own", result.stdout)

    def test_all_pages_of_mentions_and_sub_issues_are_read(self):
        subs = list(range(1000, 1105))
        self.issue(1, subs=subs)
        for n in subs:
            self.issue(n)
        for n in range(2000, 2101):
            self.pull(n, mentions=[1])
        self.pull(3000, mentions=[1], title="Last page (#1)")
        result = self.run_script("order", "--parent", 1)
        self.assertEqual("106", self.cell(result.stdout, "Issues in the list"))
        self.assertIn("not linked: #3000", result.stdout)

    def test_a_number_in_the_title_without_brackets_gets_its_own_line(self):
        self.issue(1)
        self.pull(12, mentions=[1], title="#1: new baseline")
        result = self.run_script("order", 1)
        self.assertIn("title names an issue of the list. Look at each: #12", result.stdout)

    def test_a_link_to_another_repository_is_not_our_issue(self):
        self.issue(1)
        self.pull(10, closes=[1])
        self.world["pullRequest"]["10"]["closingIssuesReferences"].append(ref(5, "bedaHovorka/kdisco"))
        result = self.run_script("order", 1)
        self.assertEqual("1", self.cell(result.stdout, "Pull requests, counted"))
        self.assertIn("#1, bedaHovorka/kdisco#5", result.stdout)

    def test_a_short_time_is_not_zero(self):
        self.issue(1)
        self.pull(10, closes=[1], created="2026-12-23T00:00:00Z", merged="2026-12-23T00:30:00Z")
        self.assertEqual("under 0.1", self.cell(self.run_script("order", 1).stdout, "Days, counted"))

    def test_a_gap_in_the_stack_shows_that_an_issue_is_missing(self):
        # Order 11 of Goal 9B: #1815 was added during the order, and the list did not hold it.
        for n in (1, 2, 3):
            self.issue(n)
        self.pull(10, closes=[1])
        self.pull(11, closes=[2], base="branch-10")
        self.pull(12, closes=[3], base="branch-11")
        for given, count, warned in (((1, 3), "2 (unchecked)", True), ((1,), "1 (unchecked)", True),
                                     ((3,), "1 (unchecked)", True), ((1, 2, 3), "3", False)):
            out = self.run_script("order", *given).stdout
            self.assertEqual(count, self.cell(out, "Pull requests, counted"))
            self.assertEqual(warned, "- #11 Change 11: closes #2" in out, given)
            self.assertEqual(warned, "WARNING" in out)

    def test_a_collecting_branch_gives_a_note_and_no_warning(self):
        self.issue(1)
        self.issue(2)
        self.pull(10, closes=[1])
        for n in range(20, 140):
            self.pull(n, closes=[2] if n == 20 else [n], base="branch-10")
        for given in (1, 2):  # the collecting pull request, and one of those that it collects
            out = self.run_script("order", given).stdout
            self.assertEqual("1", self.cell(out, "Pull requests, counted"))
            self.assertNotIn("WARNING", out)
            self.assertIn("120 pull requests go into the branch `branch-10`", out)

    # GitHub does not answer, wrong arguments

    def test_unknown_issue_and_broken_answers_are_no_result(self):
        self.assertEqual(2, self.run_script("order", 999).returncode)
        self.issue(1)
        self.world["not_json"] = True
        result = self.run_script("order", 1)
        self.assertEqual(2, result.returncode)
        self.assertEqual("", result.stdout)

    def test_a_crash_is_no_gap(self):
        self.issue(1)
        self.world["null"] = True
        self.assertEqual(2, self.run_script("order", 1).returncode)
        del self.world["null"]
        table = self.base / "table.md"
        table.write_bytes(b"| \xff |")
        self.assertEqual(2, self.run_script("status", 1, "--estimates", table).returncode)

    def test_wrong_arguments(self):
        for args in ((), ("order",), ("order", "abc"), ("order", "1", "--parent", "2"), ("check-pr", "1"),
                     ("nothing",)):
            self.assertEqual(64, self.run_script(*args).returncode, args)

    def test_only_reads(self):
        with self.assertRaises(project_data.NoAnswer):
            project_data.ask("mutation{closeIssue(input:{})}", "#1", number=1)
        self.issue(1)
        self.pull(10, closes=[1])
        self.run_script("order", 1)
        calls = (self.base / "world.json.calls").read_text(encoding="utf-8").splitlines()
        self.assertEqual({"api graphql"}, set(calls))

    # check-pr

    def test_check_pr_without_a_gap(self):
        self.issue(1, labels=["agent"], milestone="Goal 9C")
        self.pull(10, closes=[1], merged=None, draft=True, labels=["agent", "core"], milestone="Goal 9C")
        result = self.run_script("check-pr", 10, 1)
        self.assertEqual(0, result.returncode, result.stdout)
        self.assertIn("0 gaps", result.stdout)

    def test_check_pr_names_each_gap(self):
        self.issue(1, labels=["agent", "documentation"], milestone="Goal 9C")
        self.issue(2, labels=[])
        self.pull(10, closes=[1], merged=None, draft=False, labels=["agent"])
        result = self.run_script("check-pr", 10, 1, 2)
        self.assertEqual(1, result.returncode)
        for text in ("no link to #2", "not a draft", "label `documentation` of #1", "milestone `Goal 9C` of #1",
                     "#2 has no labels"):
            self.assertIn(text, result.stdout)
        self.assertIn("5 gaps", result.stdout)

    def test_check_pr_names_an_issue_that_nobody_asked_for(self):
        self.issue(1)
        self.pull(10, closes=[1, 3], merged=None, draft=True)
        result = self.run_script("check-pr", 10, 1)
        self.assertEqual(1, result.returncode)
        self.assertIn("also closes #3", result.stdout)

    def test_check_pr_accepts_one_of_several_milestones_and_says_so(self):
        self.issue(1, milestone="Goal 9B")
        self.issue(2, milestone="Goal 9C")
        self.pull(10, closes=[1, 2], merged=None, draft=True, milestone="Goal 9C")
        result = self.run_script("check-pr", 10, 1, 2)
        self.assertEqual(0, result.returncode, result.stdout)
        self.assertIn("different milestones: #1 Goal 9B, #2 Goal 9C", result.stdout)

    def test_check_pr_names_a_milestone_that_the_issue_does_not_have(self):
        self.issue(1)
        self.pull(10, closes=[1], merged=None, draft=True, milestone="Goal 9C")
        result = self.run_script("check-pr", 10, 1)
        self.assertIn("milestone `Goal 9C`, its issues have none", result.stdout)

    def test_check_pr_names_a_closed_pull_and_lists_a_gap_once(self):
        self.issue(1, labels=[])
        self.pull(10, closes=[1], merged=None, state="CLOSED")
        result = self.run_script("check-pr", 10, 1, 1)
        self.assertEqual(1, result.returncode)
        self.assertIn("closed without a merge", result.stdout)
        self.assertIn("2 gaps", result.stdout)

    # run-hours

    def test_run_hours_from_cycles(self):
        result = self.run_script(
            "run-hours", "--runs", "6:10", "--cycles", "300", "--seconds-per-cycle", "2:3",
            "--source", "runs=plan", "--source", "cycles=#1809", "--source", "seconds-per-cycle=#1809",
        )
        self.assertEqual("1.0 to 2.5", self.cell(result.stdout, "Run hours"))
        self.assertNotIn("unchecked", result.stdout)

    def test_run_hours_from_a_rate_without_a_source(self):
        result = self.run_script("run-hours", "--runs", "1", "--sim-seconds", "5400", "--rate", "0.2:0.25",
                                 "--source", "rate=#1448")
        self.assertEqual("6.0 to 7.5 (unchecked)", self.cell(result.stdout, "Run hours"))
        self.assertIn("runs: no source", result.stdout)

    def test_run_hours_refuses_bad_values(self):
        good = ["--cycles", "3", "--seconds-per-cycle", "2"]
        for args in (["--runs", "0", *good], ["--runs", "3:1", *good], ["--runs", "nan", *good], ["--runs", "2"],
                     ["--runs", "2", *good, "--rate", "1"], ["--runs", "2", *good, "--source", "speed=x"],
                     ["--runs", "2", *good, "--source", "cycles=a", "--source", "cycles=b"]):
            self.assertEqual(64, self.run_script("run-hours", *args).returncode, args)

    def test_run_hours_refuses_more_than_two_numbers(self):
        good = {"--runs": "2", "--cycles": "3", "--seconds-per-cycle": "2"}
        for option in good:
            args = [part for pair in (good | {option: "5:1:9"}).items() for part in pair]
            result = self.run_script("run-hours", *args)
            self.assertEqual(64, result.returncode, args)
            self.assertEqual("", result.stdout, args)

    def test_title_that_utf8_cannot_hold_is_still_printed(self):
        self.issue(1)
        self.world["issue"]["1"]["title"] = "half a pair \ud800"
        result = self.run_script("status", 1)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("half a pair \\ud800", result.stdout)

    def test_run_hours_from_recorded_windows(self):
        result = self.run_script("run-hours", "--windows", "12:05-12:36", "23:40-00:10", "--source", "windows=#1809")
        self.assertEqual("1.0", self.cell(result.stdout, "Run hours"))
        self.assertIn("sum of 61 min", result.stdout)
        self.assertIn("unchecked", self.run_script("run-hours", "--windows", "12:05-12:36").stdout)
        for args in (["--windows", "12:05"], ["--windows", "12:05-25:00"], ["--windows", "12:05-12:05"], ["--windows", "12:05-12:06", "--runs", "1"]):
            self.assertEqual(64, self.run_script("run-hours", *args).returncode, args)

    # status

    def test_status_shows_one_row_per_issue(self):
        self.issue(1, body="- [x] a\n- [ ] b\n```\n- [ ] code\n```\n> * [ ] c\n")
        self.issue(2, state="CLOSED")
        self.pull(10, closes=[1], merged=None, draft=True, ci=None)
        self.pull(11, closes=[2], ci=("FAILURE", 4))
        result = self.run_script("status", 1, 2)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("| #1 Issue 1 | open | 2 of 3 not ticked | #10 draft, no checks |", result.stdout)
        self.assertIn("| #2 Issue 2 | closed | no boxes | #11 merged, failure (4 checks) |", result.stdout)

    def test_status_names_the_group_of_each_pull(self):
        self.issue(1)
        self.pull(10, closes=[1, 9])
        self.pull(11, closes=[1], merged=None, state="CLOSED")
        self.pull(12, mentions=[1], title="Docs (#1)")
        out = self.run_script("status", 1).stdout
        self.assertIn("#10 (shared) merged", out)
        self.assertIn("#11 closed", out)
        self.assertIn("#12 merged, not linked (unchecked)", out)

    def test_status_shows_the_estimate_row_of_the_issue(self):
        table = self.base / "table.md"
        table.write_text(
            "| Work | Kind |\n|---|---|\n| #12 other | x |\n| #1 this | y |\n| Goal 3 | from #1 |\n", encoding="utf-8"
        )
        self.issue(1)
        result = self.run_script("status", 1, "--estimates", table)
        self.assertIn("| #1 this | y |", result.stdout)
        self.assertNotIn("other", result.stdout)
        self.assertNotIn("Goal 3", result.stdout)

    def test_status_shows_a_pull_that_only_names_the_issue_in_its_title(self):
        self.issue(1)
        self.pull(12, mentions=[1], title="#1: new baseline")
        self.assertIn("#12 merged, title names this issue (unchecked)",
                      self.run_script("status", 1).stdout)

    def test_a_deleted_repository_does_not_end_the_run(self):
        self.issue(1)
        self.pull(10, closes=[1])
        self.world["pullRequest"]["10"]["closingIssuesReferences"].append({"number": 90, "repository": None})
        self.world["issue"]["1"]["timelineItems"][0]["source"] = None
        result = self.run_script("order", 1)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("(deleted)#90", result.stdout)

    def test_a_pipe_in_a_title_does_not_break_the_table(self):
        self.issue(1)
        self.world["issue"]["1"]["title"] = "a | b"
        self.assertIn("#1 a \\| b |", self.run_script("status", 1).stdout)


if __name__ == "__main__":
    unittest.main()

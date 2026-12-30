#!/usr/bin/env python3
"""Tests of actions_housekeeping.py. Run: python3 scripts/actions_housekeeping_test.py

A runner puts a fake `gh` and a fake clock in the place of the real ones inside Python, so no test
touches the network or sleeps.
"""

import json
import os
import subprocess
import sys
import tempfile
import unittest
from datetime import UTC, datetime, timedelta
from pathlib import Path

SCRIPT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "actions_housekeeping.py")
sys.path.insert(0, os.path.dirname(SCRIPT))
sys.dont_write_bytecode = True  # The gate needs a clean tree.
import actions_housekeeping as housekeeping

# Runs the script as `python actions_housekeeping.py ...` does. The world file says what `gh` answers.
RUNNER = '''
import json, runpy, signal, subprocess, sys, time
path, script = sys.argv[1:3]
with open(path, encoding="utf-8") as file:
    world = json.load(file)
log = {"calls": [], "sleeps": []}
tried = {}
clock = [1000.0]

def save():
    with open(path + ".log", "w", encoding="utf-8") as file:
        json.dump(log, file)

def sleep(seconds):
    log["sleeps"].append(seconds)
    clock[0] += seconds

def run(command, **kwargs):
    log["calls"].append(command[1:])
    code, out, err = 0, "", ""
    if "DELETE" in command:
        run_id = command[-1].rsplit("/", 1)[1]
        answers = world["deletes"].get(run_id, [[204, {}, ""]])
        status, headers, body = answers.pop(0) if len(answers) > 1 else answers[0]
        if status == "interrupt":
            save()
            raise KeyboardInterrupt
        if status == "terminate":
            save()
            signal.raise_signal(signal.SIGTERM)
        if status == "crash":
            save()
            raise RuntimeError("boom")
        if status == "hang":
            save()
            raise subprocess.TimeoutExpired(command, 60)
        head = "".join(f"{name}: {value}\\r\\n" for name, value in headers.items())
        out = f"HTTP/2.0 {status} Text\\n{head}\\r\\n{body}"
        code = 0 if status < 300 else 1
        err = "" if status < 300 else f"gh: HTTP {status}"
    else:
        what = "repo" if command[1] == "repo" else command[-1].split("?")[0].rsplit("/", 1)[1]
        number = tried.get(what, 0)
        tried[what] = number + 1
        plan = world["fail"].get(what, [])
        # A call of `what` fails on its attempt number 0, 1, ...; "always" fails every attempt.
        if plan == "always" or number in plan:
            code, err = 1, "gh: HTTP 502"
        else:
            out = world["answers"][what]
    save()
    return subprocess.CompletedProcess(command, code, out, err)

subprocess.run = run
time.sleep = sleep
time.monotonic = time.time = lambda: clock[0]
sys.argv = sys.argv[2:]
runpy.run_path(script, run_name="__main__")
'''

NOW = datetime(2026, 12, 29, 12, 0, tzinfo=UTC)


def run_of(number, conclusion="success", days=40, branch="develop", workflow=1, status="completed"):
    return housekeeping.Run(number, workflow, branch, status, conclusion, NOW - timedelta(days=days))


def deleted(runs, refs=("develop",)):
    selected = housekeeping.select(runs, set(refs), NOW)
    return sorted(run.id for _, delete in selected.values() for run in delete)


class SelectionTest(unittest.TestCase):
    def test_green_is_deleted_only_when_older_than_30_days(self):
        runs = [run_of(1, days=30), run_of(2, days=30 + 1 / 86400)]
        self.assertEqual(deleted(runs, refs=()), [2])

    def test_red_is_deleted_only_when_older_than_7_days(self):
        runs = [run_of(1, "failure", days=7), run_of(2, "failure", days=7 + 1 / 86400)]
        self.assertEqual(deleted(runs, refs=()), [2])

    def test_newest_green_of_an_existing_branch_is_kept(self):
        self.assertEqual(deleted([run_of(1, days=50), run_of(2, days=40)]), [1])

    def test_a_young_green_run_is_the_newest_one(self):
        self.assertEqual(deleted([run_of(1, days=40), run_of(2, days=1)]), [1])

    def test_three_newest_red_runs_are_kept_over_all_results_together(self):
        runs = [run_of(1, "failure", 14), run_of(2, "cancelled", 13), run_of(3, "skipped", 12),
                run_of(4, "action_required", 11)]
        self.assertEqual(deleted(runs), [1])

    def test_every_red_result_is_red(self):
        results = ("failure", "timed_out", "startup_failure", "cancelled", "skipped", "action_required",
                   "neutral", "stale")
        runs = [run_of(number, result, days=8) for number, result in enumerate(results)]
        self.assertEqual(deleted(runs, refs=()), list(range(len(results))))

    def test_green_and_red_are_counted_apart(self):
        runs = [run_of(1, "success", 40), run_of(2, "failure", 9), run_of(3, "failure", 8)]
        self.assertEqual(deleted(runs), [])

    def test_each_workflow_and_each_branch_has_its_own_kept_runs(self):
        runs = [run_of(1, workflow=1), run_of(2, workflow=2), run_of(3, branch="v1.0")]
        self.assertEqual(deleted(runs, refs=("develop", "v1.0")), [])

    def test_a_deleted_branch_and_no_branch_get_no_exception(self):
        young = run_of(3, days=3, branch="gone")
        runs = [run_of(1, branch="gone"), run_of(2, branch=None), young]
        self.assertEqual(deleted(runs), [1, 2])

    def test_same_time_the_higher_id_is_newer(self):
        self.assertEqual(deleted([run_of(2), run_of(1)]), [1])

    def test_not_completed_and_unknown_results_are_never_deleted(self):
        runs = [run_of(1, None, status="in_progress"), run_of(2, None, status="queued"),
                run_of(3, "success", status="waiting"), run_of(4, None), run_of(5, "new_result")]
        self.assertEqual(deleted(runs, refs=()), [])


def item(number, conclusion="success", days=40, branch="gone", status="completed"):
    created = datetime.now(UTC) - timedelta(days=days)
    return {"id": number, "workflow_id": 1, "head_branch": branch, "status": status,
            "conclusion": conclusion, "created_at": f"{created:%Y-%m-%dT%H:%M:%SZ}"}


class ScriptTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.world_file = Path(tmp.name) / "world.json"
        self.answers = {"branches": [[{"name": "develop"}]], "tags": [[{"name": "v1.0"}]],
                        "repo": "o/from-gh\n"}
        # A list call of `what` fails on the attempts in the list, or on every attempt for "always".
        self.failing = {}
        self.deletes = {}
        self.runs([item(number) for number in (1, 2, 3)])

    def runs(self, items, total=None):
        total = len(items) if total is None else total
        self.answers["runs"] = [{"total_count": total, "workflow_runs": items}]

    def list_calls(self, what):
        """The recorded list calls of one kind (`runs`, `branches`, `tags`)."""
        return [call for call in self.log["calls"] if call[-1].endswith(f"{what}?per_page=100")]

    def script(self, *arguments, repository="o/n", env=None):
        answers = {name: value if isinstance(value, str) else json.dumps(value)
                   for name, value in self.answers.items()}
        self.world_file.write_text(
            json.dumps({"answers": answers, "fail": self.failing, "deletes": self.deletes}), encoding="utf-8")
        environment = {name: value for name, value in os.environ.items() if name != "GITHUB_REPOSITORY"}
        if repository:
            environment["GITHUB_REPOSITORY"] = repository
        done = subprocess.run(
            [sys.executable, "-c", RUNNER, str(self.world_file), SCRIPT, *arguments],
            capture_output=True, encoding="utf-8", env={**environment, **(env or {})}, check=False)
        log_file = Path(f"{self.world_file}.log")
        self.log = json.loads(log_file.read_text(encoding="utf-8")) if log_file.exists() else {
            "calls": [], "sleeps": []}
        return done

    def sent(self):
        """The ids of the delete requests."""
        return [int(call[-1].rsplit("/", 1)[1]) for call in self.log["calls"] if "DELETE" in call]

    def assert_no_result(self, done):
        self.assertEqual(done.returncode, 2, done.stdout + done.stderr)
        self.assertIn("nothing was deleted", done.stderr)
        self.assertEqual(self.sent(), [])

    def test_dry_run_counts_and_deletes_nothing(self):
        self.runs([item(1), item(2, "failure"), item(3, "failure", days=1), item(4, None, status="queued")])
        done = self.script()
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertRegex(done.stdout, r"green +1 +1 +0")
        self.assertRegex(done.stdout, r"red +2 +1 +1")
        self.assertIn("never deleted: 1", done.stdout)
        self.assertIn("dry run", done.stdout)
        self.assertEqual(self.sent(), [])

    def test_delete_sends_the_newest_first_with_a_pause(self):
        self.runs([item(1, days=40), item(2, days=60), item(3, days=50)])
        done = self.script("--delete")
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertEqual(self.sent(), [1, 3, 2])
        self.assertEqual(self.log["sleeps"], [1.0, 1.0])
        self.assertIn("deleted 3, already gone 0, failed 0, left for another run 0", done.stdout)

    def test_a_tag_keeps_its_newest_run(self):
        self.runs([item(1, branch="v1.0", days=50), item(2, branch="v1.0")])
        self.script("--delete")
        self.assertEqual(self.sent(), [1])

    def test_all_pages_are_read(self):
        self.answers["runs"] = [{"total_count": 2, "workflow_runs": [item(1, branch="b2")]},
                                {"total_count": 2, "workflow_runs": [item(2)]}]
        self.answers["branches"] = [[{"name": "develop"}], [{"name": "b2"}]]
        self.script("--delete")
        self.assertEqual(self.sent(), [2])
        lists = [call for call in self.log["calls"] if "DELETE" not in call]
        self.assertTrue(all("--paginate" in call and "--slurp" in call for call in lists), lists)

    def test_a_run_that_comes_twice_is_deleted_once(self):
        self.runs([item(1), item(1)], total=1)
        self.script("--delete")
        self.assertEqual(self.sent(), [1])

    def test_a_failed_list_gives_no_result(self):
        for what in ("runs", "branches", "tags"):
            with self.subTest(what):
                self.failing = {what: "always"}
                self.assert_no_result(self.script("--delete"))

    def test_a_partial_list_of_runs_gives_no_result(self):
        self.runs([item(1)], total=2)
        self.assert_no_result(self.script("--delete"))

    def test_a_list_call_that_fails_once_is_tried_again(self):
        self.failing = {"runs": [0]}
        done = self.script("--delete")
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertEqual(self.sent(), [3, 2, 1])
        self.assertEqual(len(self.list_calls("runs")), 2)
        self.assertEqual(self.log["sleeps"], [5.0, 1.0, 1.0])
        self.assertEqual(len(done.stderr.splitlines()), 1, done.stderr)
        self.assertIn("runs: gh: HTTP 502", done.stderr)
        self.assertIn("trying again", done.stderr)

    def test_a_list_call_that_fails_every_time_gives_no_result(self):
        self.failing = {"runs": "always"}
        done = self.script("--delete")
        self.assertEqual(done.returncode, 2, done.stdout + done.stderr)
        self.assertEqual(self.sent(), [])
        self.assertEqual(len(self.list_calls("runs")), 3)
        self.assertEqual(self.log["sleeps"], [5.0, 5.0])
        self.assertEqual(done.stderr.count("trying again"), 2)

    def test_an_unreadable_answer_is_not_tried_again(self):
        self.answers["runs"] = "<html>"
        done = self.script("--delete")
        self.assertEqual(done.returncode, 2, done.stdout + done.stderr)
        self.assertEqual(self.sent(), [])
        self.assertEqual(len(self.list_calls("runs")), 1)
        self.assertEqual(self.log["sleeps"], [])

    def test_no_branches_gives_no_result(self):
        self.answers["branches"] = [[]]
        self.assert_no_result(self.script("--delete"))

    def test_no_tags_is_a_result(self):
        self.answers["tags"] = [[]]
        self.assertEqual(self.script("--delete").returncode, 0)

    def test_an_unreadable_answer_gives_no_result(self):
        good = dict(self.answers)
        bad_id = item(1)
        bad_id["id"] = "soon"
        cases = (("runs", "<html>"), ("runs", []), ("runs", [{"message": "no"}]),
                 ("runs", [{"total_count": 1, "workflow_runs": [{"id": 1}]}]),
                 ("runs", [{"total_count": 1, "workflow_runs": [bad_id]}]),
                 ("branches", [{"message": "no"}]), ("tags", ""))
        for what, answer in cases:
            with self.subTest(what=what, answer=answer):
                self.answers = {**good, what: answer}
                self.assert_no_result(self.script("--delete"))

    def test_a_run_that_is_gone_is_no_failure(self):
        self.deletes = {"1": [[404, {}, "Not Found"]]}
        done = self.script("--delete")
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertIn("deleted 2, already gone 1, failed 0, left for another run 0", done.stdout)

    def test_one_failed_delete_gives_1_and_the_rest_goes_on(self):
        self.deletes = {"1": [[500, {}, "boom"]]}
        done = self.script("--delete")
        self.assertEqual(done.returncode, 1, done.stderr)
        self.assertEqual(self.sent(), [3, 2, 1])
        self.assertIn("delete of run 1 failed: 500", done.stderr)
        self.assertIn("deleted 2, already gone 0, failed 1, left for another run 1", done.stdout)

    def test_five_failures_in_a_row_stop(self):
        self.runs([item(number) for number in range(1, 9)])
        self.deletes = {str(n): [[403, {}, "Resource not accessible by integration"]] for n in range(1, 9)}
        done = self.script("--delete")
        self.assertEqual(done.returncode, 1, done.stderr)
        self.assertEqual(self.sent(), [8, 7, 6, 5, 4])
        self.assertIn("5 deletes failed in a row", done.stdout)

    def test_a_delete_that_hangs_is_a_failure(self):
        self.deletes = {"1": [["hang", {}, ""]]}
        done = self.script("--delete")
        self.assertEqual(done.returncode, 1, done.stderr)
        self.assertEqual(self.sent(), [3, 2, 1])

    def test_retry_after_is_obeyed(self):
        self.deletes = {"3": [[403, {"Retry-After": "30"}, ""], [204, {}, ""]]}
        done = self.script("--delete")
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertEqual(self.sent(), [3, 3, 2, 1])
        self.assertEqual(self.log["sleeps"][0], 30)

    def test_an_empty_primary_limit_waits_until_the_reset(self):
        headers = {"X-Ratelimit-Remaining": "0", "X-Ratelimit-Reset": "1500"}
        self.deletes = {"3": [[403, headers, "API rate limit exceeded"], [204, {}, ""]]}
        done = self.script("--delete")
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertEqual(self.log["sleeps"][0], 501)

    def test_a_secondary_limit_without_a_header_waits_longer_each_time(self):
        answer = [403, {}, "You have exceeded a secondary rate limit"]
        self.deletes = {"3": [answer, answer, [204, {}, ""]]}
        done = self.script("--delete")
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertEqual(self.log["sleeps"][:2], [60, 120])

    def test_a_limit_that_never_ends_stops_with_1(self):
        self.deletes = {"3": [[429, {}, ""]]}
        done = self.script("--delete")
        self.assertEqual(done.returncode, 1, done.stderr)
        self.assertEqual(self.sent(), [3] * 7)
        self.assertIn("still rate limited", done.stdout)

    def test_a_wait_beyond_the_time_limit_ends_cleanly(self):
        self.deletes = {"2": [[429, {"Retry-After": "3600"}, ""]]}
        done = self.script("--delete", "--max-minutes", "5")
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertEqual(self.sent(), [3, 2])
        self.assertEqual(self.log["sleeps"], [1.0])
        self.assertIn("left for another run 2", done.stdout)

    def test_the_time_limit_stops(self):
        done = self.script("--delete", "--max-minutes", "0.01")
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertEqual(self.sent(), [3])
        self.assertIn("--max-minutes is reached", done.stdout)

    def test_max_deletes_stops_cleanly(self):
        done = self.script("--delete", "--max-deletes", "2")
        self.assertEqual(done.returncode, 0, done.stderr)
        self.assertEqual(self.sent(), [3, 2])
        self.assertIn("left for another run 1", done.stdout)

    def test_progress_is_printed(self):
        self.runs([item(number) for number in range(1, 202)])
        done = self.script("--delete")
        self.assertIn("progress: 100 of 201", done.stdout)
        self.assertIn("progress: 200 of 201", done.stdout)

    def test_an_end_during_the_deletes_gives_2_and_prints_the_counts(self):
        cases = (("interrupt", "Interrupted"), ("terminate", "Interrupted"), ("crash", "The script failed"))
        for status, message in cases:
            with self.subTest(status):
                self.deletes = {"2": [[status, {}, ""]]}
                done = self.script("--delete")
                self.assertEqual(done.returncode, 2, done.stdout + done.stderr)
                self.assertIn(message, done.stderr)
                self.assertIn("deleted 1, already gone 0, failed 0, left for another run 2", done.stdout)
                self.assertNotIn("nothing was deleted", done.stdout + done.stderr)

    def test_runs_that_never_delete_do_not_block_the_newer_ones(self):
        self.runs([item(number, days=100) for number in range(1, 6)] + [item(number) for number in (6, 7, 8)])
        self.deletes = {str(number): [[500, {}, "boom"]] for number in range(1, 6)}
        done = self.script("--delete")
        self.assertEqual(done.returncode, 1, done.stderr)
        self.assertEqual(self.sent(), [8, 7, 6, 5, 4, 3, 2, 1])
        self.assertIn("deleted 3, already gone 0, failed 5", done.stdout)

    def test_an_unreadable_or_missing_rate_limit_header_counts_as_no_header(self):
        cases = (
            (429, {"Retry-After": "soon"}),
            (429, {"Retry-After": "inf"}),
            (429, {"Retry-After": "-5"}),
            (403, {"X-Ratelimit-Remaining": "0"}),
            (403, {"X-Ratelimit-Remaining": "0", "X-Ratelimit-Reset": "later"}),
        )
        for status, headers in cases:
            with self.subTest(headers=headers):
                self.deletes = {"3": [[status, headers, ""], [204, {}, ""]]}
                done = self.script("--delete")
                self.assertEqual(done.returncode, 0, done.stdout + done.stderr)
                self.assertEqual(self.log["sleeps"][0], 60)

    def test_where_the_repository_comes_from(self):
        cases = ((["--repo", "a/b"], "o/n", "a/b"), ([], "o/n", "o/n"), ([], None, "o/from-gh"))
        for arguments, variable, expected in cases:
            with self.subTest(expected):
                done = self.script(*arguments, repository=variable)
                self.assertEqual(done.returncode, 0, done.stderr)
                self.assertIn(f"{expected}: 3 runs", done.stdout)

    def test_no_repository_gives_no_result(self):
        self.failing = {"repo": "always"}
        self.assert_no_result(self.script("--delete", repository=None))

    def test_wrong_arguments_give_64_and_call_nothing(self):
        for arguments in (["--del"], ["--repo", "nonsense"], ["--repo", "a/b/c"], ["--max-deletes", "0"],
                          ["--max-deletes", "x"], ["--max-minutes", "nan"], ["--max-minutes", "-1"], ["x"]):
            with self.subTest(arguments):
                done = self.script("--delete", *arguments)
                self.assertEqual(done.returncode, 64, done.stderr)
                self.assertEqual(self.log["calls"], [])

    def test_usage_errors_are_plain_text(self):
        cases = ((["--repo", "../x"], "not OWNER/NAME"), (["--max-deletes", "x"], "not a whole number above 0"),
                 (["--max-deletes", "0"], "not a whole number above 0"),
                 (["--max-minutes", "x"], "not a number above 0"))
        for arguments, message in cases:
            with self.subTest(arguments):
                done = self.script(*arguments)
                self.assertEqual(done.returncode, 64, done.stderr)
                self.assertIn(message, done.stderr)
                self.assertNotIn("_", done.stderr.splitlines()[-1].partition(": ")[2])

    def test_dot_names_are_no_repository(self):
        for name in ("./n", "../n", "o/.", "o/.."):
            with self.subTest(name):
                done = self.script("--delete", "--repo", name)
                self.assertEqual(done.returncode, 64, done.stderr)
                self.assertEqual(self.log["calls"], [])
                self.assert_no_result(self.script("--delete", repository=name))

    def test_output_is_utf8_on_a_cp1252_console(self):
        self.deletes = {"1": [[500, {}, "větev"]]}
        done = self.script("--delete", env={"PYTHONIOENCODING": "cp1252"})
        self.assertEqual(done.returncode, 1, done.stderr)
        self.assertNotIn("Traceback", done.stderr)


if __name__ == "__main__":
    unittest.main()

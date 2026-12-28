#!/usr/bin/env python3
"""Tests of rebaseline_timeouts.py. Run: python3 scripts/rebaseline_timeouts_test.py

Each test builds a small checkout with Kotlin test sources and a folder of JUnit XML run sets. The
script refuses to run when an entry of its exclusion tables matches no annotation, so the checkout
holds a stub for each entry, made from the tables themselves.
"""

import csv
import os
import subprocess
import sys
import tempfile
import textwrap
import unittest
from collections import defaultdict
from pathlib import Path
from xml.sax.saxutils import quoteattr

SCRIPT = Path(__file__).resolve().parent / "rebaseline_timeouts.py"
sys.path.insert(0, str(SCRIPT.parent))
sys.dont_write_bytecode = True  # The gate needs a clean tree.
import rebaseline_timeouts as script

RUNS = ("r1", "r2", "r3", "r4")
SOURCES = {"core": "core/src/jvmTest/kotlin", "desktop-ui": "desktop-ui/src/test/kotlin"}
TASKS = {"core": "jvmTest", "desktop-ui": "test"}
# `relative_to` gives what it gives on Windows: a path that prints with `\`.
WINDOWS_PATHS = r"""
import pathlib, runpy, sys
real = pathlib.PurePath.relative_to
pathlib.PurePath.relative_to = lambda self, *a, **k: pathlib.PureWindowsPath(real(self, *a, **k).as_posix())
sys.argv = sys.argv[1:]
runpy.run_path(sys.argv[0], run_name="__main__")
"""
# Writes text as Python does on Windows when the caller names no line end.
WINDOWS_WRITE = r"""
import pathlib, runpy, sys
real = pathlib.Path.write_text
def write_text(self, data, encoding=None, errors=None, newline=None):
    return real(self, data, encoding, errors, "\r\n" if newline is None else newline)
pathlib.Path.write_text = write_text
sys.argv = sys.argv[1:]
runpy.run_path(sys.argv[0], run_name="__main__")
"""


def timeout(number, unit="SECONDS"):
    return f"@Timeout({number}, unit = TimeUnit.{unit})"


def function(name, *annotations):
    """One member of a class: its annotations and an empty test function."""
    return "".join(f"{line}\n" for line in annotations) + f"fun {name}() {{}}\n"


def kclass(name, *members, annotations=(), supertype=""):
    head = "".join(f"{line}\n" for line in annotations) + f"open class {name}{supertype} {{\n"
    return head + textwrap.indent("".join(members), "\t") + "}\n"


class RebaselineTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        base = Path(tmp.name)
        self.repo, self.timings, self.out = base / "repo", base / "timings", base / "out"
        # (module, classname) -> [(testcase name, {run: seconds}, skipped)]
        self.cases = defaultdict(list)
        self.overhead = {}  # (module, classname, run) -> seconds the suite took beyond its testcases
        self.stubs = self.write_stubs()
        self.case("pkg.AnyTest", "any()", 1)  # the baseline set must not be empty

    def write_stubs(self):
        """A stub for each table entry; returns the file of each."""
        members = defaultdict(list)
        for name in script.EXCLUDED_FILES:
            members[name].append(function("stub", "@Test", timeout(60)))
        for name, method in script.BUDGET_COUPLED:
            members[name].append(function(method, "@Test", timeout(30)))
        for name, method in script.JOIN_GUARD:
            members[name].append(function(f"`{method}`", "@Test", timeout(600)))
        return {
            name: self.source(name, kclass(Path(name).stem, *body), module="desktop-ui")
            for name, body in members.items()
        }

    def source(self, name, text, module="core", package="pkg"):
        path = self.repo / SOURCES[module] / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(f"package {package}\n\n{text}".encode())
        return path

    def case(self, classname, name, *seconds, module="core", skipped=False, runs=RUNS):
        """One testcase. One time holds for every run set; more times go to the run sets in order."""
        times = dict.fromkeys(runs, seconds[0]) if len(seconds) == 1 else dict(zip(runs, seconds))
        self.cases[(module, classname)].append((name, times, skipped))

    def write_timings(self):
        for run in RUNS:
            for (module, classname), cases in self.cases.items():
                here = [(name, times[run], skipped) for name, times, skipped in cases if run in times]
                total = sum(t for _, t, _ in here) + self.overhead.get((module, classname, run), 0)
                folder = self.timings / run / module / "build" / "test-results" / TASKS[module]
                folder.mkdir(parents=True, exist_ok=True)
                body = "".join(
                    f"<testcase classname={quoteattr(classname)} name={quoteattr(name)} time=\"{t}\">"
                    f"{'<skipped/>' if skipped else ''}</testcase>"
                    for name, t, skipped in here
                )
                (folder / f"TEST-{classname}.xml").write_text(
                    f'<?xml version="1.0" encoding="UTF-8"?><testsuite time="{total}">{body}</testsuite>',
                    encoding="utf-8",
                )

    def arguments(self, baseline="r1"):
        return ["--repo", self.repo, "--timings", self.timings, "--baseline-set", baseline, "--out", self.out]

    def run_python(self, *args, **env):
        # A file opened without an encoding stops the script, as cp1252 on Windows can.
        strict = ["-X", "warn_default_encoding", "-W", "error::EncodingWarning"]
        return subprocess.run(
            [sys.executable, *strict, *map(str, args)], check=False, capture_output=True, encoding="utf-8",
            env={**os.environ, **env},
        )

    def run_script(self, *more, **env):
        self.write_timings()
        return self.run_python(SCRIPT, *self.arguments(), *more, **env)

    def rows(self, *more):
        """The CSV of a successful run, by target."""
        result = self.run_script(*more)
        self.assertEqual(0, result.returncode, result.stderr)
        with open(self.out / "rebaseline.csv", newline="", encoding="utf-8") as fh:
            return {row["target"]: row for row in csv.DictReader(fh)}

    def assert_rows(self, rows, expected, *columns):
        for target, values in expected.items():
            self.assertEqual(values, tuple(rows[target][column] for column in columns), f"{target}: {rows[target]}")

    def snapshot(self):
        return {path: path.read_bytes() for path in self.repo.rglob("*") if path.is_file()}

    # parse

    def test_parses_seconds_minutes_class_method_and_nested(self):
        nested = kclass("Inner", function("deep", "@Test", "@Timeout(value = 45, unit = SECONDS)"), annotations=["@Nested"])
        self.source("SampleTest.kt", kclass(
            "SampleTest", function("`two words`", "@Test", timeout(3, "MINUTES")), nested,
            annotations=[timeout(2, "MINUTES")],
        ))
        rows = self.rows()
        self.assert_rows(rows, {
            "SampleTest": ("class", "120", "MINUTES"),
            "SampleTest#two words": ("method", "180", "MINUTES"),
            "SampleTest$Inner#deep": ("method", "45", "SECONDS"),
        }, "scope", "current_s", "unit")

    # mapping of testcases

    def test_maps_plain_display_parameterized_and_repeated_names(self):
        value = timeout(60)
        self.source("MapTest.kt", kclass(
            "MapTest",
            function("plain", "@Test", value),
            function("named", "@Test", '@DisplayName("a readable name")', value),
            function("templated", "@Test", '@DisplayName("limit $LIMIT holds")', value),
            function("custom", '@ParameterizedTest(name = "{index}: speed {0}")', value),
            function("repeated", "@RepeatedTest(2)", value),
        ))
        self.source("ParamTest.kt", kclass("ParamTest", function("standard", "@ParameterizedTest", value)))
        self.case("pkg.MapTest", "plain()[jvm]", 1)
        self.case("pkg.MapTest", "a readable name", 2)
        self.case("pkg.MapTest", "limit 7 holds", 3)
        self.case("pkg.MapTest", "1: speed 5", 4)
        self.case("pkg.MapTest", "2: speed 9", 4)
        self.case("pkg.MapTest", "repetition 1 of 2", 5)
        self.case("pkg.MapTest", "repetition 2 of 2", 5)
        self.case("pkg.ParamTest", "[1] fast", 6)
        rows = self.rows()
        self.assert_rows(rows, {
            "MapTest#plain": ("4", "1.000"),
            "MapTest#named": ("4", "2.000"),
            "MapTest#templated": ("4", "3.000"),
            "MapTest#custom": ("8", "4.000"),
            "MapTest#repeated": ("8", "5.000"),
            "ParamTest#standard": ("4", "6.000"),
        }, "samples", "p95_s")

    def test_ambiguous_name_gives_no_data(self):
        both = [function(name, "@ParameterizedTest", timeout(60)) for name in ("first", "second")]
        self.source("TwinTest.kt", kclass("TwinTest", *both))
        self.case("pkg.TwinTest", "[1] x", 1)
        rows = self.rows()
        self.assert_rows(rows, {"TwinTest#first": ("no-data", "60"), "TwinTest#second": ("no-data", "60")}, "action", "new_s")
        self.assertIn("matches 2 methods", rows["TwinTest#first"]["reason"])

    def test_unresolved_class_is_printed_also_outside_cp1252(self):
        self.case("pkg.P\u0159ejezdTest", "gone()", 1)
        result = self.run_script(PYTHONIOENCODING="cp1252")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("unresolved core pkg.P\u0159ejezdTest x4", result.stdout)

    def test_csv_names_a_windows_path_with_slashes(self):
        self.source("PathTest.kt", kclass("PathTest", function("one", "@Test", timeout(60))))
        self.write_timings()
        result = self.run_python("-c", WINDOWS_PATHS, SCRIPT, *self.arguments())
        self.assertEqual(0, result.returncode, result.stderr)
        text = (self.out / "rebaseline.csv").read_text(encoding="utf-8")
        self.assertIn(f"{SOURCES['core']}/PathTest.kt", text)
        self.assertNotIn("\\", text)

    def test_run_set_name_that_is_not_utf8_is_still_printed(self):
        self.write_timings()
        try:
            (self.timings / "r4").rename(self.timings / os.fsdecode(b"r\xff"))
        except (OSError, UnicodeError):
            self.skipTest("this file system takes only Unicode names")
        result = self.run_python(SCRIPT, *self.arguments())
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("r\\udcff", result.stdout)

    # rule

    def test_three_times_p95_with_floor_grid_and_never_raise(self):
        currents = {"floor": 60, "exact": 60, "grid": 60, "above": 30, "low": 10, "equal": 20, "long": 7200}
        times = {"floor": 1, "exact": 5, "grid": 7, "above": 15, "low": 1, "equal": 6, "long": 1500}
        self.source("RuleTest.kt", kclass(
            "RuleTest", *(function(name, "@Test", timeout(value)) for name, value in currents.items())
        ))
        for name, seconds in times.items():
            self.case("pkg.RuleTest", f"{name}()", seconds)
        rows = self.rows()
        self.assert_rows(rows, {
            "RuleTest#floor": ("10", "10", "lower"),
            "RuleTest#exact": ("15", "15", "lower"),
            "RuleTest#grid": ("30", "30", "lower"),
            "RuleTest#above": ("45", "30", "would-raise"),
            "RuleTest#low": ("10", "10", "keep"),
            "RuleTest#equal": ("20", "20", "keep"),
            "RuleTest#long": ("4800", "4800", "lower"),
        }, "proposal_s", "new_s", "action")

    def test_p95_leaves_out_one_slow_invocation_of_twenty(self):
        self.source("RankTest.kt", kclass("RankTest", function("often", "@RepeatedTest(5)", timeout(60))))
        for i in range(1, 6):
            self.case("pkg.RankTest", f"repetition {i} of 5", *([50, 2, 2, 2] if i == 1 else [2]))
        self.assert_rows(self.rows(), {"RankTest#often": ("20", "50.000", "2.000", "10")}, "samples", "max_s", "p95_s", "new_s")

    def test_class_value_follows_the_slowest_method_it_governs(self):
        self.source("BaseTest.kt", kclass("BaseTest", function("inherited", "@Test")))
        self.source("ClassTest.kt", kclass(
            "ClassTest",
            function("fast", "@Test"),
            function("own", "@Test", timeout(600)),
            kclass("Inner", function("deep", "@Test"), annotations=["@Nested"]),
            annotations=[timeout(10, "MINUTES")], supertype=" : BaseTest()",
        ))
        self.case("pkg.ClassTest", "fast()", 2)
        self.case("pkg.ClassTest", "own()", 100)
        self.case("pkg.ClassTest", "inherited()", 11)
        self.case("pkg.ClassTest$Inner", "deep()", 12)
        rows = self.rows()
        self.assert_rows(rows, {"ClassTest": ("ClassTest$Inner#deep", "12.000", "45")}, "slowest", "p95_s", "new_s")
        self.assert_rows(rows, {"ClassTest#own": ("100.000", "300")}, "p95_s", "new_s")

    def test_suite_overhead_counts_for_the_class_value(self):
        self.source("SetupTest.kt", kclass("SetupTest", function("quick", "@Test"), annotations=[timeout(600)]))
        self.case("pkg.SetupTest", "quick()", 1)
        self.overhead[("core", "pkg.SetupTest", "r2")] = 20
        self.assert_rows(self.rows(), {"SetupTest": ("SetupTest#<suite-overhead>", "20.000", "60")}, "slowest", "p95_s", "new_s")

    # too few samples

    def test_too_few_samples_give_no_data(self):
        self.source("FewTest.kt", kclass(
            "FewTest", *(function(name, "@Test", timeout(60)) for name in ("three", "skippedOnce", "other"))
        ))
        self.case("pkg.FewTest", "three()", *[1, 1, 1])
        self.case("pkg.FewTest", "skippedOnce()", *[1, 1, 1])
        self.case("pkg.FewTest", "skippedOnce()", 0, skipped=True)
        rows = self.rows()
        self.assert_rows(rows, {
            "FewTest#three": ("no-data", "3 samples", "60"),
            "FewTest#skippedOnce": ("no-data", "3 samples", "60"),
            "FewTest#other": ("no-data", "0 samples", "60"),
        }, "action", "reason", "new_s")

    def test_test_of_another_branch_tightens_nothing(self):
        self.source("BranchTest.kt", kclass("BranchTest", function("here", "@Test"), annotations=[timeout(600)]))
        self.case("pkg.BranchTest", "here()", 1)
        self.case("pkg.BranchTest", "elsewhere()", 100, runs=RUNS[1:])
        self.assert_rows(self.rows(), {"BranchTest": ("1.000", "10")}, "p95_s", "new_s")

    # exclusions

    def test_excluded_file_and_tags(self):
        heavy, ollama = '@Tag("heavy-test")', '@Tag("ollama-test")'
        self.source("TagTest.kt", kclass(
            "TagTest",
            function("heavy", "@Test", heavy, timeout(60)),
            function("model", "@Test", ollama, timeout(60)),
            annotations=[timeout(600)],
        ))
        self.source("HeavyClassTest.kt", kclass("HeavyClassTest", function("inside", "@Test", timeout(60)), annotations=[heavy]))
        for name in ("heavy()", "model()"):
            self.case("pkg.TagTest", name, 1)
        self.case("pkg.HeavyClassTest", "inside()", 1)
        rows = self.rows()
        for target in ("TagTest", "TagTest#heavy", "TagTest#model", "HeavyClassTest#inside"):
            self.assertEqual("excluded", rows[target]["action"], target)
        for name in script.EXCLUDED_FILES:
            self.assertIn("excluded file", rows[f"{Path(name).stem}#stub"]["reason"])

    def test_include_flags_bring_the_tables_back(self):
        self.source("ModelTest.kt", kclass("ModelTest", function("model", "@Test", '@Tag("ollama-test")', timeout(60))))
        self.case("pkg.ModelTest", "model()", 1)
        coupled = [f"{Path(name).stem}#{method}" for name, method in script.BUDGET_COUPLED]
        for name, method in script.BUDGET_COUPLED:
            self.case(f"pkg.{Path(name).stem}", f"{method}()", 1, module="desktop-ui")
        rows = self.rows()
        self.assertEqual({"excluded"}, {rows[target]["action"] for target in coupled})
        self.assertEqual("excluded", rows["ModelTest#model"]["action"])
        rows = self.rows("--include-coupled", "--include-ollama")
        self.assertEqual({"lower"}, {rows[target]["action"] for target in coupled})
        self.assertEqual("lower", rows["ModelTest#model"]["action"])

    # join guard

    def test_join_guard_keeps_the_timeout_above_the_wait(self):
        for name, method in script.JOIN_GUARD:
            self.case(f"pkg.{Path(name).stem}", f"{method}()", 1, module="desktop-ui")
        rows = self.rows()
        for (name, method), wait in script.JOIN_GUARD.items():
            row = rows[f"{Path(name).stem}#{method}"]
            floor = next(step for step in script.GRID if step > wait)
            self.assertEqual(str(floor), row["proposal_s"], row)
            self.assertEqual(str(min(600, floor)), row["new_s"], row)
            self.assertIn(f"join guard: in-body wait {wait} s", row["reason"])

    # dry run and --apply

    def lowered_source(self, newline="\n"):
        text = kclass(
            "ApplyTest",
            "// P\u0159ejezd: 60 is also a number here\n",
            function("seconds", "@Test", timeout(60)),
            function("toSeconds", "@Test", timeout(10, "MINUTES")),
            function("toMinutes", "@Test", timeout(10, "MINUTES")),
            function("kept", "@Test", timeout(10)),
        )
        path = self.source("ApplyTest.kt", text)
        path.write_bytes(path.read_bytes().replace(b"\n", newline.encode()))
        for name, seconds in {"seconds": 1, "toSeconds": 10, "toMinutes": 40, "kept": 1}.items():
            self.case("pkg.ApplyTest", f"{name}()", seconds)
        return path

    def expected_after_apply(self, before):
        old, new = timeout(10, "MINUTES"), (timeout(30), timeout(2, "MINUTES"))
        after = before.replace(timeout(60).encode(), timeout(10).encode())
        for value in new:
            after = after.replace(old.encode(), value.encode(), 1)
        return after

    def test_dry_run_writes_only_the_csv(self):
        self.lowered_source()
        before = self.snapshot()
        self.assertEqual("lower", self.rows()["ApplyTest#seconds"]["action"])
        self.assertEqual(before, self.snapshot())
        self.assertEqual(["rebaseline.csv"], [path.name for path in self.out.iterdir()])

    def test_apply_changes_only_the_numbers_and_units(self):
        path = self.lowered_source()
        before = self.snapshot()
        result = self.run_script("--apply")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("applied 3 rewrites in 1 files", result.stdout)
        self.assertEqual({**before, path: self.expected_after_apply(before[path])}, self.snapshot())

    def test_apply_keeps_the_line_ends_on_windows(self):
        for newline in ("\n", "\r\n"):
            with self.subTest(newline=newline):
                path = self.lowered_source(newline)
                before = path.read_bytes()
                self.write_timings()
                result = self.run_python("-c", WINDOWS_WRITE, SCRIPT, *self.arguments(), "--apply")
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual(self.expected_after_apply(before), path.read_bytes())

    # error exits

    def assert_refused(self, code, message, *args):
        before = self.snapshot()
        result = self.run_python(SCRIPT, *(args or [*self.arguments(), "--apply"]))
        self.assertEqual(code, result.returncode, result.stderr)
        self.assertIn(message, result.stderr)
        self.assertEqual(before, self.snapshot())

    def test_refuses_wrong_arguments(self):
        self.assert_refused(2, "required", "--repo", self.repo)

    def test_refuses_unknown_baseline_set(self):
        self.lowered_source()
        self.write_timings()
        self.assert_refused(1, "not one of the run sets", *self.arguments("r9"), "--apply")

    def test_refuses_too_few_run_sets(self):
        self.lowered_source()
        self.write_timings()
        (self.timings / "r4").rename(self.out)
        self.assert_refused(1, "need at least 4 run sets")

    def test_refuses_empty_baseline(self):
        self.lowered_source()
        for run in RUNS:
            (self.timings / run).mkdir(parents=True)
        self.assert_refused(1, "no <testcase> found")

    def test_refuses_a_checkout_without_timeouts(self):
        self.write_timings()
        self.repo = self.repo / "nowhere"
        self.assert_refused(1, "no @Timeout found")

    def test_refuses_a_table_entry_that_matches_nothing(self):
        self.lowered_source()
        self.write_timings()
        next(iter(self.stubs.values())).unlink()
        self.assert_refused(1, "matches no annotation")

    def test_refuses_unparsed_and_duplicate_annotations(self):
        forms = {"Unparsed @Timeout form": ["@Timeout(5)"], "Duplicate @Timeout": [timeout(5), timeout(6)]}
        for message, annotations in forms.items():
            with self.subTest(message=message):
                self.source("BadTest.kt", kclass("BadTest", function("bad", "@Test", *annotations)))
                self.write_timings()
                self.assert_refused(1, message)


if __name__ == "__main__":
    unittest.main()

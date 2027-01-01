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
SOURCES = {"core": "core/src/jvmTest/kotlin", "desktop-ui": "desktop-ui/src/test/kotlin",
           "dispatcher-agent": "dispatcher-agent/src/test/kotlin"}
TASKS = {"core": "jvmTest", "desktop-ui": "test", "dispatcher-agent": "test"}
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
# The writes named in FAILING_WRITES (counted from 1) stop in the middle, as on a full disk.
FAILING_WRITE = r"""
import itertools, os, pathlib, runpy, sys
real, count = pathlib.Path.write_bytes, itertools.count(1)
failing = os.environ["FAILING_WRITES"].split(",")
def write_bytes(self, data):
    if str(next(count)) in failing:
        real(self, data[:5])
        raise OSError(28, "No space left on device")
    return real(self, data)
pathlib.Path.write_bytes = write_bytes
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
            members[name].append(function(method, "@Test", timeout(600)))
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

    def test_each_module_has_its_own_floor(self):
        floors = {"core": 10, "desktop-ui": 180, "dispatcher-agent": 10}
        currents = {"long": 600, "short": 60}
        for module in floors:
            name = f"{module.title().replace('-', '')}Test"
            functions = [function(method, "@Test", timeout(value)) for method, value in currents.items()]
            self.source(f"{name}.kt", kclass(name, *functions), module=module)
            for method in currents:
                self.case(f"pkg.{name}", f"{method}()", 1, module=module)
        rows = self.rows()
        self.assert_rows(rows, {
            "CoreTest#long": ("10", "10", "lower"),
            "CoreTest#short": ("10", "10", "lower"),
            "DesktopUiTest#long": ("180", "180", "lower"),
            "DesktopUiTest#short": ("180", "60", "keep"),
            "DispatcherAgentTest#long": ("10", "10", "lower"),
            "DispatcherAgentTest#short": ("10", "10", "lower"),
        }, "proposal_s", "new_s", "action")
        # every invocation measures 1 s, so each module's proposal is clamped by its floor: name it
        for module, floor in floors.items():
            for method in currents:
                target = f"{module.title().replace('-', '')}Test#{method}"
                reason = rows[target]["reason"]
                self.assertIn(f"module floor: {floor} s", reason, f"{target}: {reason}")

    def test_apply_lowers_no_desktop_ui_value_below_the_floor(self):
        functions = [function(f"at{value}", "@Test", timeout(value)) for value in (20, 60, 180, 300)]
        path = self.source("FloorTest.kt", kclass("FloorTest", *functions), module="desktop-ui")
        for value in (20, 60, 180, 300):
            self.case("pkg.FloorTest", f"at{value}()", 1, module="desktop-ui")
        before = path.read_text(encoding="utf-8")
        result = self.run_script("--apply")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(before.replace(timeout(300), timeout(180)), path.read_text(encoding="utf-8"))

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

    # a value that is no literal

    def test_constant_value_is_never_rewritten_and_keeps_its_samples(self):
        values = {
            "plain": "value = GUARD_SECONDS", "positional": "GUARD_SECONDS", "product": "value = Other.GUARD * 2",
            "sum": "value = CHILD_SECONDS + 30", "quotient": "value = CHILD_SECONDS / 2",
        }
        functions = [
            function(name, "@Test", f"@Timeout({value}, unit = TimeUnit.SECONDS)") for name, value in values.items()
        ]
        path = self.source("ConstantTest.kt", kclass(
            "ConstantTest", *functions, function("quick", "@Test"), annotations=[timeout(600)]
        ))
        for name in values:
            self.case("pkg.ConstantTest", f"{name}()", 100)
        self.case("pkg.ConstantTest", "quick()", 1)
        before = path.read_text(encoding="utf-8")
        rows = self.rows("--apply")
        for name in values:
            self.assert_rows(rows, {f"ConstantTest#{name}": ("constant", "4", "", "")}, "action", "samples", "current_s", "new_s")
        self.assert_rows(rows, {"ConstantTest": ("1.000", "10")}, "p95_s", "new_s")
        self.assertEqual(before.replace(timeout(600), timeout(10)), path.read_text(encoding="utf-8"))

    def test_summary_counts_constant_values(self):
        self.source("ConstantTest.kt", kclass(
            "ConstantTest", function("one", "@Test", "@Timeout(GUARD, unit = TimeUnit.SECONDS)")
        ))
        result = self.run_script()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("'constant': 1", result.stdout)
        self.assertIn("constant x1", result.stdout)

    # annotation layouts

    def test_apply_rewrites_an_annotation_over_several_lines(self):
        for newline in ("\n", "\r\n"):
            with self.subTest(newline=newline):
                value = "@Timeout(\n\tvalue = 10,\n\tunit = TimeUnit.MINUTES,\n)"
                path = self.source("LinesTest.kt", kclass(
                    "LinesTest", function("one", "@Test", value), function("two", "@Test", timeout(60))
                ))
                path.write_bytes(path.read_bytes().replace(b"\n", newline.encode()))
                before = path.read_bytes()
                self.cases.pop(("core", "pkg.LinesTest"), None)
                self.case("pkg.LinesTest", "one()", 10)
                self.case("pkg.LinesTest", "two()", 1)
                result = self.run_script("--apply")
                self.assertEqual(0, result.returncode, result.stderr)
                expected = before.replace(b"value = 10,", b"value = 30,").replace(b"MINUTES", b"SECONDS")
                self.assertEqual(expected.replace(b"(60,", b"(10,"), path.read_bytes())

    def test_apply_skips_a_string_that_names_a_timeout(self):
        # The first "@Timeout" of this line stands in a string: the rewrite must land on the
        # annotation of the line, never on the word inside the string.
        value = f'@DisplayName("no @Timeout here") {timeout(60)}'
        odd = self.source("OddTest.kt", kclass("OddTest", function("odd", "@Test", value)))
        fine = self.source("ZFineTest.kt", kclass("ZFineTest", function("fine", "@Test", timeout(60))))
        self.case("pkg.OddTest", "no @Timeout here", 1)
        self.case("pkg.ZFineTest", "fine()", 1)
        before = odd.read_bytes()
        result = self.run_script("--apply")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("applied 2 rewrites in 2 files", result.stdout)
        self.assertEqual(before.replace(b"(60,", b"(10,"), odd.read_bytes())
        self.assertIn(timeout(10), fine.read_text(encoding="utf-8"))

    def test_a_string_timeout_before_the_annotation_is_no_value(self):
        # A same-line string can hold a valid-looking @Timeout: the run reads the value of the
        # annotation of the line, never the one inside the string.
        value = f'@DisplayName("skip @Timeout(60) here") {timeout(30)}'
        self.source("StrTest.kt", kclass("StrTest", function("timed", "@Test", value)))
        self.case("pkg.StrTest", "skip @Timeout(60) here", 1)
        self.assert_rows(self.rows(), {"StrTest#timed": ("30", "10")}, "current_s", "new_s")

    def test_apply_rewrites_only_the_annotation_of_the_line(self):
        # This string holds a unit-complete @Timeout too: the rewrite must still reach the annotation
        # of the line and leave the string alone.
        value = f'@DisplayName("note @Timeout(60, unit = TimeUnit.SECONDS) here") {timeout(30)}'
        path = self.source("StrTest.kt", kclass("StrTest", function("timed", "@Test", value)))
        self.case("pkg.StrTest", "note @Timeout(60, unit = TimeUnit.SECONDS) here", 1)
        before = path.read_text(encoding="utf-8")
        result = self.run_script("--apply")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(before.replace(timeout(30), timeout(10)), path.read_text(encoding="utf-8"))

    def test_annotation_on_the_line_of_its_declaration(self):
        value = timeout(60)
        self.source("InlineTest.kt", kclass(
            "InlineTest",
            f"@Test {value} fun single() = check(true)\n",
            f"@Test {value} fun braces() {{\n\tcheck(true)\n}}\n",
            f'@Test @DisplayName("a (name") {value} /* why */ fun `two words`() = Unit\n',
            function("after", "@Test"),
            f"@Nested {timeout(30)} inner class Inner {{\n\t@Test fun deep() = Unit\n}}\n",
        ))
        for name in ("single()", "braces()", "a (name", "after()"):
            self.case("pkg.InlineTest", name, 1)
        self.case("pkg.InlineTest$Inner", "deep()", 1)
        rows = self.rows()
        self.assert_rows(rows, {
            "InlineTest#single": ("60", "4"),
            "InlineTest#braces": ("60", "4"),
            "InlineTest#two words": ("60", "4"),
            "InlineTest$Inner": ("30", "4"),
        }, "current_s", "samples")
        self.assertNotIn("InlineTest#after", rows)

    def test_a_declaration_behind_a_raw_string_annotation_hides_nothing(self):
        source = '@CsvSource(textBlock = """\n\ta\n\t""") fun table(x: String) = Unit\n'
        self.source("TextTest.kt", kclass(
            "TextTest", "@ParameterizedTest\n" + source, function("next", "@Test", timeout(60))
        ))
        self.case("pkg.TextTest", "next()", 1)
        self.assert_rows(self.rows(), {"TextTest#next": ("60", "4")}, "current_s", "samples")

    def test_a_comment_behind_an_annotation_keeps_it_for_the_next_line(self):
        self.source("NoteTest.kt", kclass(
            "NoteTest", function("noted", "@Test", f"{timeout(60)} // hang guard", "@Tag(\"a\") /* b */")
        ))
        self.case("pkg.NoteTest", "noted()", 1)
        self.assert_rows(self.rows(), {"NoteTest#noted": ("60", "4")}, "current_s", "samples")

    # units and encodings

    def static_import_source(self, *members):
        imports = "import java.util.concurrent.TimeUnit.MINUTES\nimport org.junit.jupiter.api.Test\n\n"
        return self.source("UnitTest.kt", imports + kclass("UnitTest", *members))

    def test_apply_keeps_a_statically_imported_unit_compilable(self):
        path = self.static_import_source(function("one", "@Test", "@Timeout(10, unit = MINUTES)"))
        self.case("pkg.UnitTest", "one()", 10)
        before = path.read_text(encoding="utf-8")
        self.assert_rows(self.rows("--apply"), {"UnitTest#one": ("600", "30", "MINUTES")}, "current_s", "new_s", "unit")
        expected = before.replace("import java.util.concurrent.TimeUnit.MINUTES\n", "").replace(
            "(10, unit = MINUTES)", "(30, unit = java.util.concurrent.TimeUnit.SECONDS)"
        )
        self.assertEqual(expected, path.read_text(encoding="utf-8"))

    def test_apply_keeps_an_import_that_is_still_used(self):
        path = self.static_import_source(
            function("one", "@Test", "@Timeout(10, unit = MINUTES)"),
            function("two", "@Test", "@Timeout(10, unit = MINUTES)"),
        )
        self.case("pkg.UnitTest", "one()", 10)
        self.case("pkg.UnitTest", "two()", 40)
        self.rows("--apply")
        text = path.read_text(encoding="utf-8")
        self.assertIn("import java.util.concurrent.TimeUnit.MINUTES\n", text)
        self.assertIn("(2, unit = MINUTES)", text)

    def test_apply_keeps_a_fully_qualified_unit(self):
        value = "@Timeout(10, unit = java.util.concurrent.TimeUnit.MINUTES)"
        path = self.source("FullTest.kt", kclass("FullTest", function("one", "@Test", value)))
        self.case("pkg.FullTest", "one()", 10)
        self.rows("--apply")
        self.assertIn("(30, unit = java.util.concurrent.TimeUnit.SECONDS)", path.read_text(encoding="utf-8"))

    def test_a_file_with_a_bom_keeps_its_package_and_its_bom(self):
        path = self.source("BomTest.kt", "")
        path.write_bytes(b"\xef\xbb\xbfpackage pkg\n\n" + kclass(
            "BomTest", function("one", "@Test", timeout(60))
        ).encode())
        before = path.read_bytes()
        self.case("pkg.BomTest", "one()", 1)
        self.assert_rows(self.rows("--apply"), {"BomTest#one": ("4", "10")}, "samples", "new_s")
        self.assertEqual(before.replace(b"(60,", b"(10,"), path.read_bytes())

    # --apply writes all files or none

    def two_lowered_files(self):
        paths = []
        for name in ("FirstTest", "SecondTest"):
            paths.append(self.source(f"{name}.kt", kclass(name, function("one", "@Test", timeout(60)))))
            self.case(f"pkg.{name}", "one()", 1)
        self.write_timings()
        return paths

    def test_apply_writes_nothing_when_a_file_is_read_only(self):
        if getattr(os, "geteuid", lambda: 1)() == 0:
            self.skipTest("root can write a read-only file")
        _, second = self.two_lowered_files()
        second.chmod(0o444)
        self.addCleanup(second.chmod, 0o644)
        self.assert_refused(2, "nothing was written")
        self.assertIn(second.as_posix(), self.run_python(SCRIPT, *self.arguments(), "--apply").stderr)

    def apply_with_failing_writes(self, writes):
        return self.run_python("-c", FAILING_WRITE, SCRIPT, *self.arguments(), "--apply", FAILING_WRITES=writes)

    def test_apply_restores_the_files_when_a_write_fails(self):
        _, second = self.two_lowered_files()
        before = self.snapshot()
        result = self.apply_with_failing_writes("2")
        self.assertEqual(2, result.returncode, result.stderr)
        self.assertIn(second.as_posix(), result.stderr)
        self.assertIn("all files are as before", result.stderr)
        self.assertNotIn("applied", result.stdout)
        self.assertEqual(before, self.snapshot())

    def test_apply_names_a_file_that_it_cannot_restore(self):
        first, second = self.two_lowered_files()
        before = first.read_bytes()
        # Write 1 is the first file, 2 the second one, 3 restores the first, 4 the second.
        result = self.apply_with_failing_writes("2,4")
        self.assertEqual(2, result.returncode, result.stderr)
        self.assertIn(f"NOT restored, restore by hand: {second.as_posix()}", result.stderr)
        self.assertEqual(before, first.read_bytes())

    # messages

    def test_names_the_csv_that_it_wrote(self):
        result = self.run_script()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn((self.out / "rebaseline.csv").as_posix(), result.stdout)

    def test_an_error_name_is_printed_outside_cp1252_too(self):
        # The refusal names the baseline set on stderr: a console that cannot encode it must not crash.
        self.write_timings()
        result = self.run_python(SCRIPT, *self.arguments("ř-set"), "--apply", PYTHONIOENCODING="cp1252")
        self.assertEqual(2, result.returncode, result.stderr)
        # The stderr is reconfigured like the stdout (utf-8), so the name prints literally.
        self.assertIn("ř-set", result.stderr)

    def test_refuses_a_missing_timings_folder_by_its_path(self):
        self.lowered_source()
        self.assert_refused(2, f"no folder of run sets at --timings {self.timings.as_posix()}")

    def test_a_paren_in_a_comment_or_a_character_hides_no_later_annotation(self):
        value = timeout(60)
        self.source("ParenTest.kt", kclass(
            "ParenTest",
            function("noted", "@Test", f"{value} // see (a"),
            function("block", "@Test", f"{value} /* ( */"),
            function("chars", "@ParameterizedTest", "@ValueSource(chars = ['('])", value),
            function("split", "@ParameterizedTest", '@CsvSource(\n\t"a", // )\n\t"b",\n)', value),
            function("last", "@Test", value),
        ))
        self.case("pkg.ParenTest", "last()", 1)
        rows = self.rows()
        for name in ("noted", "block", "chars", "split", "last"):
            self.assertIn(f"ParenTest#{name}", rows)

    # error exits

    def assert_refused(self, code, message, *args):
        before = self.snapshot()
        result = self.run_python(SCRIPT, *(args or [*self.arguments(), "--apply"]))
        self.assertEqual(code, result.returncode, result.stderr)
        self.assertIn(message, result.stderr)
        self.assertEqual(before, self.snapshot())

    def test_refuses_wrong_arguments(self):
        self.assert_refused(64, "required", "--repo", self.repo)
        self.lowered_source()
        self.write_timings()
        self.assert_refused(64, "unrecognized arguments: --appl", *self.arguments(), "--appl")

    def test_refuses_unknown_baseline_set(self):
        self.lowered_source()
        self.write_timings()
        self.assert_refused(2, "not one of the run sets", *self.arguments("r9"), "--apply")

    def test_refuses_too_few_run_sets(self):
        self.lowered_source()
        self.write_timings()
        (self.timings / "r4").rename(self.out)
        self.assert_refused(2, "need at least 4 run sets")

    def test_refuses_empty_baseline(self):
        self.lowered_source()
        for run in RUNS:
            (self.timings / run).mkdir(parents=True)
        self.assert_refused(2, "no <testcase> found")

    def test_refuses_a_checkout_without_timeouts(self):
        self.write_timings()
        self.repo = self.repo / "nowhere"
        self.assert_refused(2, "no @Timeout found")

    def test_refuses_a_table_entry_that_matches_nothing(self):
        self.lowered_source()
        self.write_timings()
        next(iter(self.stubs.values())).unlink()
        self.assert_refused(2, "matches no annotation")

    def test_refuses_unparsed_and_duplicate_annotations(self):
        unparsed = "Unparsed @Timeout form"
        forms = [
            (unparsed, ["@Timeout(5)"]),
            (unparsed, ["@Timeout(GUARD)"]),
            (unparsed, ["@Timeout(60L, unit = TimeUnit.SECONDS)"]),
            (unparsed, ["@Timeout(60 * 2, unit = TimeUnit.SECONDS)"]),
            (unparsed, ["@Timeout(\n\t// why\n\t60, unit = TimeUnit.SECONDS)"]),
            ("Duplicate @Timeout", [timeout(5), timeout(6)]),
        ]
        for message, annotations in forms:
            with self.subTest(annotations=annotations):
                self.source("BadTest.kt", kclass("BadTest", function("bad", "@Test", *annotations)))
                self.write_timings()
                self.assert_refused(2, message)

    def test_refuses_broken_xml_by_its_path(self):
        self.lowered_source()
        self.write_timings()
        broken = self.timings / "r2" / "core" / "build" / "test-results" / "jvmTest" / "TEST-broken.xml"
        broken.write_text("<testsuite>", encoding="utf-8")
        self.assert_refused(2, f"not readable as XML: {broken.as_posix()}")

    def test_a_crash_is_no_result(self):
        self.lowered_source().write_bytes(b"\xff")
        self.write_timings()
        self.assert_refused(2, "UnicodeDecodeError")

if __name__ == "__main__":
    unittest.main()

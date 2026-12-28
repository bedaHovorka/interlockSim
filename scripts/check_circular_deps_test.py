#!/usr/bin/env python3
"""Tests of check_circular_deps.sh. Run: python3 scripts/check_circular_deps_test.py

The script finds the sources beside its own folder, so each test copies it into a made-up repository.
"""

import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent / "check_circular_deps.sh"
OBJECTS = "core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/objects"
PREFIX = "import cz.vutbr.fit.interlockSim.objects."
PACKAGES = ("cells", "paths", "tracks")


class CircularDepsTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.repo = Path(tmp.name) / "a repo"
        (self.repo / "scripts").mkdir(parents=True)
        shutil.copy(SCRIPT, self.repo / "scripts")
        for package in PACKAGES:
            self.source(package, f"{package}/Own.kt", PREFIX + f"{package}.Sibling", PREFIX + "core.Base")

    def source(self, package, name, *lines):
        path = self.repo / OBJECTS / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(f"package {package}\n\n" + "\n".join(lines) + "\n", encoding="utf-8")

    def run_script(self, start=None, script=None, stdout=subprocess.PIPE, **env):
        return subprocess.run(
            [shutil.which("bash"), script or (self.repo / "scripts" / SCRIPT.name).as_posix()],
            check=False, stdout=stdout, stderr=subprocess.PIPE, encoding="utf-8", cwd=start or self.repo,
            env={**os.environ, **env},
        )

    def test_no_such_import_exits_zero(self):
        result = self.run_script()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("No circular dependencies detected", result.stdout)

    def test_each_forbidden_import_is_counted_and_named(self):
        self.source("cells", "cells/Part.kt", PREFIX + "tracks.TrackBlock")
        self.source("paths", "paths/deeper/Path.kt", PREFIX + "cells.InOut", PREFIX + "tracks.*")
        self.source("tracks", "tracks/Track.kt", PREFIX + "paths.Route", "// " + PREFIX + "cells.Only")
        result = self.run_script()
        self.assertEqual(1, result.returncode, result.stderr)
        for line in (
            "cells/ -> paths/ or tracks/: 1 violations",
            "paths/ -> cells/ or tracks/: 2 violations",
            "tracks/ -> cells/ or paths/: 1 violations",
            "found: 4 violations",
            f"{OBJECTS}/paths/deeper/Path.kt:3:{PREFIX}cells.InOut",
        ):
            self.assertIn(line, result.stdout)

    def test_works_from_any_start_folder(self):
        self.source("cells", "cells/Part.kt", PREFIX + "paths.Route")
        result = self.run_script(start=self.repo.parent)
        self.assertEqual(1, result.returncode, result.stderr)

    def test_cdpath_does_not_change_the_result(self):
        result = self.run_script(script=f"scripts/{SCRIPT.name}", CDPATH=self.repo.as_posix())
        self.assertEqual(0, result.returncode, result.stderr)

    def test_search_that_fails_exits_two(self):
        stand_in = self.repo / "bin"
        stand_in.mkdir()
        (stand_in / "grep").write_text("#!/bin/sh\nexit 2\n", encoding="utf-8", newline="\n")
        (stand_in / "grep").chmod(0o755)
        # PATH is set inside bash: a Windows launcher of bash puts its own folders first.
        result = subprocess.run(
            [shutil.which("bash"), "-c", 'PATH="$PWD/bin:$PATH" exec "$BASH" "$0"', f"scripts/{SCRIPT.name}"],
            check=False, capture_output=True, encoding="utf-8", cwd=self.repo,
        )
        self.assertEqual(2, result.returncode, result.stdout + result.stderr)
        self.assertIn("grep ended with 2", result.stderr)

    @unittest.skipUnless(os.path.exists("/dev/full"), "no /dev/full on this system")
    def test_report_that_cannot_be_written_exits_two(self):
        for imports in ([], [PREFIX + "paths.Route"]):
            with self.subTest(imports=imports), open("/dev/full", "w", encoding="utf-8") as full:
                self.source("cells", "cells/Part.kt", *imports)
                result = self.run_script(stdout=full)
                self.assertEqual(2, result.returncode, result.stderr)

    def test_missing_folder_exits_two(self):
        for package in PACKAGES:
            with self.subTest(package=package):
                folder = self.repo / OBJECTS / package
                folder.rename(self.repo / "away")
                result = self.run_script()
                (self.repo / "away").rename(folder)
                self.assertEqual(2, result.returncode, result.stdout)
                self.assertIn("folder not found: ", result.stderr)
                self.assertIn(package, result.stderr)
                self.assertEqual("", result.stdout)


if __name__ == "__main__":
    unittest.main()

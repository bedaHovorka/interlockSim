#!/usr/bin/env python3
"""Tests of check_circular_deps.sh. Run: python3 scripts/check_circular_deps_test.py

The script finds the sources beside its own folder, so each test copies it into a made-up repository.
"""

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

    def run_script(self, start=None):
        return subprocess.run(
            [shutil.which("bash"), (self.repo / "scripts" / SCRIPT.name).as_posix()],
            check=False, capture_output=True, encoding="utf-8", cwd=start or self.repo,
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

#!/usr/bin/env python3
"""Tests of memory_check.py. Run: python3 .claude/skills/retrospective/memory_check_test.py"""

import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

CHECK = os.path.join(os.path.dirname(os.path.abspath(__file__)), "memory_check.py")

# Each runner starts the script as its user does, after it changed one thing in pathlib.
RUN = "\nsys.argv = sys.argv[1:]\nrunpy.run_path(sys.argv[0], run_name='__main__')\n"
# `relative_to` gives what it gives on Windows: a path that prints with `\`.
WINDOWS_PATHS = """
import pathlib, runpy, sys
real = pathlib.PurePath.relative_to
pathlib.PurePath.relative_to = lambda self, *a, **k: pathlib.PureWindowsPath(real(self, *a, **k).as_posix())
""" + RUN
# The folders of the arguments are Windows paths that do not exist.
WINDOWS_FOLDERS = """
import pathlib, runpy, sys
class Missing(pathlib.PureWindowsPath):
    def resolve(self):
        return self
    def is_file(self):
        return False
pathlib.Path = Missing
""" + RUN
# Listing the folder named in LOCKED is refused. A chmod would not stop root, nor work on Windows.
LOCKED_FOLDER = """
import os, pathlib, runpy, sys
real = os.scandir
def scandir(path="."):
    if os.path.basename(os.fspath(path)) == os.environ["LOCKED"]:
        raise PermissionError(13, "Permission denied", os.fspath(path))
    return real(path)
os.scandir = scandir
""" + RUN
BROKEN_DISK = """
import pathlib, runpy, sys
def refuse(*a, **k):
    raise PermissionError("no access")
pathlib.Path.iterdir = refuse
""" + RUN


class MemoryCheckTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        base = Path(tmp.name)
        self.memory = base / "memory"
        self.archive = base / "memory-archive"
        self.backup = base / "memory-before"
        for folder in (self.memory, self.archive, self.backup):
            folder.mkdir(parents=True)
        self.put(self.archive, "INDEX.md", "# Index\n\n- old.md kept, nothing open\n")
        self.put(self.archive, "old.md", "old text\n")

    def put(self, folder, name, text):
        (folder / name).write_text(text, encoding="utf-8")

    def put_raw(self, folder, name, raw):
        (folder / name).write_bytes(raw)

    def run_check(self):
        return self.run_python(CHECK, self.memory, self.backup)

    def run_python(self, *args, **env):
        return subprocess.run(
            [sys.executable, *args], check=False, capture_output=True, encoding="utf-8",
            env={**os.environ, **env},
        )

    def count_line(self, out, title):
        for line in out.splitlines():
            if line.endswith(" " + title):
                count, _, _ = line.partition(" ")
                return int(count)
        self.fail(f"no count line for: {title}")

    def clean_memory(self):
        self.put(
            self.memory, "MEMORY.md",
            "- [x](kept.md) kept\n- [i](../memory-archive/INDEX.md) index\n",
        )
        self.put(self.memory, "kept.md", "kept text\n")
        self.put(self.backup, "MEMORY.md", "- [x](kept.md) kept\n- [i](../memory-archive/INDEX.md) index\n")
        self.put(self.backup, "kept.md", "kept text\n")

    def test_clean_tree_exits_zero(self):
        self.clean_memory()
        result = self.run_check()
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual(0, self.count_line(result.stdout, "lost (in the backup, now in neither folder)"))
        self.assertEqual(0, self.count_line(result.stdout, "broken links"))
        self.assertEqual(0, self.count_line(result.stdout, "links to a missing file"))
        self.assertEqual(0, self.count_line(result.stdout, "not reachable from MEMORY.md"))
        self.assertEqual(0, self.count_line(result.stdout, "archived without a line in INDEX.md"))
        self.assertEqual(0, self.count_line(result.stdout, "unreadable (not UTF-8)"))
        self.assertEqual(0, self.count_line(result.stdout, "MEMORY.md too large"))

    def test_broken_wiki_link_is_named(self):
        self.clean_memory()
        self.put(self.memory, "kept.md", "points at [[gone]] only\n")
        result = self.run_check()
        self.assertEqual(1, result.returncode)
        self.assertEqual(1, self.count_line(result.stdout, "broken links"))
        self.assertIn("kept.md: [[gone]]", result.stdout)

    def test_shell_test_in_a_note_is_no_wiki_link(self):
        self.clean_memory()
        self.put(self.memory, "kept.md", '    [[ a > b ]] && echo shell test, one link: [[kept2]]\n')
        self.put(self.memory, "kept2.md", "content\n")
        self.put(self.memory, "MEMORY.md", "- [x](kept2.md)\n")
        result = self.run_check()
        self.assertEqual(0, self.count_line(result.stdout, "broken links"), result.stdout)

    def test_missing_file_link_is_named(self):
        self.clean_memory()
        self.put(self.memory, "MEMORY.md", "- [x](g.md) gone\n")
        result = self.run_check()
        self.assertEqual(1, result.returncode)
        self.assertEqual(1, self.count_line(result.stdout, "links to a missing file"))
        self.assertIn("MEMORY.md: g.md", result.stdout)

    def test_fragment_link_checks_the_file(self):
        self.clean_memory()
        self.put(self.memory, "MEMORY.md", "- [a](kept.md#top) ok\n- [b](g.md#top) gone\n")
        result = self.run_check()
        self.assertEqual(1, result.returncode)
        self.assertEqual(1, self.count_line(result.stdout, "links to a missing file"))
        self.assertIn("MEMORY.md: g.md", result.stdout)
        self.assertNotIn("kept.md#top", result.stdout)

    def test_wiki_only_note_is_reachable(self):
        self.clean_memory()
        self.put(self.memory, "MEMORY.md", "- see [[kept]]\n")
        result = self.run_check()
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)

    def test_reachable_by_frontmatter_name(self):
        self.clean_memory()
        self.put(self.memory, "MEMORY.md", "- see [[totally-different-name]]\n")
        (self.memory / "kept.md").write_text(
            "---\nname: totally-different-name\n---\nkept text\n", encoding="utf-8"
        )
        result = self.run_check()
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertNotIn("[[totally-different-name]]", result.stdout)

    def test_archive_note_links_are_checked(self):
        self.clean_memory()
        self.put(self.archive, "deep.md", "[a](missing-deep.md) gone and [[goneforever]] and [b](old.md) ok\n")
        self.put(self.archive, "INDEX.md", "# Index\n\n- old.md kept\n- deep.md kept\n")
        result = self.run_check()
        self.assertEqual(1, result.returncode)
        self.assertEqual(1, self.count_line(result.stdout, "links to a missing file"))
        self.assertIn("memory-archive/deep.md: missing-deep.md", result.stdout)
        self.assertEqual(1, self.count_line(result.stdout, "broken links"))
        self.assertIn("memory-archive/deep.md: [[goneforever]]", result.stdout)

    def test_archive_link_is_reported_once(self):
        self.clean_memory()
        self.put(self.memory, "MEMORY.md", "- [a](../memory-archive/gone2.md) gone\n")
        result = self.run_check()
        self.assertEqual(1, result.returncode)
        self.assertEqual(1, self.count_line(result.stdout, "links to a missing file"))
        self.assertEqual(1, result.stdout.count("memory-archive/gone2.md"))

    def test_changed_text_of_an_archived_copy_is_named(self):
        self.clean_memory()
        self.put(self.archive, "stale.md", "moved, then truncated\n")
        self.put(self.archive, "INDEX.md", "# Index\n\n- old.md kept\n- stale.md kept\n")
        self.put(self.backup, "stale.md", "full text before the move\n")
        result = self.run_check()
        self.assertEqual(0, result.returncode)
        self.assertIn("changed text, read it: stale.md", result.stdout)

    def test_relative_spelling_of_a_file_link_counts(self):
        self.clean_memory()
        self.put(self.memory, "MEMORY.md", "- [x](./kept.md) kept, the same file\n")
        result = self.run_check()
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual(0, self.count_line(result.stdout, "not reachable from MEMORY.md"))

    def test_a_wiki_link_to_an_archived_note_is_broken(self):
        self.clean_memory()
        self.put(self.memory, "kept.md", "points at [[old]] which is archived now\n")
        result = self.run_check()
        self.assertEqual(1, result.returncode)
        self.assertEqual(1, self.count_line(result.stdout, "broken links"))
        self.assertIn("kept.md: [[old]]", result.stdout)

    def test_archive_subfolder_note_is_not_lost_and_is_checked(self):
        self.clean_memory()
        finished = self.archive / "finished"
        finished.mkdir()
        self.put(finished, "done.md", "[b](old.md) ok through the archive root, [[gone]] dead\n")
        self.put(self.backup, "done.md", "the file from before the move\n")
        result = self.run_check()
        self.assertEqual(1, result.returncode)
        self.assertEqual(0, self.count_line(result.stdout, "lost (in the backup, now in neither folder)"))
        self.assertEqual(0, self.count_line(result.stdout, "links to a missing file"))
        self.assertEqual(1, self.count_line(result.stdout, "archived without a line in INDEX.md"))
        self.assertIn("memory-archive/finished/done.md", result.stdout)
        self.assertEqual(1, self.count_line(result.stdout, "broken links"))
        self.assertIn("memory-archive/finished/done.md: [[gone]]", result.stdout)

    def test_changed_text_in_an_archive_subfolder_is_named(self):
        self.clean_memory()
        finished = self.archive / "finished"
        finished.mkdir()
        self.put(finished, "old.md", "moved, then truncated\n")
        self.put(self.backup, "old.md", "full text before the move\n")
        result = self.run_check()
        self.assertEqual(0, result.returncode)
        self.assertIn("changed text, read it: old.md", result.stdout)

    def test_unreachable_note_is_named(self):
        self.clean_memory()
        self.put(self.memory, "lonely.md", "nobody links here\n")
        result = self.run_check()
        self.assertEqual(1, result.returncode)
        self.assertEqual(1, self.count_line(result.stdout, "not reachable from MEMORY.md"))
        self.assertIn("lonely.md", result.stdout)

    def test_lost_and_index_and_both_folders(self):
        self.clean_memory()
        self.put(self.backup, "lost.md", "in the backup only\n")
        self.put(self.memory, "copy.md", "unreachable twin\n"); self.put(self.archive, "copy.md", "same name")
        result = self.run_check()
        self.assertEqual(1, result.returncode)
        self.assertEqual(1, self.count_line(result.stdout, "lost (in the backup, now in neither folder)"))
        self.assertEqual(1, self.count_line(result.stdout, "in both folders"))
        self.assertEqual(1, self.count_line(result.stdout, "archived without a line in INDEX.md"))
        self.assertIn("copy.md", result.stdout)

    def test_size_boundary(self):
        self.clean_memory()
        self.put(self.memory, "MEMORY.md", "x" * 6144)
        result = self.run_check()
        self.assertEqual(0, self.count_line(result.stdout, "MEMORY.md too large"))
        self.put(self.memory, "MEMORY.md", "y" * 6145)
        result = self.run_check()
        self.assertEqual(1, self.count_line(result.stdout, "MEMORY.md too large"))

    def test_unreadable_note_is_named(self):
        self.clean_memory()
        self.put_raw(self.memory, "bad.md", b"\xff\xfe bad\n")
        result = self.run_check()
        self.assertEqual(1, result.returncode)
        self.assertEqual(1, self.count_line(result.stdout, "unreadable (not UTF-8)"))
        self.assertIn("bad.md", result.stdout)
        self.assertNotIn("Traceback", result.stderr)

    def test_exit_64_for_wrong_folders(self):
        self.clean_memory()
        result = self.run_python(CHECK, self.memory, self.memory)
        self.assertEqual(64, result.returncode)
        result = self.run_python(CHECK)
        self.assertEqual(64, result.returncode)
        (self.backup / "MEMORY.md").unlink()
        result = self.run_check()
        self.assertEqual(64, result.returncode)
        self.assertIn("MEMORY.md", result.stderr)

    def test_name_outside_cp1252_is_printed(self):
        self.clean_memory()
        self.put(self.memory, "p\u0159ejezd.md", "nobody links here\n")
        result = self.run_python(CHECK, self.memory, self.backup, PYTHONIOENCODING="cp1252")
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertIn("p\u0159ejezd.md", result.stdout)

    def test_findings_show_windows_paths_with_slashes(self):
        self.clean_memory()
        for folder in (self.archive / "finished", self.backup / "finished"):
            folder.mkdir()
        self.put(self.archive / "finished", "done.md", "[b](gone.md) [[gone]]\n")
        self.put_raw(self.archive / "finished", "bad.md", b"\xff")
        self.put(self.backup / "finished", "done.md", "the text from before the move\n")
        result = self.run_python("-c", WINDOWS_PATHS, CHECK, self.memory, self.backup)
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertNotIn("\\", result.stdout)
        for line in (
            "changed text, read it: finished/done.md",
            "memory-archive/finished/done.md: gone.md",
            "memory-archive/finished/done.md: [[gone]]",
            "    memory-archive/finished/done.md\n",
            "    memory-archive/finished/bad.md\n",
        ):
            self.assertIn(line, result.stdout)

    def test_missing_file_shows_a_windows_path_with_slashes(self):
        result = self.run_python("-c", WINDOWS_FOLDERS, CHECK, "C:\\notes\\memory", "C:\\notes\\before")
        self.assertEqual(64, result.returncode, result.stderr)
        self.assertIn("C:/notes/memory/MEMORY.md", result.stderr)
        self.assertNotIn("\\", result.stderr)

    def test_file_name_that_is_not_utf8_is_still_reported(self):
        self.clean_memory()
        try:
            self.put(self.memory, os.fsdecode(b"bad\xff.md"), "nobody links here\n")
        except (OSError, UnicodeError):
            self.skipTest("this file system takes only Unicode names")
        result = self.run_check()
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertEqual(1, self.count_line(result.stdout, "not reachable from MEMORY.md"))
        self.assertIn("bad\\udcff.md", result.stdout)

    def test_unreadable_subfolder_exits_two_and_is_named(self):
        self.clean_memory()
        for folder in (self.archive, self.backup):
            with self.subTest(folder=folder.name):
                locked = folder / f"locked-{folder.name}"
                locked.mkdir()
                result = self.run_python("-c", LOCKED_FOLDER, CHECK, self.memory, self.backup, LOCKED=locked.name)
                locked.rmdir()
                self.assertEqual(2, result.returncode, result.stdout + result.stderr)
                self.assertIn(locked.resolve().as_posix(), result.stderr)
                self.assertEqual("", result.stdout)

    def test_crash_exits_two(self):
        self.clean_memory()
        result = self.run_python("-c", BROKEN_DISK, CHECK, self.memory, self.backup)
        self.assertEqual(2, result.returncode, result.stderr)
        self.assertIn("PermissionError", result.stderr)


if __name__ == "__main__":
    unittest.main()

"""Tests of ktlint-check.sh. Run: python3 .claude/hooks/ktlint_check_test.py

The hook runs in a temporary git repository with a stand-in for gradlew: no real Gradle runs.
"""

import json
import os
import shlex
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HOOK = Path(__file__).resolve().with_name("ktlint-check.sh").as_posix()

# Notes the task it was called with, then prints and ends as the test says.
GRADLEW = """#!/usr/bin/env bash
set -euo pipefail
echo "$*" >>gradlew-calls
echo "${GRADLE_PRINTS:-BUILD SUCCESSFUL}"
exit "${GRADLE_CODE:-0}"
"""

# A python3 that ends its lines with \r\n, and a cygpath that knows C:\\a\\b, both as on Windows.
CRLF_PYTHON = """#!/usr/bin/env bash
set -euo pipefail
{python} "$@" | tr -d '\\r' | sed 's/$/\\r/'
"""
CYGPATH = """#!/usr/bin/env bash
set -euo pipefail
path=${2//\\\\//}
echo "${path#C:}"
"""


def script(path, text):
    path.write_text(text, encoding="utf-8", newline="\n")
    path.chmod(0o755)


class KtlintCheckTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.repo = self.root / "repo"
        self.source = self.repo / "core" / "src" / "Signal.kt"
        self.source.parent.mkdir(parents=True)
        subprocess.run(["git", "init", "-q", self.repo], check=True, capture_output=True)
        script(self.repo / "gradlew", GRADLEW)

    def run_hook(self, file_path, path=None, raw=None, **variables):
        env = dict(os.environ, **variables)
        if path:
            env["PATH"] = str(path) + os.pathsep + env["PATH"]
        call = {"tool_name": "Edit", "tool_input": {"file_path": str(file_path)}}
        result = subprocess.run(
            [shutil.which("bash"), HOOK], check=False, input=raw or json.dumps(call, ensure_ascii=False),
            capture_output=True, encoding="utf-8", env=env,
        )
        self.message = result.stderr
        return result.returncode

    def gradle_calls(self):
        calls = self.repo / "gradlew-calls"
        return calls.read_text(encoding="utf-8").splitlines() if calls.exists() else []

    def test_the_module_of_the_file_is_checked(self):
        self.assertEqual(0, self.run_hook(self.source), self.message)
        self.assertEqual([":core:ktlintCheck"], self.gradle_calls())

    def test_a_file_name_that_is_not_ascii(self):
        self.assertEqual(0, self.run_hook(self.source.with_name("Úsek č.kt"), PYTHONIOENCODING="cp1252"))
        self.assertEqual([":core:ktlintCheck"], self.gradle_calls())

    def test_a_finding(self):
        code = self.run_hook(self.source, GRADLE_PRINTS="> Task :core:ktlintMainCheck FAILED", GRADLE_CODE="1")
        self.assertEqual(2, code)
        self.assertIn("after the edit of core/src/Signal.kt", self.message)

    def test_a_gradle_fault(self):
        code = self.run_hook(self.source, GRADLE_PRINTS="* What went wrong: no login", GRADLE_CODE="1")
        self.assertEqual(1, code)
        self.assertIn("could not run :core:ktlintCheck", self.message)

    def test_other_files_start_no_gradle(self):
        for path in (
            self.source.with_suffix(".java"),
            self.repo / "docs" / "Example.kt",
            self.repo / "Root.kt",
            self.root / "Outside.kt",
        ):
            self.assertEqual(0, self.run_hook(path), path)
        self.assertEqual([], self.gradle_calls())

    def test_a_python_that_does_not_answer(self):
        tools = self.root / "tools"
        tools.mkdir()
        script(tools / "python3", "#!/usr/bin/env bash\nexit 49\n")
        for arguments in ({"path": tools}, {"raw": "no JSON"}):
            self.assertEqual(1, self.run_hook(self.source, **arguments), self.message)
            self.assertEqual(1, len(self.message.splitlines()), self.message)
            self.assertIn("ktlint-check: python3 could not read the call", self.message)
        self.assertEqual([], self.gradle_calls())

    def test_a_windows_path(self):
        tools = self.root / "tools"
        tools.mkdir()
        script(tools / "python3", CRLF_PYTHON.format(python=shlex.quote(Path(sys.executable).as_posix())))
        if sys.platform == "win32":
            windows = str(self.source)  # C:\a\b.kt, for the real cygpath
        else:
            script(tools / "cygpath", CYGPATH)
            windows = "C:" + str(self.source).replace("/", "\\")
        self.assertEqual(0, self.run_hook(windows, path=tools), self.message)
        self.assertEqual([":core:ktlintCheck"], self.gradle_calls())


if __name__ == "__main__":
    unittest.main()

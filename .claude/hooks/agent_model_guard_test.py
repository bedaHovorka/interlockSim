"""Tests of agent-model-guard.sh. Run: python3 .claude/hooks/agent_model_guard_test.py

2 = the Agent call is blocked, 0 = allowed.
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

HOOK = Path(__file__).resolve().with_name("agent-model-guard.sh").as_posix()

# A python3 that ends its lines with \r\n, as Python on Windows does.
CRLF_PYTHON = """#!/usr/bin/env bash
set -euo pipefail
{python} "$@" | tr -d '\\r' | sed 's/$/\\r/'
"""


class AgentModelGuardTest(unittest.TestCase):
    def run_hook(self, tool_input, path=None):
        env = dict(os.environ)
        if path:
            env["PATH"] = path + os.pathsep + env["PATH"]
        call = {"tool_name": "Agent", "tool_input": tool_input}
        result = subprocess.run(
            [shutil.which("bash"), HOOK], check=False, input=json.dumps(call), capture_output=True,
            encoding="utf-8", env=env,
        )
        if result.returncode == 2:
            self.assertIn("Blocked by", result.stderr)
        else:
            self.assertEqual("", result.stderr)
        return result.returncode

    def check_all(self, path=None):
        architect = {"subagent_type": "agent-architect"}
        self.assertEqual(0, self.run_hook(architect, path))
        self.assertEqual(0, self.run_hook({**architect, "model": "opus"}, path))
        for model in ("sonnet", "haiku", "fable"):
            self.assertEqual(2, self.run_hook({**architect, "model": model}, path), model)
        self.assertEqual(0, self.run_hook({"subagent_type": "qa-engineer", "model": "sonnet"}, path))
        self.assertEqual(0, self.run_hook({"model": "sonnet"}, path))
        self.assertEqual(0, self.run_hook({}, path))

    def test_the_model_of_the_agent_architect(self):
        self.check_all()

    def test_lines_that_end_as_on_windows(self):
        with tempfile.TemporaryDirectory() as tools:
            fake = Path(tools, "python3")
            python = shlex.quote(Path(sys.executable).as_posix())
            fake.write_text(CRLF_PYTHON.format(python=python), encoding="utf-8", newline="\n")
            fake.chmod(0o755)
            self.check_all(tools)


if __name__ == "__main__":
    unittest.main()

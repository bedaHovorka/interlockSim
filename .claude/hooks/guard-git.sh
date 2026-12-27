#!/usr/bin/env bash
# PreToolUse hook for Bash: see guard_git.py for the rules. Exit code 2 blocks the tool call.
exec python3 "$(dirname "${BASH_SOURCE[0]}")/guard_git.py"

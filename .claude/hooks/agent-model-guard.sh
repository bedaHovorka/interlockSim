#!/usr/bin/env bash
# PreToolUse hook for the Agent tool: the agent-architect always runs on opus (owner rule, 2026-12-27).
# The agent file pins the model, but a `model` in the tool call would override it. Exit code 2 blocks.
# A call that it cannot read passes: it protects a model choice, not the repository.
set -uo pipefail

# python3, as in the other hooks: the project needs no second tool for JSON.
read -r agent model < <(python3 -c '
import json, sys
sys.stdin.reconfigure(encoding="utf-8", errors="replace")
sys.stdout.reconfigure(encoding="utf-8")
call = json.load(sys.stdin).get("tool_input") or {}
print(call.get("subagent_type") or "-", call.get("model") or "-")')
# Python on Windows ends the line with \r\n, and Bash keeps the \r.
model=${model%$'\r'}

if [[ "$agent" == "agent-architect" && "$model" != "-" && "$model" != "opus" ]]; then
	echo "Blocked by .claude/hooks/agent-model-guard.sh: the agent-architect runs on opus only." \
		"Call it again without the 'model' field." >&2
	exit 2
fi
exit 0

#!/usr/bin/env bash
# PreToolUse hook for the Agent tool: the agent-architect always runs on opus (owner rule, 2026-12-27).
# The agent file pins the model, but a `model` in the tool call would override it. Exit code 2 blocks.
set -uo pipefail

input=$(cat)
agent=$(jq -r '.tool_input.subagent_type // ""' <<<"$input" 2>/dev/null || echo "")
model=$(jq -r '.tool_input.model // ""' <<<"$input" 2>/dev/null || echo "")

if [[ "$agent" == "agent-architect" && -n "$model" && "$model" != "opus" ]]; then
	echo "Blocked by .claude/hooks/agent-model-guard.sh: the agent-architect runs on opus only." \
		"Call it again without the 'model' field." >&2
	exit 2
fi
exit 0

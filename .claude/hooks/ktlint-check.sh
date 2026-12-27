#!/usr/bin/env bash
# PostToolUse hook for Edit and Write: runs ktlintCheck of the module that owns the edited Kotlin file,
# with the gradlew of the checkout that owns it (the main checkout or a worktree).
# Exit code 2 sends the ktlint output back to the session.
set -uo pipefail

INPUT=$(cat)
FILE_PATH=$(echo "$INPUT" | python3 -c \
    "import json,sys; d=json.load(sys.stdin); print(d.get('tool_input',{}).get('file_path',''))" \
    2>/dev/null || echo "")

[[ "$FILE_PATH" == *.kt ]] || exit 0

TOP=$(git -C "$(dirname "$FILE_PATH")" rev-parse --show-toplevel 2>/dev/null) || exit 0
RELATIVE=${FILE_PATH#"$TOP"/}
MODULE=${RELATIVE%%/*}

case "$MODULE" in
    core|core-test|dispatcher-agent|desktop-ui|fast-sim) ;;
    *) exit 0 ;;
esac
[[ -x "$TOP/gradlew" ]] || exit 0

cd "$TOP" || exit 0
if ! OUTPUT=$(./gradlew ":$MODULE:ktlintCheck" 2>&1); then
    echo "ktlintCheck failed for :$MODULE after the edit of $RELATIVE:" >&2
    echo "$OUTPUT" | tail -40 >&2
    exit 2
fi
exit 0

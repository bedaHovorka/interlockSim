#!/usr/bin/env bash
# PostToolUse hook for Edit and Write: runs ktlintCheck of the module that owns the edited Kotlin file,
# with the gradlew of the checkout that owns it (the main checkout or a worktree).
# Exit code 2 sends the ktlint output back to the session. A Gradle failure that is not a ktlint finding
# (no login, wrong JDK) exits with 1: the session sees one line and goes on.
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
if [[ -z "${JAVA_HOME:-}" && -d /usr/lib/jvm/java-25-openjdk ]]; then
    export JAVA_HOME=/usr/lib/jvm/java-25-openjdk
fi
OUTPUT=$(./gradlew ":$MODULE:ktlintCheck" 2>&1) && exit 0
if grep -qE ":ktlint[A-Za-z]*Check FAILED|KtLint found code style violations|Lint error" <<<"$OUTPUT"; then
    echo "ktlintCheck failed for :$MODULE after the edit of $RELATIVE:" >&2
    echo "$OUTPUT" | tail -40 >&2
    exit 2
fi
echo "ktlint-check: Gradle could not run :$MODULE:ktlintCheck (not a ktlint finding):" \
    "$(grep -m1 -E "What went wrong|Could not|FAILURE" <<<"$OUTPUT")" >&2
exit 1

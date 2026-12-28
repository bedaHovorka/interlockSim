#!/usr/bin/env bash
# PostToolUse hook for Edit and Write: runs ktlintCheck of the module that owns the edited Kotlin file,
# with the gradlew of the checkout that owns it (the main checkout or a worktree).
# Exit code 2 sends the ktlint output back to the session. A Gradle failure that is not a ktlint finding
# (no login, wrong JDK) exits with 1: the session sees one line and goes on.
set -uo pipefail

INPUT=$(cat)
# The last line of the answer is the path, or the reason why Python failed.
STATUS=0
ANSWER=$(python3 -c '
import json, sys
sys.stdin.reconfigure(encoding="utf-8", errors="replace")
sys.stdout.reconfigure(encoding="utf-8")
print(json.load(sys.stdin).get("tool_input", {}).get("file_path", ""))' <<<"$INPUT" 2>&1) || STATUS=$?
ANSWER=${ANSWER##*$'\n'}
# Python on Windows ends the line with \r\n, and Bash keeps the \r.
ANSWER=${ANSWER%$'\r'}
if ((STATUS)); then
    echo "ktlint-check: python3 could not read the call, so no ktlintCheck ran (code $STATUS): $ANSWER" >&2
    exit 1
fi
FILE_PATH=$ANSWER

[[ "$FILE_PATH" == *.kt ]] || exit 0

# Claude Code on Windows gives C:\a\B.kt, which dirname and basename cannot split.
if command -v cygpath >/dev/null; then
    FILE_PATH=$(cygpath -m "$FILE_PATH")
fi

DIRECTORY=$(dirname "$FILE_PATH")
TOP=$(git -C "$DIRECTORY" rev-parse --show-toplevel 2>/dev/null) || exit 0
# git names the folder below the top itself: the two paths need not be spelled alike.
RELATIVE=$(git -C "$DIRECTORY" rev-parse --show-prefix)$(basename "$FILE_PATH")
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

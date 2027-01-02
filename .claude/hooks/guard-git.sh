#!/usr/bin/env bash
# PreToolUse hook for Bash: see guard_git.py for the rules. Exit code 2 blocks the tool call.
# Only 2 blocks, so a Python that fails or does not start (127, 49, ...) must not open the guard: then a
# call with a risky word is blocked here.
set -uo pipefail # not -e: the exit code of Python is read below

# The same words as RISKY_WORDS in guard_git.py: the two lists belong together.
RISKY_WORDS='push|merge|close|ready|create|new|sync|submit|link|pkill|killall|closed|DELETE|security-advisories'

# $(cat) would drop a NUL byte and glue the words around it. Each one becomes a space.
input=""
while IFS= read -r -d '' part; do
    input+="$part "
done
input+=$part

python3 "$(dirname "${BASH_SOURCE[0]}")/guard_git.py" <<<"$input"
code=$?
case $code in
    0 | 2) exit "$code" ;;
esac

# A JSON line break or tab would else glue to the next word.
text=${input//\\[nrt]/ }
start='(^|[^[:alnum:]_])'
end='($|[^[:alnum:]_])'
# A `gh api` call can hide each risky word (%2D for "-"), so both words together are enough. As in
# is_risky of guard_git.py, quotes and backslashes do not split them.
plain=${text//[\"\'\\]/}
if [[ $text =~ $start($RISKY_WORDS)$end ]] || [[ $plain =~ ${start}[Gg][Hh]${end} && $plain =~ ${start}api${end} ]]; then
    echo "Blocked by .claude/hooks/guard-git.sh: python3 failed with code $code, so the guard could not check" \
        "this call. Repair python3 first." >&2
    exit 2
fi
exit 0

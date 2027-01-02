#!/usr/bin/env bash
# The pre-push gate of interlockSim.
#
#   scripts/gate.sh          Gradle gate + Docker build of the app image (mode "full")
#   scripts/gate.sh --row    Gradle gate only (mode "row"): for a stack row that has a child
#
# On success it records a pass for the exact commit in <git-common-dir>/gate-stamps/<sha>.
# The push guard (.claude/hooks/guard-git.sh) refuses a push of a commit that has no pass.
# The tree must be clean, so that the commit that is pushed is the commit that was tested.
# On Windows start it from Git Bash: a plain `bash` in PowerShell can be the one of WSL.
set -euo pipefail

mode=full
case "${1:-}" in
	"") ;;
	--row) mode=row ;;
	*) echo "usage: scripts/gate.sh [--row]" >&2; exit 64 ;;
esac

cd "$(git rev-parse --show-toplevel)"
if [[ -n "$(git status --porcelain)" ]]; then
	echo "gate: the working tree has changes that are not committed. Commit them first." >&2
	git status --short >&2
	exit 1
fi
if [[ "$mode" == full ]] && ! docker compose version >/dev/null 2>&1; then
	echo "gate: the full mode needs Docker Compose. Use --row only for a stack row that has a child." >&2
	exit 1
fi
sha=$(git rev-parse HEAD)
common=$(git rev-parse --path-format=absolute --git-common-dir)

# A worktree has no .env of its own: the GitHub Packages login lives in the main checkout.
# The file is read as KEY=VALUE lines, not run as shell code, so a value with a space or a `$` is safe.
# A variable that the shell already has (and that is not empty) wins over the file.
for env_file in .env "$(dirname "$common")/.env"; do
	[[ -f "$env_file" ]] || continue
	while IFS= read -r env_line || [[ -n "$env_line" ]]; do
		[[ "$env_line" =~ ^[[:space:]]*(export[[:space:]]+)?([A-Za-z_][A-Za-z0-9_]*)=(.*)$ ]] || continue
		env_key=${BASH_REMATCH[2]}
		env_value=${BASH_REMATCH[3]%$'\r'}
		if [[ "$env_value" =~ ^\"(.*)\"$ || "$env_value" =~ ^\'(.*)\'$ ]]; then
			env_value=${BASH_REMATCH[1]}
		elif [[ "$env_value" =~ ^(.*[^[:space:]])?[[:space:]]+#.*$ ]]; then
			env_value=${BASH_REMATCH[1]}
		fi
		[[ -n "${!env_key:-}" ]] || export "$env_key=$env_value"
	done < "$env_file"
	break
done
if [[ -z "${JAVA_HOME:-}" && -d /usr/lib/jvm/java-25-openjdk ]]; then
	export JAVA_HOME=/usr/lib/jvm/java-25-openjdk
fi

echo "gate: mode $mode, commit $sha"
python3 .claude/hooks/guard_git_test.py
python3 .claude/hooks/agent_model_guard_test.py
python3 .claude/hooks/ktlint_check_test.py
python3 .claude/hooks/session_start_test.py
python3 .claude/skills/retrospective/memory_check_test.py
python3 .claude/skills/gui-acceptance/gui_session_test.py
python3 scripts/project_data_test.py
python3 scripts/rebaseline_timeouts_test.py
python3 scripts/check_circular_deps_test.py
python3 scripts/actions_housekeeping_test.py
python3 scripts/osm_station_test.py
python3 scripts/broker_questions_test.py
./gradlew build detekt ktlintCheck test integrationTest

if [[ "$mode" == full ]]; then
	# An image name of its own: the owner's interlocksim:latest must not turn into a feature branch build.
	override=$(mktemp --suffix=.yml)
	trap 'rm -f "$override"' EXIT
	printf 'services:\n  app:\n    image: interlocksim:gate\n' > "$override"
	RUNTIME_UID=${RUNTIME_UID:-$(id -u)} RUNTIME_GID=${RUNTIME_GID:-$(id -g)} BUILD_COMMIT=$sha \
		docker compose -f docker-compose.yml -f "$override" build app
fi

if [[ "$(git rev-parse HEAD)" != "$sha" || -n "$(git status --porcelain)" ]]; then
	echo "gate: the tree changed while the gate ran. No pass is recorded. Run the gate again." >&2
	exit 1
fi
mkdir -p "$common/gate-stamps"
printf 'mode=%s\ndate=%s\n' "$mode" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" > "$common/gate-stamps/$sha"
echo "gate: PASS ($mode) recorded for $sha"

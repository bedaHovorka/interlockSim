#!/usr/bin/env bash
# Check for circular dependencies between the cells, paths and tracks packages of :core.
# Each of the three should import only from objects/core. Part of Issue #91.
#
# Exit code 0: no such import. 1: found. 2: no result, a folder is missing or cannot be read.
set -euo pipefail

fail() {
	echo "No result: $*" >&2 || true
	exit 2
}

# An empty CDPATH: else `cd` can go elsewhere and print the folder into root.
root=$(CDPATH='' cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd) || exit 2
objects=core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/objects
packages=(cells paths tracks)

for package in "${packages[@]}"; do
	if [[ ! -d "$root/$objects/$package" ]]; then
		fail "folder not found: $root/$objects/$package"
	fi
done
cd "$root" || exit 2

total=0
summary=()
details=""
for package in "${packages[@]}"; do
	others=()
	for other in "${packages[@]}"; do
		[[ "$other" == "$package" ]] || others+=("$other")
	done
	pattern="^[[:space:]]*import[[:space:]]+cz\.vutbr\.fit\.interlockSim\.objects\.(${others[0]}|${others[1]})\."
	status=0
	found=$(grep -rnE --include='*.kt' "$pattern" "$objects/$package") || status=$?
	if ((status > 1)); then
		fail "could not search $objects/$package (grep ended with $status)"
	fi
	count=0
	if [[ -n "$found" ]]; then
		count=$(grep -c '' <<<"$found") || exit 2
		details+="$package/ violations:"$'\n'"$found"$'\n\n'
	fi
	summary+=("  $package/ -> ${others[0]}/ or ${others[1]}/: $count violations")
	total=$((total + count))
done

# Printed in one call: a report that cannot be written must not end with 1, which means "found".
report="Dependency Analysis:"$'\n'"$(printf '%s\n' "${summary[@]}")"$'\n\n'
if ((total == 0)); then
	report+="No circular dependencies detected: all three packages depend only on core/"$'\n'
else
	report+="Circular dependencies found: $total violations"$'\n\n'"$details"
fi
printf '%s' "$report" || fail "cannot write the report"
((total == 0)) || exit 1

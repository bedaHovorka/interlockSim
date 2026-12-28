#!/usr/bin/env bash
# Check for circular dependencies between the cells, paths and tracks packages of :core.
# Each of the three should import only from objects/core. Part of Issue #91.
#
# Exit code 0: no such import. 1: found. 2: no result, a folder is missing or cannot be read.
set -euo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd) || exit 2
objects=core/src/commonMain/kotlin/cz/vutbr/fit/interlockSim/objects
packages=(cells paths tracks)

for package in "${packages[@]}"; do
	if [[ ! -d "$root/$objects/$package" ]]; then
		echo "No result: folder not found: $root/$objects/$package" >&2
		exit 2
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
		echo "No result: could not search $objects/$package (grep ended with $status)" >&2
		exit 2
	fi
	count=0
	if [[ -n "$found" ]]; then
		count=$(grep -c '' <<<"$found") || exit 2
		details+="$package/ violations:"$'\n'"$found"$'\n\n'
	fi
	summary+=("  $package/ -> ${others[0]}/ or ${others[1]}/: $count violations")
	total=$((total + count))
done

echo "Dependency Analysis:"
printf '%s\n' "${summary[@]}"
echo ""

if ((total == 0)); then
	echo "No circular dependencies detected: all three packages depend only on core/"
	exit 0
fi
echo "Circular dependencies found: $total violations"
echo ""
printf '%s' "$details"
exit 1

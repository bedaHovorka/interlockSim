#!/usr/bin/env bash
# Use the Swing GUI like a person, on a virtual display. Linux only.
#
#   gui_session.sh start <session-dir> [--jar <path>] [--file <path>]... -- <program arguments>
#   gui_session.sh shot  <session-dir> <file.png>
#   gui_session.sh click <session-dir> <x> <y> [button]
#   gui_session.sh key   <session-dir> <key>
#   gui_session.sh type  <session-dir> <text>
#   gui_session.sh drag  <session-dir> <x1> <y1> <x2> <y2>
#   gui_session.sh stop  <session-dir>
#
# The screen is 1600x1000. A key has the name that xdotool knows: Return, Escape, F1, ctrl+s, alt+F4.
# The program runs in <session-dir>/work, so other file arguments of the program must be absolute. --file
# copies a file into that folder, and the program then takes its name alone: --file a/loop.xml --
# simgui loop.xml. The paths of --jar and --file can be relative. JVM options go through the variable
# JAVA_TOOL_OPTIONS.
#
# Exit codes: 0 done, 1 a step failed, 2 no result (no session, program or file), 64 wrong arguments.
# Nothing names a display from outside: the only display used is the one of the session's own Xvfb.
set -euo pipefail
# CDPATH makes `cd` print the folder, which would end up in a path.
unset DISPLAY WAYLAND_DISPLAY CDPATH

readonly WIDTH=1600 HEIGHT=1000
# A simulation of an XML file has the file name as its window title.
readonly WINDOW_NAME='^InterlockSim|\.xml$'
readonly SERVER_SECONDS=10 WINDOW_SECONDS=60 TOOL_SECONDS=20
# 50 waits of 0.1 s before TERM is followed by KILL.
readonly END_POLLS=50
# Other calls of `start` can take a number between the search and the start of Xvfb.
readonly DISPLAY_ATTEMPTS=20
# Marks a folder whose files `start` may overwrite.
readonly MARKER=.gui_session

die() { # <exit code> <message>
	echo "gui_session: $2" >&2
	exit "$1"
}

usage() {
	sed -n 's/^#   //p' "${BASH_SOURCE[0]}" >&2
	die 64 "${1:-wrong arguments}"
}

show_help() {
	sed -n '2,/^set /{s/^# \{0,1\}//p}' "${BASH_SOURCE[0]}"
}

require() { # <program>...
	local program
	for program; do
		command -v "$program" >/dev/null || die 2 "program not found: $program"
	done
}

# Prints "<state> <start time>". The start time tells a process from a later one with the same pid.
process_stat() { # <pid>
	local stat fields
	{ stat=$(<"/proc/$1/stat"); } 2>/dev/null || return 1
	# The program name stands in parentheses and can hold spaces.
	read -ra fields <<<"${stat##*) }"
	echo "${fields[0]} ${fields[19]}"
}

# Sets `pid` and `started` from the record of a process. 1: there is no record, 2: it is damaged.
load_record() { # <name>
	[[ -f "$dir/$1.proc" ]] || return 1
	read -r pid started <"$dir/$1.proc" && [[ "$pid" =~ ^[1-9][0-9]*$ && "$started" =~ ^[0-9]+$ ]] || return 2
}

read_record() { # <name>
	local status=0
	load_record "$1" || status=$?
	((status != 2)) || die 2 "damaged session file: $dir/$1.proc"
	return "$status"
}

is_alive() { # <name>
	local pid started state now
	read_record "$1" || return 1
	read -r state now < <(process_stat "$pid") || return 1
	[[ "$now" == "$started" && "$state" != [ZX] ]]
}

# The new process records itself, so that `stop` finds it even if `start` is killed.
spawn() { # <name> <command>...
	local name=$1 polls=0
	shift
	# Until the record is there, only this tells a cleanup that a process is on its way.
	spawning="$dir/$name.proc"
	# shellcheck disable=SC2016 # the new shell expands these
	setsid bash -c '
		read -r _ started < <(process_stat "$$")
		echo "$$ $started" >"$1.tmp" && mv "$1.tmp" "$1"
		shift
		exec "$@"' spawn "$dir/$name.proc" "$@" </dev/null >"$dir/$name.log" 2>&1 {lock}>&- &
	until [[ -f "$dir/$name.proc" ]]; do
		((++polls < 100)) || die 1 "$name did not start, see $dir/$name.log"
		sleep 0.1
	done
	spawning=""
}

wait_for() { # <name of the process that must live> <seconds> <command>...
	local name=$1 deadline=$((SECONDS + $2))
	shift 2
	until "$@"; do
		is_alive "$name" || fail_start "$name" "$name ended"
		((SECONDS < deadline)) || fail_start "$name" "$name was not ready in time"
		sleep 0.1
	done
}

fail_start() { # <name> <message>
	tail -n 20 "$dir/$1.log" >&2
	die 1 "$2, log: $dir/$1.log"
}

# Fails if the process survives KILL.
end_process() { # <name>
	local pid started signal polls
	is_alive "$1" || return 0
	read_record "$1"
	for signal in TERM KILL; do
		# It can end between the check and the signal.
		kill -s "$signal" "$pid" 2>/dev/null || true
		for ((polls = 0; polls < END_POLLS; polls++)); do
			is_alive "$1" || return 0
			sleep 0.1
		done
	done
	return 1
}

# Prints the inode of each socket that a server has at the path of the display, also the abstract one.
display_sockets() { # <display number>
	local inode path
	while read -r _ _ _ _ _ _ inode path; do
		[[ "${path#@}" != "/tmp/.X11-unix/X$1" ]] || echo "$inode"
	done </proc/net/unix
}

# A lock file does not say who serves a display: a server can have the socket without one. Ask the kernel.
holds_display() { # <pid> <display number>
	local inodes descriptor target
	inodes=" $(display_sockets "$2" | tr '\n' ' ')"
	for descriptor in "/proc/$1/fd"/*; do
		target=$(readlink "$descriptor") || continue
		[[ "$target" =~ ^socket:\[([0-9]+)\]$ && "$inodes" == *" ${BASH_REMATCH[1]} "* ]] && return 0
	done
	return 1
}

# The first display, from the given one on, that neither a file nor a server claims. Xvfb would delete the socket of a
# server that has no lock file.
free_display() { # <first number>
	local number
	for ((number = $1; number <= 999; number++)); do
		if [[ ! -e "/tmp/.X11-unix/X$number" && ! -e "/tmp/.X$number-lock" && -z "$(display_sockets "$number")" ]]; then
			echo "$number"
			return 0
		fi
	done
	return 1
}

remove_records() { # <name of a process>...
	local name
	for name; do
		rm -f "${dir:?}/$name.proc"
	done
	rm -f "${dir:?}/display"
}

# Whether a socket file of the display stands and no server has it. A server of another start can
# claim the number between the check and its kernel list, so the caller asks again after a moment.
is_leftover_socket() { # <display number>
	[[ -e "/tmp/.X11-unix/X$1" && -z "$(display_sockets "$1")" ]]
}

# Ends the recorded processes and removes their records.
# 1: something of them is left. 2: a record is damaged, so its process is not known.
end_session() {
	local name pid started status number="" failed=0 damaged=0 ended=()
	if [[ -f "$dir/display" ]]; then
		read -r number <"$dir/display" || number=""
		[[ "$number" =~ ^[0-9]+$ ]] || { echo "gui_session: damaged session file: $dir/display" >&2; damaged=1; }
	fi
	for name in app openbox xvfb; do
		status=0
		load_record "$name" || status=$?
		if ((status == 2)); then
			echo "gui_session: damaged session file: $dir/$name.proc" >&2
			damaged=1
		elif end_process "$name"; then
			ended+=("$name")
		else
			echo "gui_session: $name survived KILL, see $dir/$name.proc" >&2
			failed=1
		fi
	done
	((failed == 0)) || return 1
	# A socket that a server listens on belongs to one that took the number in the meantime. A
	# server of another start can also claim the number between the two checks: when the socket
	# stands with no server, the moment after, the same two checks must say it again.
	if [[ "$number" =~ ^[0-9]+$ ]] && is_leftover_socket "$number" && sleep 0.1 && is_leftover_socket "$number"; then
		echo "gui_session: the socket /tmp/.X11-unix/X$number is left over" >&2
		failed=1
	fi
	remove_records "${ended[@]}"
	((damaged == 0)) || return 2
	return "$failed"
}

lock_session() {
	exec {lock}<"$dir"
	flock -n "$lock" || die 1 "another start or stop works on $dir"
}

# Sets DISPLAY, only for the display that the session's own Xvfb still serves.
use_session_display() {
	local number pid started
	[[ -f "$dir/display" && -f "$dir/xvfb.proc" ]] || die 2 "no session in $dir: run start first"
	read -r number <"$dir/display" || number=""
	[[ "$number" =~ ^[0-9]+$ ]] || die 2 "damaged session file: $dir/display"
	is_alive xvfb || die 2 "the Xvfb of this session has ended: run stop"
	read_record xvfb
	holds_display "$pid" "$number" || die 2 "display :$number does not belong to this session"
	export DISPLAY=":$number"
}

# Without the program the screen is black and takes any input, which would look like success.
use_running_program() {
	use_session_display
	is_alive app || die 2 "the program of this session has ended: see $dir/app.log, then run stop"
}

serves_display() { # <display number>
	local pid started
	read_record xvfb && holds_display "$pid" "$1"
}

serves_or_ended() { # <display number>
	serves_display "$1" || ! is_alive xvfb
}

# Starts Xvfb and sets `number` to a display that this very process holds the socket of.
start_xvfb() {
	local attempt
	number=99
	for ((attempt = 1; ; attempt++)); do
		number=$(free_display $((number + 1))) || die 1 "no free display up to 999"
		# The record of the last attempt would pass for the one of this Xvfb.
		rm -f "${dir:?}/xvfb.proc"
		spawn xvfb Xvfb ":$number" -screen 0 "${WIDTH}x${HEIGHT}x24" -nolisten tcp
		wait_for xvfb "$SERVER_SECONDS" serves_or_ended "$number"
		! serves_display "$number" || return 0
		# Another server took the number in the meantime, with a lock or without one: worth a new
		# try. A crash that took nothing is not, and the limit of the attempts ends the search.
		if ((attempt == DISPLAY_ATTEMPTS)); then
			fail_start xvfb "xvfb ended"
		elif [[ -n "$(display_sockets "$number")" || -e "/tmp/.X$number-lock" ]]; then
			continue
		else
			fail_start xvfb "xvfb ended"
		fi
	done
}

# openbox answers this only when it manages the screen.
has_window_manager() { timeout "$TOOL_SECONDS" xdotool get_desktop >/dev/null 2>&1; }

has_window() {
	window=$(timeout "$TOOL_SECONDS" xdotool search --onlyvisible --name "$WINDOW_NAME" 2>/dev/null) &&
		window=${window%%$'\n'*}
}

abort_start() {
	local status=$? polls=0
	trap - EXIT
	# A second signal must not end the cleanup.
	trap '' HUP INT TERM
	while [[ -n "$spawning" && ! -f "$spawning" ]] && ((polls++ < 100)); do
		sleep 0.1
	done
	end_session || true
	# So that the same start can be tried again.
	local copy
	for copy in "${copied[@]}"; do
		rm -f -- "${copy:?}"
	done
	exit "$status"
}

is_empty() ( # <folder>
	shopt -s nullglob dotglob
	entries=("$1"/*)
	((${#entries[@]} == 0))
)

start() { # [--jar <path>] [--file <path>]... -- <program arguments>
	local root jar java number window name file files=()
	local -A names=()
	root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd -P)
	jar="$root/desktop-ui/build/libs/interlockSim.jar"
	while [[ "${1:-}" != -- ]]; do
		case "${1:-}" in
			--jar | --file) (($# >= 2)) || usage "$1 needs a path" ;;
			*) usage "the program arguments stand after --" ;;
		esac
		if [[ "$1" == --jar ]]; then
			jar=$2
		else
			files+=("$2")
		fi
		shift 2
	done
	shift
	java="${JAVA_HOME:-/usr/lib/jvm/java-25-openjdk}/bin/java"
	require Xvfb openbox xdotool import setsid flock timeout readlink tr cp
	[[ -x "$java" ]] || die 2 "Java 25 not found: $java (set JAVA_HOME)"
	[[ -f "$jar" ]] || die 2 "jar not found: $jar (build it with ./gradlew :desktop-ui:shadowJar)"
	for file in "${files[@]}"; do
		[[ -f "$file" && -r "$file" ]] || die 2 "no readable file: $file"
		name=${file##*/}
		[[ -z "${names[$name]:-}" ]] || die 64 "two files with the name $name"
		names[$name]=1
	done
	# The program starts in another folder.
	[[ "$jar" == /* ]] || jar="$PWD/$jar"
	[[ "$java" == /* ]] || java="$PWD/$java"

	mkdir -p "$dir"
	dir=$(cd "$dir" && pwd -P)
	lock_session
	[[ -e "$dir/$MARKER" ]] || is_empty "$dir" ||
		die 64 "not an empty folder and not a session folder: $dir"
	: >"$dir/$MARKER"
	for name in app openbox xvfb; do
		! is_alive "$name" || die 1 "$dir has a live session: run stop first"
	done
	remove_records app openbox xvfb
	for name in "${!names[@]}"; do
		[[ ! -e "$dir/work/$name" && ! -L "$dir/work/$name" ]] || die 64 "file exists: $dir/work/$name"
	done

	spawning=""
	copied=()
	trap abort_start EXIT
	trap 'exit 1' HUP INT TERM
	export -f process_stat
	mkdir -p "$dir/work"
	for file in "${files[@]}"; do
		copied+=("$dir/work/${file##*/}")
		# The program must be able to save it, also if the original is read-only.
		cp --no-preserve=mode -- "$file" "${copied[-1]}" || die 1 "cannot copy $file"
	done
	start_xvfb
	echo "$number" >"$dir/display"
	use_session_display
	spawn openbox openbox --sm-disable
	wait_for openbox "$SERVER_SECONDS" has_window_manager
	# Logs, reports and file dialogs of the program stay in the session.
	cd "$dir/work"
	spawn app "$java" -ea "-Djava.util.prefs.userRoot=$dir/prefs" -jar "$jar" "$@"
	wait_for app "$WINDOW_SECONDS" has_window
	echo "display $DISPLAY"
	timeout "$TOOL_SECONDS" xdotool getwindowgeometry "$window" || die 1 "cannot read the window"
	trap - EXIT HUP INT TERM
}

stop() {
	require flock
	[[ -f "$dir/app.proc" || -f "$dir/openbox.proc" || -f "$dir/xvfb.proc" ]] || die 2 "no session in $dir: run start first"
	lock_session
	end_session || exit $?
}

shot() { # <file.png>
	local file=$1 folder
	[[ "$file" == *.png ]] || usage "the picture is a .png file: $file"
	[[ ! -e "$file" && ! -L "$file" ]] || die 64 "file exists: $file"
	require dirname import timeout readlink tr
	folder=$(dirname -- "$file")
	[[ -d "$folder" && -w "$folder" ]] || die 2 "cannot write into the folder: $folder"
	use_running_program
	# noclobber creates the file only if it is new, and ImageMagick never reads its name.
	set -C
	: >"$file" || die 1 "cannot create $file"
	if ! timeout "$TOOL_SECONDS" import -silent -window root png:- >>"$file"; then
		rm -f -- "${file:?}"
		die 1 "no picture of the screen"
	fi
}

# xdotool ends with 0 for a key that it does not know, and only complains.
send() { # <xdotool arguments>...
	local complaint
	require xdotool timeout readlink tr
	use_running_program
	complaint=$(LC_ALL=C.UTF-8 timeout "$TOOL_SECONDS" xdotool "$@" 2>&1) || die 1 "xdotool failed: $complaint"
	[[ -z "$complaint" ]] || die 1 "xdotool: $complaint"
}

is_below() { [[ "$1" =~ ^(0|[1-9][0-9]{0,3})$ ]] && (($1 < $2)); }

require_point() { # <x> <y>
	if ! is_below "$1" "$WIDTH" || ! is_below "$2" "$HEIGHT"; then
		usage "not a point of the ${WIDTH}x${HEIGHT} screen: $1 $2"
	fi
}

click() { # <x> <y> [button]
	local button=${3:-1}
	require_point "$1" "$2"
	[[ "$button" =~ ^[1-5]$ ]] || usage "the button is 1 to 5: $button"
	send mousemove "$1" "$2" click "$button"
}

# Swing sees a drag only if the pointer moves in steps while the button is down.
drag() { # <x1> <y1> <x2> <y2>
	local step steps=10 moves=()
	require_point "$1" "$2"
	require_point "$3" "$4"
	for ((step = 1; step <= steps; step++)); do
		moves+=(sleep 0.03 mousemove $(($1 + ($3 - $1) * step / steps)) $(($2 + ($4 - $2) * step / steps)))
	done
	send mousemove "$1" "$2" mousedown 1 "${moves[@]}" sleep 0.1 mouseup 1
}

main() {
	if [[ "${1:-}" == --help ]]; then
		show_help
		return 0
	fi
	[[ "$(uname -s)" == Linux ]] || die 2 "this script runs on Linux only"
	(($# >= 2)) || usage
	local command=$1
	dir=$2
	shift 2
	[[ -n "$dir" ]] || usage "the session folder is empty"
	case "$command:$#" in
		start:*) start "$@" ;;
		stop:0) stop ;;
		shot:1) shot "$1" ;;
		click:2 | click:3) click "$@" ;;
		key:1)
			[[ "$1" =~ ^[A-Za-z0-9_]+(\+[A-Za-z0-9_]+)*$ ]] || usage "not a key name: $1"
			send key -- "$1"
			;;
		type:1)
			[[ -n "$1" ]] || usage "no text"
			send type --delay 20 -- "$1"
			;;
		drag:4) drag "$@" ;;
		*) usage ;;
	esac
}

main "$@"
